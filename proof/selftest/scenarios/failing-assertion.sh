# shellcheck shell=bash
# Self-test fixture for proof/run.sh (never part of the real inventory).
# Expected RED: an assertion fails.
scenario() {
  check "false holds" false
}
