#!/usr/bin/env bash
# Self-test for the proof runner: runs the real proof/run.sh and proof/lib/ in a scratch git repo
# against the fake scenarios in proof/selftest/scenarios/ (outside the real inventory) and checks
# that every way a scenario can go wrong gives a red run, and that a good run is green.
set -euo pipefail
cd "$(dirname "$0")/../.."
FIXTURES=$PWD/proof/selftest/scenarios
STUB_BIN=$PWD/proof/selftest/bin

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
repo=$work/repo
mkdir -p "$repo/proof/lib" "$repo/proof/scenarios"
cp proof/run.sh "$repo/proof/"
cp proof/lib/*.sh "$repo/proof/lib/"
printf 'proof/out/\n' >"$repo/.gitignore"
git -C "$repo" init -q
git -C "$repo" -c user.name=selftest -c user.email=selftest@example.invalid \
  -c commit.gpgsign=false -c core.hooksPath=/dev/null commit -q --allow-empty -m selftest
sha=$(git -C "$repo" rev-parse HEAD)
out=$repo/proof/out/$sha
log=$work/run.log
export STUB_DOCKER_STATE=$work/docker
mkdir -p "$STUB_DOCKER_STATE"

failures=0
cases=0
pass() {
  cases=$((cases + 1))
  echo "selftest: ok   $1"
  if [[ -n "${SELFTEST_VERBOSE:-}" ]]; then sed 's/^/    | /' "$log"; fi
}
fail() {
  cases=$((cases + 1))
  failures=$((failures + 1))
  echo "selftest: FAIL $1 - $2" >&2
  sed 's/^/    | /' "$log" >&2
}

# inventory <fixture[:name]...>: the scratch inventory holds exactly these fixtures.
inventory() {
  local spec
  rm -f "$repo/proof/scenarios/"*.sh
  for spec in "$@"; do
    cp "$FIXTURES/${spec%%:*}.sh" "$repo/proof/scenarios/${spec##*:}.sh"
  done
}

# runner <args...>: runs the scratch runner; exit code in rc, output in $log.
runner() {
  rc=0
  "$repo/proof/run.sh" "$@" >"$log" 2>&1 || rc=$?
}

expect_green() {
  if ((rc == 0)) && jq -e '.pass == true' "$out/run-1.json" >/dev/null 2>&1; then
    pass "$1"
  else
    fail "$1" "expected a green run, got exit $rc"
  fi
}

# expect_red <case> <regex>: non-zero exit and the reason in the output.
expect_red() {
  if ((rc != 0)) && grep -Eq -- "$2" "$log"; then
    pass "$1"
  else
    fail "$1" "expected a red run matching /$2/, got exit $rc"
  fi
}

inventory good
runner good --seed 1
expect_green "good scenario is green"

red_cases=(
  "early-exit|scenario did not run to completion"
  "crash-at-load|scenario process exited 127"
  "killed|scenario process exited 137"
  "no-assertions|no assertions recorded"
  "failing-assertion|failing assertion: false holds"
  "unchecked-failure|scenario process exited 1$"
  "forged-summary|scenario did not run to completion"
)
for spec in "${red_cases[@]}"; do
  fixture=${spec%%|*}
  inventory "$fixture"
  runner "$fixture" --seed 1
  expect_red "$fixture is red" "RED $fixture - ${spec#*|}"
done

# A summary left by an earlier green run must not count for a scenario that now exits early.
inventory good
runner good --seed 1
inventory early-exit:good
runner good --seed 1
expect_red "stale green summary is not reused" "RED good - scenario did not run to completion"

# Renamed scenario and a leftover summary for a scenario that no longer exists: both deleted.
inventory good
runner --seed 1
mkdir -p "$out/ghost/1"
jq -n '{completed: true, pass: true, assertions: [{name: "x", pass: true, source: "scenario"}]}' \
  >"$out/ghost/1/summary.json"
inventory good:renamed
runner --seed 1
if ((rc == 0)) && [[ ! -e "$out/good/1" && ! -e "$out/ghost/1" ]] &&
  jq -e '.inventory == ["renamed"] and (.results | map(.scenario)) == ["renamed"]' "$out/run-1.json" >/dev/null; then
  pass "old output for the sha and seed is deleted (renamed and ghost scenarios)"
else
  fail "old output for the sha and seed is deleted (renamed and ghost scenarios)" "exit $rc or old output left"
fi

# Cleanup failures fail the run and are not swallowed.
inventory hung-process
runner hung-process --seed 1
expect_red "process ignoring SIGTERM fails cleanup" "cleanup failed: process [0-9]+ still running 1 s after SIGTERM"
hung_pid=$(cat "$out/hung-process/1/hung.pid" 2>/dev/null || echo "")
if [[ -n "$hung_pid" ]] && ! ps -p "$hung_pid" >/dev/null 2>&1; then
  pass "hung process is killed anyway"
else
  fail "hung process is killed anyway" "pid '$hung_pid' still alive or unknown"
  [[ -z "$hung_pid" ]] || kill -KILL "$hung_pid" 2>/dev/null || true
fi

inventory container
PATH="$STUB_BIN:$PATH" runner container --seed 1
expect_green "tracked container is removed"
if [[ ! -e "$STUB_DOCKER_STATE/proof-selftest-db" ]]; then
  pass "container is gone after the run"
else
  fail "container is gone after the run" "stub container still exists"
fi
PATH="$STUB_BIN:$PATH" STUB_DOCKER_RM_FAILS=1 runner container --seed 1
expect_red "failing docker rm fails the run" "cleanup failed: could not remove container proof-selftest-db: .*simulated removal failure"

# Selection: no name runs the whole inventory; one red scenario makes the run red.
inventory good good:second
runner --seed 1
if ((rc == 0)) && [[ -f "$out/good/1/summary.json" && -f "$out/second/1/summary.json" ]] &&
  jq -e '(.results | map(.scenario)) == ["good", "second"]' "$out/run-1.json" >/dev/null; then
  pass "no scenario name runs the whole inventory"
else
  fail "no scenario name runs the whole inventory" "exit $rc or a scenario did not run"
fi
inventory good failing-assertion
runner --seed 1
expect_red "one red scenario makes the whole run red" "FAIL 1 of 2 scenario"

inventory
runner --seed 1
expect_red "empty inventory is red" "inventory proof/scenarios/ is empty"

inventory good
runner no-such-scenario --seed 1
if ((rc == 2)); then pass "unknown scenario is rejected"; else fail "unknown scenario is rejected" "exit $rc"; fi

if ((failures > 0)); then
  echo "selftest: $failures of $cases proof runner self-tests failed" >&2
  exit 1
fi
echo "selftest: all $cases proof runner self-tests passed"
