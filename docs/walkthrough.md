# Split a field over HTTP

This is the example from the [animation](../README.md). Two editors have opened the same field. One submits a split. The other tries to submit a second split from the old version.

Start the [local service](../README.md#run-locally) from the current branch. In another terminal, run the blocks below in order from the repository root. They use Bash, curl and the jq version installed by mise. The coordinates are Belgian Lambert 2008 metres.

## 1. Create two adjacent fields

A and B are both 100 m squares. They share the line at easting 650100.

```bash
base=http://localhost:8080
dataset=$(curl -fsS "$base/datasets" --json '{"name":"Field survey"}' | mise exec -- jq -er .id)
parcels="$base/datasets/$dataset/parcels"
crs='?crs=EPSG:3812'

field_a='{
  "type":"Feature", "properties":{"name":"A"},
  "geometry":{"type":"Polygon","coordinates":[[
    [650000,670000],[650100,670000],[650100,670100],[650000,670100],[650000,670000]
  ]]}
}'
field_b='{
  "type":"Feature", "properties":{"name":"B"},
  "geometry":{"type":"Polygon","coordinates":[[
    [650100,670000],[650200,670000],[650200,670100],[650100,670100],[650100,670000]
  ]]}
}'
a=$(curl -fsS "$parcels$crs" --json "$field_a" | mise exec -- jq -er .id)
b=$(curl -fsS "$parcels$crs" --json "$field_b" | mise exec -- jq -er .id)
```

Rename A before the survey. The first save advances its version from 1 to 2. Both editors now have the same starting point, with `ETag: "2"`.

```bash
renamed=$(echo "$field_a" | mise exec -- jq '.properties.name = "North field"')
curl -fsi -X PUT "$parcels/$a$crs" -H 'If-Match: "1"' --json "$renamed"
```

## 2. Cut A halfway up

The line extends ten metres beyond each side of A. The server clips the line at the edges of the field being split. The neighbour B gains the point `[650100,670050]` on its western edge.

```bash
plan='{"lines":[{"type":"LineString","coordinates":[[649990,670050],[650110,670050]]}]}'
curl -fsS "$parcels/$a/split$crs" -H 'If-Match: "2"' --json "$plan" |
  mise exec -- jq '{
    parent: .parent.properties.status,
    areas: [.pieces[].properties.areaM2],
    neighbours: [.updatedNeighbours[].properties.name]
  }'
```

Expected response after `201 Created` (abridged)

```json
{"parent":"retired","areas":[5000,5000],"neighbours":["B"]}
```

Read B back to see the inserted point. Its area stays at 10,000 m² and its version increases to 2.

```bash
curl -fsS "$parcels/$b$crs" |
  mise exec -- jq '{area: .properties.areaM2, version: .properties.version, ring: .geometry.coordinates[0]}'
```

## 3. Submit the other editor’s old copy

```bash
curl -si "$parcels/$a/split$crs" -H 'If-Match: "2"' --json "$plan"
```

The current branch returns `412 Precondition Failed` with `currentVersion: 3`. The two plots and B stay unchanged. Reload the current parcels before making another edit.

The [HTTP contract test](../app/src/test/java/be/kristofs/parcels/app/api/ApiContractIT.java) also forces a conflict after the writes have started and checks that every change rolls back. The separate `mise run proof api-flow` scenario exercises a more complex split into four plots and checks the stored rows with SQL.
