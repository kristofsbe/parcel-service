# shellcheck shell=bash
# Scenario: smoke. The app builds in this run, starts on a free port against PostGIS (Flyway
# migrates the schema) and reports healthy; the migration is checked in the database itself.
# Run by proof/run.sh with proof/lib/helpers.sh (check, track_pid, track_container, record_image,
# started_marker, free_port, ROOT, OUT, SEED).

# shellcheck source=proof/lib/service.sh
source "$ROOT/proof/lib/service.sh"

scenario() {
  local jar="$ROOT/app/target/parcel-service.jar" db_name db_port port

  check "app jar is built by this run" build_jar "$jar"

  PROOF_IMAGE=$(postgis_image)
  check "PostGIS image is pinned by digest" grep -Eq '^[^@]+@sha256:[0-9a-f]{64}$' <<<"$PROOF_IMAGE"
  check "PostGIS image $PROOF_IMAGE is available" docker pull -q "$PROOF_IMAGE"
  record_image postgis "$PROOF_IMAGE"

  db_name="parcel-service-proof-$$-$SEED"
  db_port=$(free_port)
  start_postgis "$db_name" "$db_port"
  check "PostGIS accepts TCP connections within 90 s" wait_for_db "$db_name" 90

  port=$(free_port)
  start_app "$jar" "$db_port" "$port"
  track_pid "$APP_PID"

  check "health endpoint reports UP within 90 s" \
    wait_for_health "http://127.0.0.1:$port/actuator/health" 90 "$APP_PID"
  check "flyway_schema_history has V1 datasets_and_parcels with success = true" \
    migration_applied "$db_name" 1 "datasets and parcels" "V1__datasets_and_parcels.sql"
}

# migration_applied <container> <version> <description> <script>: the row Flyway wrote, read with
# psql inside the database container (independent of the app's own logging).
migration_applied() {
  local row
  row=$(psql_at "$1" "select description, script, success from flyway_schema_history where version = '$2'")
  echo "flyway_schema_history version $2: $row"
  [[ "$row" == "$3|$4|t" ]]
}
