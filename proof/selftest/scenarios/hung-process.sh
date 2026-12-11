# shellcheck shell=bash
# Self-test fixture for proof/run.sh (never part of the real inventory).
# Expected RED: a tracked process ignores SIGTERM; cleanup must kill it and fail the run.
scenario() {
  (
    trap '' TERM
    exec sleep 300
  ) &
  track_pid "$!" 1
  echo "$!" >"$OUT/hung.pid"
  check "process started" kill -0 "$!"
}
