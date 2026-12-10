# shellcheck shell=bash
# Scenario: smoke. The app builds, starts on a free port against PostGIS (Flyway migrates the
# schema) and reports healthy.
# Sourced by proof/run.sh, which provides check, track_pid, free_port, ROOT, OUT, SEED.

scenario() {
  local jar="$ROOT/app/target/parcel-service.jar" image db_name db_port port pid
  (cd "$ROOT" && ./mvnw -q -DskipTests package) >"$OUT/build.log" 2>&1 || true
  check "app jar is built" test -s "$jar" || return 1

  # The same digest the integration tests use (root pom property postgis.image).
  image=$(sed -n 's:.*<postgis.image>\([^$<][^<]*\)</postgis.image>.*:\1:p' "$ROOT/pom.xml")
  check "PostGIS image $image is available" docker pull -q "$image" || return 1

  db_name="parcel-service-proof-$$-$SEED"
  db_port=$(free_port)
  # Attached docker run: its PID is tracked, and SIGTERM to it stops and removes the container.
  docker run --rm --name "$db_name" -p "127.0.0.1:$db_port:5432" \
    -e POSTGRES_DB=parcels -e POSTGRES_USER=parcels -e POSTGRES_PASSWORD=proof-only \
    "$image" >"$OUT/db.log" 2>&1 &
  track_pid "$!"
  check "PostGIS accepts TCP connections within 90 s" wait_for_db "$db_name" 90 || return 1

  port=$(free_port)
  SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:$db_port/parcels" \
    SPRING_DATASOURCE_USERNAME=parcels SPRING_DATASOURCE_PASSWORD=proof-only \
    java -jar "$jar" --server.port="$port" >"$OUT/app.log" 2>&1 &
  pid=$!
  track_pid "$pid"

  check "health endpoint reports UP within 90 s" \
    wait_for_health "http://127.0.0.1:$port/actuator/health" 90 "$pid"
  check "Flyway applied V1 datasets_and_parcels" \
    grep -q 'Successfully applied 1 migration' "$OUT/app.log"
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
    kill -0 "$pid" 2>/dev/null || { echo "app exited early"; return 1; }
    if curl -fsS "$url" 2>/dev/null | jq -e '.status == "UP"'; then return 0; fi
    sleep 1
  done
  echo "timed out waiting for $url"
  return 1
}
