# shellcheck shell=bash
# Scenario: smoke. The app builds, starts on a free port and reports healthy.
# Sourced by proof/run.sh, which provides check, track_pid, free_port, ROOT, OUT, SEED.

scenario() {
  local jar="$ROOT/app/target/parcel-service.jar" port pid
  (cd "$ROOT" && ./mvnw -q -DskipTests package) >"$OUT/build.log" 2>&1 || true
  check "app jar is built" test -s "$jar" || return 1

  port=$(free_port)
  java -jar "$jar" --server.port="$port" >"$OUT/app.log" 2>&1 &
  pid=$!
  track_pid "$pid"

  check "health endpoint reports UP within 90 s" \
    wait_for_health "http://127.0.0.1:$port/actuator/health" 90 "$pid"
}

# wait_for_health <url> <seconds> <pid>: polls until status is UP; gives up if the app exits.
wait_for_health() {
  local url=$1 deadline=$((SECONDS + $2)) pid=$3
  while ((SECONDS < deadline)); do
    kill -0 "$pid" 2>/dev/null || { echo "app exited early"; return 1; }
    if curl -fsS "$url" 2>/dev/null | jq -e '.status == "UP"'; then return 0; fi
    sleep 1
  done
  echo "timed out waiting for $url"
  return 1
}
