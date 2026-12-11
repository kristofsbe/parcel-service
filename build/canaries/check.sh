#!/usr/bin/env bash
# Compiler canaries: compiles build/canaries/* with the gate compiler configuration and requires
# every module to fail with its own check id. Goes red when Error Prone, NullAway or
# failOnWarning is switched off or misconfigured in build/gates/pom.xml or .mvn/.
set -euo pipefail
cd "$(dirname "$0")/../.."

log=$(mktemp)
trap 'rm -f "$log"' EXIT
if ./mvnw -f build/canaries/pom.xml --fail-at-end -Dspotless.check.skip=true clean compile >"$log" 2>&1; then
  echo "canaries: the known-bad sources compiled; a compiler gate is off" >&2
  exit 1
fi

status=0
# expect <module> <pattern>: the module failed, and its sources produced the pattern as an error
# (a check demoted to warning level does not count).
expect() {
  local module=$1 pattern=$2
  if ! grep -Eq "canary $module [. ]*FAILURE" "$log"; then
    echo "canaries: module $module did not fail to compile" >&2
    status=1
  elif ! grep -F "[ERROR] " "$log" | grep -F "/build/canaries/$module/" | grep -Fq "$pattern"; then
    echo "canaries: module $module failed without an error $pattern" >&2
    status=1
  else
    echo "canaries: $module rejected with $pattern"
  fi
}
expect errorprone "[DeadException]"
expect nullaway "[NullAway]"
expect warnings "warnings found and -Werror specified"

if ((status != 0)); then
  sed 's/^/    | /' "$log" >&2
fi
exit "$status"
