#!/usr/bin/env bash
# Proof runner: proof/run.sh [scenario] [--seed N]
# Runs one scenario (or all of them) and writes
# proof/out/<sha>/<scenario>/<seed>/summary.json. Exits non-zero when any assertion fails.
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT=$PWD

usage() { echo "usage: mise run proof [scenario] [--seed N]" >&2; exit 2; }

scenario_name=""
seed=""
while (($#)); do
  case "$1" in
    --seed) [[ $# -ge 2 ]] || usage; seed=$2; shift 2 ;;
    --seed=*) seed=${1#--seed=}; shift ;;
    -h|--help) usage ;;
    -*) usage ;;
    *) [[ -z "$scenario_name" ]] || usage; scenario_name=$1; shift ;;
  esac
done
if [[ -z "$seed" ]]; then
  seed=$(( (RANDOM << 15) | RANDOM ))
  echo "proof: no --seed given, using random seed $seed"
fi
[[ "$seed" =~ ^[0-9]+$ ]] || { echo "proof: seed must be a non-negative integer" >&2; exit 2; }

if [[ -z "$scenario_name" ]]; then
  status=0
  for f in proof/scenarios/*.sh; do
    "$0" "$(basename "$f" .sh)" --seed "$seed" || status=1
  done
  exit "$status"
fi

scenario_file="proof/scenarios/${scenario_name}.sh"
[[ "$scenario_name" =~ ^[a-z0-9-]+$ && -f "$scenario_file" ]] || {
  echo "proof: unknown scenario '$scenario_name' (see proof/scenarios/)" >&2
  exit 2
}

now() { date -u +%Y-%m-%dT%H:%M:%S.%3NZ; }

SHA=$(git rev-parse HEAD)
DIRTY=false
[[ -z "$(git status --porcelain)" ]] || DIRTY=true
OUT="$ROOT/proof/out/$SHA/$scenario_name/$seed"
rm -rf "$OUT"
mkdir -p "$OUT"
ASSERTIONS="$OUT/assertions.jsonl"
: >"$ASSERTIONS"
started_at=$(now)
export ROOT OUT SEED="$seed"

# Processes a scenario starts; killed by PID on exit, failure or cancel. All are signalled before
# any is awaited: a database only finishes stopping once the app holding its connections is gone.
TRACKED_PIDS=()
track_pid() { TRACKED_PIDS+=("$1"); }
cleanup() {
  local pid
  for pid in "${TRACKED_PIDS[@]}"; do
    kill "$pid" 2>/dev/null || true
  done
  for pid in "${TRACKED_PIDS[@]}"; do
    wait "$pid" 2>/dev/null || true
  done
}
trap cleanup EXIT
trap 'exit 130' INT TERM

# check <name> <command...>: runs the command and records one assertion.
check() {
  local name=$1 pass=false
  shift
  echo "--- $name" >>"$OUT/assertions.log"
  if "$@" >>"$OUT/assertions.log" 2>&1; then pass=true; fi
  jq -nc --arg name "$name" --argjson pass "$pass" '{name: $name, pass: $pass}' >>"$ASSERTIONS"
  echo "proof: [$([[ $pass == true ]] && echo PASS || echo FAIL)] $name"
  [[ $pass == true ]]
}

# free_port: a TCP port nobody listens on, so parallel worktrees do not collide.
free_port() {
  local port
  for _ in $(seq 1 50); do
    port=$((20000 + RANDOM % 20000))
    if ! (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; then
      echo "$port"
      return 0
    fi
  done
  return 1
}

echo "proof: scenario=$scenario_name seed=$seed sha=$SHA dirty=$DIRTY"
echo "proof: output $OUT"

# shellcheck source=/dev/null
source "$scenario_file"
scenario_ok=true
scenario || scenario_ok=false
check "scenario ran to completion" "$scenario_ok" || true

finished_at=$(now)
jq -n \
  --arg sha "$SHA" \
  --argjson dirty "$DIRTY" \
  --arg scenario "$scenario_name" \
  --argjson seed "$seed" \
  --arg startedAt "$started_at" \
  --arg finishedAt "$finished_at" \
  --slurpfile assertions "$ASSERTIONS" \
  '{sha: $sha, dirty: $dirty, scenario: $scenario, seed: $seed,
    startedAt: $startedAt, finishedAt: $finishedAt, imageDigests: {},
    assertions: $assertions,
    pass: (($assertions | length) > 1 and ($assertions | all(.pass)))}' \
  >"$OUT/summary.json"
rm -f "$ASSERTIONS"

if jq -e '.pass' "$OUT/summary.json" >/dev/null; then
  echo "proof: PASS $OUT/summary.json"
else
  echo "proof: FAIL $OUT/summary.json" >&2
  exit 1
fi
