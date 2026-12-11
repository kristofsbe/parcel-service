# shellcheck shell=bash
# Self-test fixture for proof/run.sh (never part of the real inventory).
# Expected GREEN: one passing assertion.
scenario() {
  check "true holds" true
}
