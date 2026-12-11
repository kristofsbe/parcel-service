#!/usr/bin/env bash
# Tests the mutation gate (check.sh) on fixture PIT reports: one passes, the others must fail for
# their own reason (surviving critical mutant, critical mutant not generated, anchor gone, kill
# ratio below the floor). Runs in verify, so the gate cannot go vacuous without PIT running.
set -euo pipefail
cd "$(dirname "$0")"

fixtures=fixtures
failures=0
out=$(mktemp)
trap 'rm -f "$out"' EXIT

# expect <report> <exit: 0|1> <message substring>
expect() {
  local report=$1 want=$2 message=$3 rc=0
  ./check.sh "$PWD/$fixtures/${4:-thresholds.json}" "$PWD/$fixtures/$report" "$PWD/$fixtures/src" >"$out" 2>&1 || rc=$?
  if ((rc != want)); then
    echo "mutation test: FAIL $report: exit $rc, expected $want" >&2
    sed 's/^/    | /' "$out" >&2
    failures=$((failures + 1))
  elif ! grep -qF -- "$message" "$out"; then
    echo "mutation test: FAIL $report: output lacks '$message'" >&2
    sed 's/^/    | /' "$out" >&2
    failures=$((failures + 1))
  fi
}

expect pass.xml 0 "critical 2/2 killed"
expect survived.xml 1 "critical two-pieces: be.example.Sample.twoPieces line 10 SURVIVED"
expect missing.xml 1 "critical min-area: no ConditionalsBoundaryMutator mutant in be.example.Sample.tooSmall at line 6 (not generated)"
expect under-floor.xml 1 "kill ratio 60.00% (3/5) is below the floor 80%"
expect pass.xml 1 "critical gone: anchor 'return area > min;' not in" thresholds-moved.json
expect no-such-report.xml 1 "no PIT report"

if ((failures > 0)); then
  echo "mutation test: $failures failure(s)" >&2
  exit 1
fi
echo "mutation test: 6 cases passed"
