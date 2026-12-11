# shellcheck shell=bash
# Self-test fixture for proof/run.sh (never part of the real inventory).
# Expected RED: an unchecked command fails; errexit must stop the scenario.
scenario() {
  false
  check "after the failure" true
}
