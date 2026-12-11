# shellcheck shell=bash
# Self-test fixture for proof/run.sh (never part of the real inventory).
# Expected RED: exits 0 before the scenario finishes.
scenario() {
  check "first step" true
  exit 0
}
