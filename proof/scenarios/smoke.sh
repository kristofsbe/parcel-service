# shellcheck shell=bash
# Scenario: smoke. The app builds in this run, starts on a free port against PostGIS (Flyway
# migrates the schema) and reports healthy; the migration is checked in the database itself.
# Run by proof/run.sh with proof/lib/helpers.sh (check, track_pid, track_container, record_image,
# started_marker, free_port, ROOT, OUT, SEED).

scenario() {
  local jar="$ROOT/app/target/parcel-service.jar" image db_name db_port port pid

  check "app jar is built by this run" build_jar "$jar"

  # The same digest the integration tests use (root pom property postgis.image).
  image=$(sed -n 's:.*<postgis.image>\([^$<][^<]*\)</postgis.image>.*:\1:p' "$ROOT/pom.xml")
  check "PostGIS image is pinned by digest" grep -Eq '^[^@]+@sha256:[0-9a-f]{64}$' <<<"$image"
  check "PostGIS image $image is available" docker pull -q "$image"
  record_image postgis "$image"

  db_name="parcel-service-proof-$$-$SEED"
  db_port=$(free_port)
  # Attached docker run: its PID is tracked, and SIGTERM to it stops and removes the container.
  # The container is tracked too, so the runner fails the run if it cannot be removed.
  docker run --rm --name "$db_name" -p "127.0.0.1:$db_port:5432" \
    -e POSTGRES_DB=parcels -e POSTGRES_USER=parcels -e POSTGRES_PASSWORD=proof-only \
    "$image" >"$OUT/db.log" 2>&1 &
  track_pid "$!"
  track_container "$db_name"
  check "PostGIS accepts TCP connections within 90 s" wait_for_db "$db_name" 90

  port=$(free_port)
  SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:$db_port/parcels" \
    SPRING_DATASOURCE_USERNAME=parcels SPRING_DATASOURCE_PASSWORD=proof-only \
    java -jar "$jar" --server.port="$port" >"$OUT/app.log" 2>&1 &
  pid=$!
  track_pid "$pid"

  check "health endpoint reports UP within 90 s" \
    wait_for_health "http://127.0.0.1:$port/actuator/health" 90 "$pid"
  check "flyway_schema_history has V1 datasets_and_parcels with success = true" \
    migration_applied "$db_name" 1 "datasets and parcels" "V1__datasets_and_parcels.sql"
}

# build_jar <jar>: the jar must come from a successful package in this run, never an old build.
build_jar() {
  local jar=$1
  rm -f "$jar"
  if ! (cd "$ROOT" && ./mvnw -q -DskipTests package) >"$OUT/build.log" 2>&1; then
    echo "mvnw package failed (see build.log)"
    return 1
  fi
  [[ -s "$jar" && "$jar" -nt "$(started_marker)" ]] || {
    echo "no fresh $jar after package"
    return 1
  }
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

# migration_applied <container> <version> <description> <script>: the row Flyway wrote, read with
# psql inside the database container (independent of the app's own logging).
migration_applied() {
  local row
  row=$(docker exec "$1" psql -U parcels -d parcels -tA -F '|' -c \
    "select description, script, success from flyway_schema_history where version = '$2'")
  echo "flyway_schema_history version $2: $row"
  [[ "$row" == "$3|$4|t" ]]
}
