# shellcheck shell=bash
# Shared steps for scenarios that run the real service or its Maven tests. A scenario sources it
# with `source "$ROOT/proof/lib/service.sh"` (after proof/lib/helpers.sh, which the runner loads).

# build_jar <jar>: the jar must come from a successful package in this run, never an old build.
build_jar() {
  local jar=$1
  rm -f "$jar"
  if ! (cd "$ROOT" && ./mvnw -q -B -DskipTests package) >"$OUT/build.log" 2>&1; then
    echo "mvnw package failed (see build.log)"
    return 1
  fi
  [[ -s "$jar" && "$jar" -nt "$(started_marker)" ]] || {
    echo "no fresh $jar after package"
    return 1
  }
}

# postgis_image: the digest the integration tests use (root pom property postgis.image).
postgis_image() {
  sed -n 's:.*<postgis.image>\([^$<][^<]*\)</postgis.image>.*:\1:p' "$ROOT/pom.xml"
}

# start_postgis <container> <host-port>: attached `docker run --rm`, so SIGTERM to its tracked PID
# stops and removes the container; the container is tracked too, so the runner fails the run if
# it cannot be removed. Needs PROOF_IMAGE (checked and pulled by the caller).
start_postgis() {
  docker run --rm --name "$1" -p "127.0.0.1:$2:5432" \
    -e POSTGRES_DB=parcels -e POSTGRES_USER=parcels -e POSTGRES_PASSWORD=proof-only \
    "$PROOF_IMAGE" >"$OUT/db.log" 2>&1 &
  track_pid "$!"
  track_container "$1"
}

# start_app <jar> <db-port> <app-port>: the jar against the database; sets APP_PID (call it
# directly, not in a subshell). The caller tracks the PID.
start_app() {
  SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:$2/parcels" \
    SPRING_DATASOURCE_USERNAME=parcels SPRING_DATASOURCE_PASSWORD=proof-only \
    java -jar "$1" --server.port="$3" >"$OUT/app.log" 2>&1 &
  # shellcheck disable=SC2034 # read by the scenario
  APP_PID=$!
}

# wait_for_db <container> <seconds>: pg_isready over TCP, which stays closed while the image's
# init scripts run on the unix socket.
wait_for_db() {
  local name=$1 deadline=$((SECONDS + $2))
  while ((SECONDS < deadline)); do
    if docker exec "$name" pg_isready -q -h 127.0.0.1 -U parcels -d parcels 2>/dev/null; then
      return 0
    fi
    sleep 1
  done
  echo "timed out waiting for $name"
  return 1
}

# wait_for_health <url> <seconds> <pid>: polls until status is UP; gives up if the app exits.
wait_for_health() {
  local url=$1 deadline=$((SECONDS + $2)) pid=$3
  while ((SECONDS < deadline)); do
    kill -0 "$pid" 2>/dev/null || {
      echo "app exited early"
      return 1
    }
    if curl -fsS "$url" 2>/dev/null | jq -e '.status == "UP"'; then return 0; fi
    sleep 1
  done
  echo "timed out waiting for $url"
  return 1
}

# psql_at <container> <sql>: one query with psql inside the database container (unaligned, tuples
# only, '|' between fields). Reads the tables directly, not through the service.
psql_at() {
  docker exec "$1" psql -U parcels -d parcels -v ON_ERROR_STOP=1 -At -F '|' -c "$2"
}

# run_failsafe_it <class> <log>: a clean build of core, adapters and app, then failsafe for that
# one integration test class only (no unit tests). Returns Maven's exit code. `clean` matters:
# target/ can hold classes of tests that no longer exist.
run_failsafe_it() {
  (cd "$ROOT" && ./mvnw -B -ntp clean verify -pl app -am \
    -Dit.test="$1" -Dfailsafe.failIfNoSpecifiedTests=false \
    -Dtest=NoUnitTests -Dsurefire.failIfNoSpecifiedTests=false) >"$2" 2>&1
}

# judge_failsafe_it <class-fqn>: clean build and failsafe for that class (run_failsafe_it), then
# checks on its XML report: fresh, tests > 0, no failures, errors or skips, one assertion per test
# case, Maven exit 0. Report and Maven log land in $OUT.
judge_failsafe_it() {
  local class=$1 short=${1##*.} report mvn_exit=0 tests failures errors skipped name state n
  report=$(failsafe_report "$class")
  rm -f "$report"
  run_failsafe_it "$short" "$OUT/maven.log" || mvn_exit=$?
  [[ ! -f "$report" ]] || cp "$report" "$OUT/"
  record_image postgis "$(postgis_image)"

  check "failsafe wrote a fresh report for $short" \
    test -s "$report" -a "$report" -nt "$(started_marker)"
  tests=$(xml_attr "$report" tests)
  failures=$(xml_attr "$report" failures)
  errors=$(xml_attr "$report" errors)
  skipped=$(xml_attr "$report" skipped)
  n=$(testcases "$report" | wc -l)
  echo "$short: tests=$tests failures=$failures errors=$errors skipped=$skipped testcases=$n"
  check "$short: tests ran ($tests)" test "${tests:-0}" -gt 0
  check "$short: failures = 0 and errors = 0 (failures=$failures errors=$errors)" \
    test "$failures" = 0 -a "$errors" = 0
  check "$short: skipped = 0 ($skipped)" test "$skipped" = 0
  check "$short: one testcase element per counted test ($n of $tests)" test "$n" -eq "$tests"
  while IFS='|' read -r name state; do
    check "$short $name: $state" test "$state" = pass
  done < <(testcases "$report")
  check "Maven verify exited 0 (see maven.log)" test "$mvn_exit" = 0
}

# failsafe_report <class-fqn>: path of failsafe's XML report for that class.
failsafe_report() {
  echo "$ROOT/app/target/failsafe-reports/TEST-$1.xml"
}

# xml_attr <file> <attribute>: an attribute of the <testsuite> root element.
xml_attr() {
  sed -n "s/.*<testsuite [^>]* $2=\"\([^\"]*\)\".*/\1/p" "$1" | head -n 1
}

# testcases <file>: one line per <testcase>: "<name>|<state>", state pass, failure, error or
# skipped. Plain awk (no XML tool on the runner), so it relies on failsafe's layout: one
# <testcase ...> start tag per line, its outcome element (if any) before the next testcase. The
# caller cross-checks the result against the suite's own tests/failures/errors counts.
testcases() {
  awk '
    /<testcase / {
      if (name != "") print name "|" state
      match($0, / name="[^"]*"/)
      name = substr($0, RSTART + 7, RLENGTH - 8)
      gsub(/&quot;/, "\"", name); gsub(/&apos;/, "'\''", name)
      gsub(/&lt;/, "<", name); gsub(/&gt;/, ">", name); gsub(/&amp;/, "\\&", name)
      state = "pass"
    }
    /<failure[ >\/]/ && name != "" { state = "failure" }
    /<error[ >\/]/ && name != "" { state = "error" }
    /<skipped[ >\/]/ && name != "" { state = "skipped" }
    END { if (name != "") print name "|" state }
  ' "$1"
}
