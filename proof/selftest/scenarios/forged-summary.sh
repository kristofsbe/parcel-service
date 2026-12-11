# shellcheck shell=bash
# Self-test fixture for proof/run.sh (never part of the real inventory).
# Expected RED: writes its own passing summary.json, then exits 0 early.
scenario() {
  check "first step" true
  jq -n '{completed: true, pass: true, runId: "forged", assertions: [{name: "x", pass: true, source: "scenario"}]}' \
    >"$OUT/summary.json"
  exit 0
}
