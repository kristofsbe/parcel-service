# shellcheck shell=bash
# Self-test fixture for proof/run.sh (never part of the real inventory).
# Expected RED: fails while the file is loaded, before scenario runs.
no_such_command_in_proof_selftest
scenario() {
  check "never reached" true
}
