# shellcheck shell=bash
# Helpers for proof scenarios. proof/run.sh sources this file and the scenario into a fresh
# `bash -euo pipefail` process, then calls `scenario`. Provided: ROOT, OUT, SEED and the functions
# below. Cleanup is done by the runner after the scenario process ends, also when it crashed.

# check <name> <command...>: runs the command and records one assertion. Returns the result, so an
# unguarded failing check ends the scenario (errexit).
check() {
  local name=$1 pass=false
  shift
  echo "--- $name" >>"$OUT/assertions.log"
  if "$@" >>"$OUT/assertions.log" 2>&1; then pass=true; fi
  jq -nc --arg name "$name" --argjson pass "$pass" '{name: $name, pass: $pass, source: "scenario"}' \
    >>"$OUT/assertions.jsonl"
  echo "proof: [$([[ $pass == true ]] && echo PASS || echo FAIL)] $name"
  [[ $pass == true ]]
}

# track_pid <pid> [grace-seconds]: the runner sends SIGTERM after the scenario and fails the run if
# the process is still alive after the grace period (default 30 s).
track_pid() {
  echo "pid $1 ${2:-30}" >>"$OUT/cleanup.list"
}

# track_container <name>: the runner removes the container after the scenario (if it still exists)
# and fails the run if it cannot.
track_container() {
  echo "container $1" >>"$OUT/cleanup.list"
}

# record_image <key> <image-ref>: listed under imageDigests in summary.json.
record_image() {
  jq -nc --arg key "$1" --arg ref "$2" '{($key): $ref}' >>"$OUT/images.jsonl"
}

# started_marker: a file created just before the scenario process started (for freshness checks).
started_marker() {
  echo "$OUT/.started"
}

# free_port: a TCP port nobody listens on, so parallel worktrees do not collide.
free_port() {
  local port
  for _ in $(seq 1 50); do
    port=$((20000 + RANDOM % 20000))
    if ! (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; then
      echo "$port"
      return 0
    fi
  done
  return 1
}
