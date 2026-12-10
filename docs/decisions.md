# Decisions

Short records of design choices, spike results and rejected agent changes. Newest last.

## ADR-001 · API contract v0.1 (2026-12-11)

`contracts/openapi.yaml` is the contract. parcel-editor's REST adapter is written against it. Released as a GitHub release asset (`contract-v0.1.0`) so other repos pin it by URL and sha256.

- Parcels are GeoJSON Features. `Polygon` with one ring only; holes and multipolygons are out of scope.
- Default geometry CRS is WGS84 (RFC 7946). `?crs=EPSG:3812` gives Belgian Lambert 2008 metres, so a client that already works on the grid avoids a projection round trip.
- All input is snapped to the EPSG:3812 1 mm grid before validation. Area is planar area in EPSG:3812 of the snapped shape.
- Overlap means the interiors intersect (`ST_Intersects AND NOT ST_Touches`). Containment and equality count. Shared edges are allowed. The 422 response lists every conflicting parcel with the overlap geometry.
- Optimistic locking: `version` is the ETag (strong, `"<n>"`). `If-Match` is required on PUT, DELETE and split: missing gives 428, stale gives 412 with `currentVersion`.
- A split plan is one request with one or more lines. The parent is retired, not deleted, so lineage stays readable. Boundary points of the cut are inserted into active neighbours sharing that edge in the same transaction; those neighbours are returned with their new versions.
- Parcels belong to a dataset. The dataset is the unit of the advisory lock that serializes writers.
- Reason codes for invalid geometry and invalid splits are open string sets. They are aligned with parcel-geom's codes once its fixtures are published; clients accept unknown codes.
- No authentication in v1. The service is never deployed publicly (see plan: video only).
