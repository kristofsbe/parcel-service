#!/usr/bin/env bash
# Proof runner: proof/run.sh [scenario] [--seed N]
#
# Without a scenario name it runs the whole inventory (proof/scenarios/*.sh); an empty inventory
# fails. Each scenario runs in its own `bash -euo pipefail` process and gets
# proof/out/<sha>/<scenario>/<seed>/summary.json. The run is green only when every selected
# scenario has a fresh, completed, passing summary (see judge); the verdict is
# proof/out/<sha>/run-<seed>.json. All earlier output for this sha and seed is deleted first.
set -euo pipefail
cd "$(dirname "$0")/.."
export ROOT=$PWD

usage() {
  echo "usage: mise run proof [scenario] [--seed N]" >&2
  exit 2
}

scenario_name=""
seed=""
while (($#)); do
  case "$1" in
    --seed)
      [[ $# -ge 2 ]] || usage
      seed=$2
      shift 2
      ;;
    --seed=*)
      seed=${1#--seed=}
      shift
      ;;
    -*) usage ;;
    *)
      [[ -z "$scenario_name" ]] || usage
      scenario_name=$1
      shift
      ;;
  esac
done
if [[ -z "$seed" ]]; then
  seed=$(((RANDOM << 15) | RANDOM))
  echo "proof: no --seed given, using random seed $seed"
fi
[[ "$seed" =~ ^[0-9]+$ ]] || {
  echo "proof: seed must be a non-negative integer" >&2
  exit 2
}

# The inventory: every proof/scenarios/<name>.sh.
inventory=()
for f in proof/scenarios/*.sh; do
  [[ -f "$f" ]] || continue
  name=$(basename "$f" .sh)
  [[ "$name" =~ ^[a-z0-9-]+$ ]] || {
    echo "proof: scenario file name '$f' must match [a-z0-9-]+.sh" >&2
    exit 2
  }
  inventory+=("$name")
done
if ((${#inventory[@]} == 0)); then
  echo "proof: FAIL the scenario inventory proof/scenarios/ is empty; nothing would be proven" >&2
  exit 1
fi
if [[ -n "$scenario_name" ]]; then
  [[ " ${inventory[*]} " == *" $scenario_name "* ]] || {
    echo "proof: unknown scenario '$scenario_name' (inventory: ${inventory[*]})" >&2
    exit 2
  }
  selected=("$scenario_name")
else
  selected=("${inventory[@]}")
fi

now() { date -u +%Y-%m-%dT%H:%M:%S.%3NZ; }

SHA=$(git rev-parse HEAD)
DIRTY=false
[[ -z "$(git status --porcelain)" ]] || DIRTY=true
RUN_ID="$(date +%s%N)-$$-$RANDOM"
RUN_STARTED=$(now)
SHA_OUT="$ROOT/proof/out/$SHA"

# Invalidate every earlier result for this sha and seed, including scenarios since renamed or
# deleted, so nothing below can read an old summary.
mkdir -p "$SHA_OUT"
rm -rf "$SHA_OUT/run-$seed.json"
for old in "$SHA_OUT"/*/"$seed"; do
  [[ -e "$old" ]] && rm -rf "$old"
done
find "$SHA_OUT" -mindepth 1 -maxdepth 1 -type d -empty -delete

# container_state <name>: 0 = exists, 1 = gone, 2 = unknown (message on stdout).
container_state() {
  local err
  if err=$(docker container inspect --format '{{.Id}}' "$1" 2>&1 >/dev/null); then return 0; fi
  if [[ "$err" == *"No such container"* || "$err" == *"no such container"* ]]; then return 1; fi
  echo "cannot inspect container $1: $err"
  return 2
}

# remove_container <name>: succeeds only when the container is gone afterwards.
remove_container() {
  local name=$1 err state=0
  container_state "$name" || state=$?
  ((state == 1)) && return 0
  ((state == 2)) && return 1
  if ! err=$(docker rm -f "$name" 2>&1); then
    state=0
    container_state "$name" || state=$?
    # Losing a race with `docker run --rm` is fine; a container that is still there is not.
    if ((state != 1)); then
      echo "could not remove container $name: $err"
      return 1
    fi
  fi
  for _ in $(seq 1 50); do
    state=0
    container_state "$name" || state=$?
    ((state == 1)) && return 0
    ((state == 2)) && return 1
    sleep 0.2
  done
  echo "container $name still exists after docker rm -f"
  return 1
}

# cleanup_scenario <out>: stops what the scenario registered in <out>/cleanup.list. Prints every
# problem and returns non-zero if any; never swallows a failure.
cleanup_scenario() {
  local out=$1 kind arg grace status=0 i deadline
  local -a pids=() graces=() containers=()
  [[ -f "$out/cleanup.list" ]] || return 0
  while read -r kind arg grace; do
    case "$kind" in
      pid)
        pids+=("$arg")
        graces+=("${grace:-30}")
        ;;
      container) containers+=("$arg") ;;
      *)
        echo "unknown cleanup entry '$kind $arg'"
        status=1
        ;;
    esac
  done <"$out/cleanup.list"
  # Signal every process before waiting on any: a database only finishes stopping once the app
  # holding its connections is gone.
  for i in "${!pids[@]}"; do
    kill -TERM "${pids[$i]}" 2>/dev/null || true
  done
  for i in "${!pids[@]}"; do
    deadline=$((SECONDS + graces[i]))
    while ps -p "${pids[$i]}" >/dev/null 2>&1 && ((SECONDS < deadline)); do sleep 0.2; done
    if ps -p "${pids[$i]}" >/dev/null 2>&1; then
      echo "process ${pids[$i]} still running ${graces[$i]} s after SIGTERM; sent SIGKILL"
      kill -KILL "${pids[$i]}" 2>/dev/null || true
      status=1
    fi
  done
  for i in "${!containers[@]}"; do
    remove_container "${containers[$i]}" || status=1
  done
  # Entries are handled; a second call (from the signal trap) must not repeat them.
  : >"$out/cleanup.list"
  return "$status"
}

# On cancel: stop the running scenario and its processes, then exit non-zero.
active_out=""
active_pid=""
on_signal() {
  trap - INT TERM
  [[ -z "$active_pid" ]] || kill -TERM "$active_pid" 2>/dev/null || true
  if [[ -n "$active_out" ]] && ! cleanup_scenario "$active_out" >&2; then
    echo "proof: cleanup after cancel failed (see above)" >&2
  fi
  echo "proof: cancelled" >&2
  exit 130
}
trap on_signal INT TERM

# run_scenario <name>: runs one scenario process, then cleanup, then writes summary.json last.
run_scenario() {
  local name=$1 out="$SHA_OUT/$1/$seed" started finished scenario_exit=0
  local completed=false cleanup_ok=true
  mkdir -p "$out"
  : >"$out/assertions.jsonl"
  : >"$out/cleanup.list"
  : >"$out/images.jsonl"
  : >"$out/.started"
  started=$(now)
  echo "proof: scenario=$name seed=$seed sha=$SHA dirty=$DIRTY"
  echo "proof: output $out"
  active_out=$out
  OUT="$out" SEED="$seed" PROOF_SCENARIO_FILE="$ROOT/proof/scenarios/$name.sh" \
    bash -euo pipefail -c '
      shopt -s inherit_errexit
      source "$ROOT/proof/lib/helpers.sh"
      source "$PROOF_SCENARIO_FILE"
      scenario
      : >"$OUT/.completed"
    ' &
  active_pid=$!
  wait "$active_pid" || scenario_exit=$?
  active_pid=""
  [[ -f "$out/.completed" ]] && completed=true
  if ! cleanup_scenario "$out" >"$out/cleanup.log" 2>&1; then
    cleanup_ok=false
    sed 's/^/proof: cleanup: /' "$out/cleanup.log" >&2
  fi
  active_out=""
  finished=$(now)
  jq -n \
    --arg runId "$RUN_ID" \
    --arg sha "$SHA" \
    --argjson dirty "$DIRTY" \
    --arg scenario "$name" \
    --argjson seed "$seed" \
    --arg startedAt "$started" \
    --arg finishedAt "$finished" \
    --argjson scenarioExit "$scenario_exit" \
    --argjson scenarioCompleted "$completed" \
    --argjson cleanupOk "$cleanup_ok" \
    --rawfile cleanupLog "$out/cleanup.log" \
    --slurpfile images "$out/images.jsonl" \
    --slurpfile assertions "$out/assertions.jsonl" \
    '($assertions | map(select(.source == "scenario")) | length) as $own
    | {runId: $runId, sha: $sha, dirty: $dirty, scenario: $scenario, seed: $seed,
       startedAt: $startedAt, finishedAt: $finishedAt, imageDigests: ($images | add // {}),
       scenarioExit: $scenarioExit, scenarioCompleted: $scenarioCompleted,
       cleanup: {ok: $cleanupOk, log: $cleanupLog},
       assertions: $assertions,
       pass: ($scenarioExit == 0 and $scenarioCompleted and $cleanupOk and $own > 0
              and ($assertions | all(.pass == true))),
       completed: true}' \
    >"$out/summary.json.tmp"
  mv "$out/summary.json.tmp" "$out/summary.json"
  rm -f "$out/assertions.jsonl" "$out/images.jsonl" "$out/.completed"
}

# judge <name>: prints why the scenario is not green; prints nothing when it is. Reads the summary
# back from disk and trusts nothing from an earlier run.
judge() {
  local file="$SHA_OUT/$1/$seed/summary.json" verdict
  [[ -f "$file" ]] || {
    echo "no summary.json written"
    return
  }
  # Freshness comes from the unique run id and from deleting all output for this sha and seed
  # before the run, not from wall-clock order: a CI VM clock can step backwards mid-run.
  verdict=$(jq -r --arg runId "$RUN_ID" --arg name "$1" --argjson seed "$seed" '
    [.assertions[]? | select(.pass != true) | .name] as $failed
    | ([.assertions[]? | select(.source == "scenario")] | length) as $own
    | if .completed != true then "summary is not completed"
      elif .runId != $runId then "stale summary from another run (\(.runId))"
      elif .scenario != $name or .seed != $seed then "summary is for \(.scenario) seed \(.seed)"
      elif (.startedAt | type) != "string" or (.finishedAt | type) != "string"
        then "summary has no timestamps"
      elif ($failed | length) > 0 then "failing assertion: \($failed | join(", "))"
      elif .scenarioExit != 0 then "scenario process exited \(.scenarioExit)"
      elif .scenarioCompleted != true then "scenario did not run to completion (early exit?)"
      elif .cleanup.ok != true then "cleanup failed: \(.cleanup.log | rtrimstr("\n") | gsub("\n"; "; "))"
      elif $own == 0 then "no assertions recorded"
      elif .pass != true then "pass is not true"
      else "" end' "$file" 2>&1) || verdict="unreadable summary.json: $verdict"
  [[ -z "$verdict" ]] || echo "$verdict"
}

results=()
for name in "${selected[@]}"; do
  run_scenario "$name"
done
red=0
for name in "${selected[@]}"; do
  reason=$(judge "$name")
  if [[ -z "$reason" ]]; then
    echo "proof: GREEN $name"
    results+=("$(jq -nc --arg s "$name" '{scenario: $s, green: true}')")
  else
    echo "proof: RED $name - $reason" >&2
    results+=("$(jq -nc --arg s "$name" --arg r "$reason" '{scenario: $s, green: false, reason: $r}')")
    red=$((red + 1))
  fi
done

printf '%s\n' "${results[@]}" | jq -s \
  --arg runId "$RUN_ID" --arg sha "$SHA" --argjson seed "$seed" \
  --arg startedAt "$RUN_STARTED" --arg finishedAt "$(now)" \
  --args '{runId: $runId, sha: $sha, seed: $seed, startedAt: $startedAt, finishedAt: $finishedAt,
    inventory: $ARGS.positional, results: ., pass: (length > 0 and all(.green))}' \
  "${inventory[@]}" >"$SHA_OUT/run-$seed.json"

if ((red > 0)); then
  echo "proof: FAIL $red of ${#selected[@]} scenario(s) red; $SHA_OUT/run-$seed.json" >&2
  exit 1
fi
echo "proof: PASS ${#selected[@]} of ${#selected[@]} scenario(s) green; $SHA_OUT/run-$seed.json"
