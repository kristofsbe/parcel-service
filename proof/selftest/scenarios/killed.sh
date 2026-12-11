# shellcheck shell=bash
# Self-test fixture for proof/run.sh (never part of the real inventory).
# Expected RED: the scenario process is killed.
scenario() {
  check "first step" true
  kill -KILL "$BASHPID"
}
