# shellcheck shell=bash
# shellcheck disable=SC2016 # jq filters name jq variables ($a, $area) in single quotes on purpose
# Scenario: api-flow. The built jar against PostGIS, driven over HTTP only (curl + jq), in
# EPSG:3812 (?crs=EPSG:3812) on seeded synthetic coordinates: create a dataset, save parcel A, an
# overlapping B is refused naming A, a neighbour C sharing an edge is accepted, a stale edit is
# refused (412) and a missing If-Match too (428), then A is split by a stepped polyline (two bend
# points inside A, ADR-017) and a straight line ending on the edge shared with C. The oracle is the database itself, read with psql in the container (not the
# API): no two active parcels share interior, A is retired, the pieces cover A exactly and the
# piece areas sum to A's area, C got the cut vertex. Every request and response is saved as
# NN-<step>.http.txt in the output directory.
# Run by proof/run.sh with proof/lib/helpers.sh (check, track_pid, track_container, record_image,
# started_marker, free_port, ROOT, OUT, SEED).

# shellcheck source=proof/lib/service.sh
source "$ROOT/proof/lib/service.sh"

scenario() {
  local jar="$ROOT/app/target/parcel-service.jar" db port pid base crs="crs=EPSG:3812"
  local x0 y0 w h wc cx cy ds a c a_body etag_a1 etag_a2 split_body

  check "app jar is built by this run" build_jar "$jar"

  PROOF_IMAGE=$(postgis_image)
  check "PostGIS image is pinned by digest" grep -Eq '^[^@]+@sha256:[0-9a-f]{64}$' <<<"$PROOF_IMAGE"
  check "PostGIS image is available" docker pull -q "$PROOF_IMAGE"
  record_image postgis "$PROOF_IMAGE"

  db="parcel-service-proof-api-$$-$SEED"
  local db_port
  db_port=$(free_port)
  start_postgis "$db" "$db_port"
  check "PostGIS accepts TCP connections within 90 s" wait_for_db "$db" 90

  port=$(free_port)
  start_app "$jar" "$db_port" "$port"
  pid=$APP_PID
  track_pid "$pid"
  check "health endpoint reports UP within 90 s" \
    wait_for_health "http://127.0.0.1:$port/actuator/health" 90 "$pid"
  base="http://127.0.0.1:$port"

  # Seeded synthetic layout, all in integer millimetres (EPSG:3812, well inside the grid extent).
  # A = [x0, x0+w] x [y0, y0+h]; C = [x0+w, x0+w+wc] x [y0, y0+h] shares A's east edge.
  # B starts at A's centre (rounded down) and overlaps A's north-east quarter.
  # Cut 1 is a polyline: up at x0+cx from below A to y0+cy+h/4, east to x0+cx+w/4, up out of A
  # (bend points inside A, all on the grid); cut 2 is horizontal at y0+cy from west of A to a point
  # on the shared edge, so it crosses cut 1 once and C must get the vertex (x0+w, y0+cy).
  RNG_STATE=$(((SEED % 2147483648 + 2147483648) % 2147483648))
  rand x0 550000000 200000000
  rand y0 550000000 150000000
  rand w 40000 60000
  rand h 30000 50000
  rand wc 20000 30000
  rand cx $((w / 4)) $((w / 2))
  rand cy $((h / 4)) $((h / 2))
  jq -n --argjson seed "$SEED" --argjson x0 "$x0" --argjson y0 "$y0" --argjson w "$w" \
    --argjson h "$h" --argjson wc "$wc" --argjson cx "$cx" --argjson cy "$cy" \
    '{seed: $seed, unit: "mm (EPSG:3812 x 1000)", x0: $x0, y0: $y0, w: $w, h: $h, wc: $wc,
      cutX: ($x0 + $cx), cutY: ($y0 + $cy)}' >"$OUT/layout.json"
  echo "api-flow: seed $SEED layout $(jq -c . "$OUT/layout.json")"

  # 1. Dataset.
  http 01-create-dataset POST "$base/datasets" '{"name": "proof api-flow"}'
  check "create dataset: 201" status_is 201
  ds=$(jq -r .id "$HTTP_BODY")
  check "create dataset: id is a uuid" is_uuid "$ds"

  # 2. Parcel A.
  a_body=$(feature "A" "$(rect "$x0" "$y0" "$((x0 + w))" "$((y0 + h))")")
  http 02-create-a POST "$base/datasets/$ds/parcels?$crs" "$a_body"
  check "create A: 201" status_is 201
  a=$(jq -r .id "$HTTP_BODY")
  check "create A: ETag \"1\", version 1, area w*h" body_and_etag '"1"' \
    --argjson area2 $((2 * w * h)) \
    '.properties.version == 1 and (.properties.areaM2 * 2000000 | round) == $area2'

  # 3. B overlaps A: refused, the conflict names A with the overlap area.
  local bx=$((x0 + w / 2)) by=$((y0 + h / 2))
  http 03-create-b-overlapping POST "$base/datasets/$ds/parcels?$crs" \
    "$(feature "B" "$(rect "$bx" "$by" "$((bx + w))" "$((by + h))")")"
  check "create overlapping B: 422" status_is 422
  check "create overlapping B: problem type overlap, one conflict naming A with the overlap area" \
    body_is --arg a "$a" --argjson area $(((x0 + w - bx) * (y0 + h - by))) \
    '.type == "urn:parcel-service:problem:overlap" and .status == 422
     and (.conflicts | length) == 1 and .conflicts[0].parcelId == $a
     and (.conflicts[0].overlapAreaM2 * 1000000 | round) == $area'

  # 4. C shares A's east edge: accepted.
  http 04-create-c-neighbour POST "$base/datasets/$ds/parcels?$crs" \
    "$(feature "C" "$(rect "$((x0 + w))" "$y0" "$((x0 + w + wc))" "$((y0 + h))")")"
  check "create neighbour C on the shared edge: 201" status_is 201
  c=$(jq -r .id "$HTTP_BODY")

  # 5. Stale edit: two reads of A give the same ETag; the first write with it wins.
  http 05-get-a-first-client GET "$base/datasets/$ds/parcels/$a?$crs"
  check "first read of A: 200" status_is 200
  etag_a1=$(etag)
  http 06-get-a-second-client GET "$base/datasets/$ds/parcels/$a?$crs"
  check "second read of A: 200 with the same ETag" etag_equals "$etag_a1"
  http 07-put-a-first-client PUT "$base/datasets/$ds/parcels/$a?$crs" \
    "$(feature "A renamed by client 1" "$(rect "$x0" "$y0" "$((x0 + w))" "$((y0 + h))")")" \
    "If-Match: $etag_a1"
  check "first write with ETag $etag_a1: 200, version 2" body_and_etag '"2"' \
    '.properties.version == 2 and .properties.name == "A renamed by client 1"'
  etag_a2=$(etag)
  http 08-put-a-second-client-stale PUT "$base/datasets/$ds/parcels/$a?$crs" \
    "$(feature "A renamed by client 2" "$(rect "$x0" "$y0" "$((x0 + w))" "$((y0 + h))")")" \
    "If-Match: $etag_a1"
  check "second write with the same ETag $etag_a1: 412" status_is 412
  check "second write: problem type stale, currentVersion 2" body_is \
    '.type == "urn:parcel-service:problem:stale" and .currentVersion == 2'

  # 6. No If-Match.
  http 09-put-a-without-if-match PUT "$base/datasets/$ds/parcels/$a?$crs" \
    "$(feature "A without If-Match" "$(rect "$x0" "$y0" "$((x0 + w))" "$((y0 + h))")")"
  check "write without If-Match: 428" status_is 428
  check "write without If-Match: problem type precondition-required" body_is \
    '.type == "urn:parcel-service:problem:precondition-required"'

  # 7. Split A by a polyline and a line crossing it; the second ends on the edge shared with C.
  local sx=$((x0 + cx)) sy=$((y0 + cy + h / 4)) ex=$((x0 + cx + w / 4))
  split_body=$(jq -nc \
    --argjson l1 "[$(pos "$sx" $((y0 - 5000))), $(pos "$sx" "$sy"), $(pos "$ex" "$sy"),
                   $(pos "$ex" $((y0 + h + 5000)))]" \
    --argjson l2 "[$(pos $((x0 - 5000)) $((y0 + cy))), $(pos $((x0 + w)) $((y0 + cy)))]" \
    '{lines: [{type: "LineString", coordinates: $l1}, {type: "LineString", coordinates: $l2}]}')
  http 10-split-a POST "$base/datasets/$ds/parcels/$a/split?$crs" "$split_body" \
    "If-Match: $etag_a2"
  check "split A: 201" status_is 201
  check "split A: parent retired with 4 childIds, 4 pieces with parentId A" body_is --arg a "$a" \
    '.parent.id == $a and .parent.properties.status == "retired"
     and (.parent.properties.childIds | length) == 4
     and (.pieces | length) == 4
     and all(.pieces[]; .properties.parentId == $a and .properties.status == "active")
     and (.parent.properties.childIds | sort) == ([.pieces[].id] | sort)'
  check "split A: C in updatedNeighbours with version 2 and the vertex on the shared edge" \
    body_is --arg c "$c" --argjson v "$(pos $((x0 + w)) $((y0 + cy)))" \
    '[.updatedNeighbours[] | select(.id == $c)] as $n
     | ($n | length) == 1 and $n[0].properties.version == 2
       and any($n[0].geometry.coordinates[0][]; . == $v)'

  # 8. Oracle: the database, not the API.
  local expected_pieces=4
  check "db: no two active parcels of the dataset share interior (ST_Relate T******** on geom_mm)" \
    sql_equals "$db" 0 "
      select count(*) from parcel p join parcel q
        on p.dataset_id = q.dataset_id and p.id < q.id
      where p.dataset_id = '$ds' and p.status = 'active' and q.status = 'active'
        and ST_Relate(p.geom_mm, q.geom_mm, 'T********')"
  check "db: overlapping B was never stored (dataset holds A, C and the pieces only)" \
    sql_equals "$db" "$((2 + expected_pieces))" "select count(*) from parcel where dataset_id = '$ds'"
  check "db: A is retired at version 3 (create, rename, split)" \
    sql_equals "$db" "retired|3" "select status, version from parcel where id = '$a'"
  check "db: $expected_pieces active pieces with parent_id = A" \
    sql_equals "$db" "$expected_pieces" \
    "select count(*) from parcel where parent_id = '$a' and status = 'active'"
  check "db: A's stored doubled area is 2*w*h mm2 (the generated rectangle)" \
    sql_equals "$db" "$((2 * w * h))" \
    "select (2 * ST_Area(geom_mm))::bigint from parcel where id = '$a'"
  # The cut points are axis-aligned grid points on A's edges, so A with the inserted vertices
  # encloses the same region as A: the pieces' doubled areas must sum to A's exactly, and their
  # union must equal A with an empty symmetric difference.
  check "db: sum of the pieces' doubled mm2 areas equals A's doubled mm2 area" \
    sql_equals "$db" "$((2 * w * h))|$((2 * w * h))" "
      select (2 * (select sum(ST_Area(geom_mm)) from parcel where parent_id = '$a'))::bigint,
             (2 * ST_Area(geom_mm))::bigint
      from parcel where id = '$a'"
  check "db: union of the pieces equals A (ST_Equals, symmetric difference area 0)" \
    sql_equals "$db" "t|0" "
      select ST_Equals(u, p), ST_Area(ST_SymDifference(u, p))
      from (select (select ST_Union(geom_mm) from parcel where parent_id = '$a') as u,
                   geom_mm as p
            from parcel where id = '$a') s"
  check "db: C is active at version 2, has the vertex (x0+w, y0+cy) and kept its area" \
    sql_equals "$db" "active|2|1|$((2 * wc * h))" "
      select status, version,
             (select count(*) from ST_DumpPoints(geom_mm) d
               where ST_X(d.geom) = $((x0 + w)) and ST_Y(d.geom) = $((y0 + cy))),
             (2 * ST_Area(geom_mm))::bigint
      from parcel where id = '$c'"
}

# --- seeded generator (own LCG, so the layout does not depend on bash's RANDOM) ---

# rand <var> <base> <span>: sets <var> to base + a value in [0, span), from the top 23 bits of two
# LCG steps (46 bits). Never call it in a subshell: RNG_STATE must advance in the scenario's shell.
rand() {
  local hi
  RNG_STATE=$(((RNG_STATE * 1103515245 + 12345) % 2147483648))
  hi=$((RNG_STATE >> 8))
  RNG_STATE=$(((RNG_STATE * 1103515245 + 12345) % 2147483648))
  printf -v "$1" '%d' $(($2 + ((hi << 23) | (RNG_STATE >> 8)) % $3))
}

# --- geometry text in EPSG:3812 metres, from integer millimetres ---

# metres <mm>: "650000.123".
metres() {
  printf '%d.%03d' $(($1 / 1000)) $(($1 % 1000))
}

# pos <x-mm> <y-mm>: a JSON position.
pos() {
  printf '[%s, %s]' "$(metres "$1")" "$(metres "$2")"
}

# rect <x1> <y1> <x2> <y2>: a closed counter-clockwise ring as a JSON array of positions.
rect() {
  printf '[%s, %s, %s, %s, %s]' "$(pos "$1" "$2")" "$(pos "$3" "$2")" "$(pos "$3" "$4")" \
    "$(pos "$1" "$4")" "$(pos "$1" "$2")"
}

# feature <name> <ring>: a ParcelInput.
feature() {
  jq -nc --arg name "$1" --argjson ring "$2" \
    '{type: "Feature", geometry: {type: "Polygon", coordinates: [$ring]}, properties: {name: $name}}'
}

# --- HTTP with a trace ---

# http <step> <method> <url> [body] [header...]: one request with curl. Sets HTTP_STATUS,
# HTTP_BODY and HTTP_HEADERS (files, overwritten by the next request) and writes request and
# response to $OUT/<step>.http.txt.
http() {
  local step=$1 method=$2 url=$3 body=${4:-} trace="$OUT/$1.http.txt"
  shift 3
  (($# == 0)) || shift
  local -a args=(-sS -X "$method" -D "$OUT/.http-headers" -o "$OUT/.http-body"
    -w '%{http_code}' -H 'Accept: application/geo+json, application/json, application/problem+json')
  [[ -z "$body" ]] || args+=(-H 'Content-Type: application/json' --data-binary "$body")
  local h
  for h in "$@"; do args+=(-H "$h"); done
  HTTP_STATUS=$(curl "${args[@]}" "$url")
  HTTP_BODY="$OUT/last-response.body"
  HTTP_HEADERS="$OUT/last-response.headers"
  mv "$OUT/.http-body" "$HTTP_BODY"
  tr -d '\r' <"$OUT/.http-headers" >"$HTTP_HEADERS"
  rm -f "$OUT/.http-headers"
  {
    echo "$method $(sed -E 's#^https?://[^/]+##' <<<"$url")"
    for h in "$@"; do echo "$h"; done
    if [[ -n "$body" ]]; then
      echo "Content-Type: application/json"
      echo
      jq . <<<"$body"
    fi
    echo
    echo "--- response"
    cat "$HTTP_HEADERS"
    if [[ -s "$HTTP_BODY" ]]; then
      jq . "$HTTP_BODY" 2>/dev/null || cat "$HTTP_BODY"
    fi
  } >"$trace"
  echo "api-flow: $step $method -> $HTTP_STATUS"
}

status_is() {
  echo "HTTP status $HTTP_STATUS, expected $1"
  [[ "$HTTP_STATUS" == "$1" ]]
}

# body_is [jq options...] <filter>: the filter must be true on the last response body.
body_is() {
  jq -e "$@" "$HTTP_BODY" || {
    jq -c . "$HTTP_BODY"
    return 1
  }
}

# etag: the ETag header of the last response.
etag() {
  sed -n 's/^[Ee][Tt][Aa][Gg]: *//p' "$HTTP_HEADERS" | head -n 1
}

etag_equals() {
  echo "HTTP $HTTP_STATUS, ETag $(etag), expected $1"
  [[ "$HTTP_STATUS" == 200 && "$(etag)" == "$1" ]]
}

# body_and_etag <etag> [jq options...] <filter>: status 200/201, that ETag, and the filter.
body_and_etag() {
  local want=$1
  shift
  echo "HTTP $HTTP_STATUS, ETag $(etag), expected $want"
  [[ "$HTTP_STATUS" == 20[01] && "$(etag)" == "$want" ]] && body_is "$@"
}

is_uuid() {
  echo "$1"
  [[ "$1" =~ ^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$ ]]
}

# sql_equals <container> <expected> <sql>: the query's output (fields joined by '|') must equal
# the expected text.
sql_equals() {
  local got
  got=$(psql_at "$1" "$3")
  echo "sql: $(tr -s ' \n' ' ' <<<"$3")"
  echo "got: $got, expected: $2"
  [[ "$got" == "$2" ]]
}
