# Geometry fixtures

Shared test cases for parcel geometry. `packages/parcel-geom` is tested against them, and other implementations (JTS, PostGIS) can use them without Node.

- `VERSION`: fixtures version (semver). Every file carries the same `version`.
- `grid.json`: the grid and every rule the cases depend on: EPSG:3812 in integer millimetres, the proj4 string (with and without `+type=crs`), input shapes, the extent, ring encoding and canonical form, validity rules, snapping (round half up, as JTS `PrecisionModel(1.0)`), the shared-edge rule, cut lines (polylines of 2 to 64 points), the WGS84 round-trip rule (9 decimals) and its cross-engine tolerance, the cut area bound, the default minimum area, the divide-by-area tolerance and what of a divide result is normative, and the check order.
- `schema/fixtures.schema.json`: JSON Schema (2020-12) for the case files, including every reason code.
- `schema/results.schema.json`: JSON Schema for `results.json`, the output of `packages/parcel-geom/scripts/gen-results.ts` over these cases.
- `schema/grid.schema.json`: JSON Schema for `grid.json`.

## Case files

| File                 | Cases | What                                                                                           |
| -------------------- | ----- | ---------------------------------------------------------------------------------------------- |
| `validate.json`      | 31    | Valid and invalid rings, canonical form, exactness on long edges                               |
| `cut.json`           | 39    | Single cuts: convex, concave, through vertices, along edges, snapping, minimum area, polylines |
| `split-plan.json`    | 20    | Several lines at once: crossings, concurrent lines, parallel lines, polylines, refusals        |
| `divide.json`        | 10    | Split off an area, equal parts, concave angle refusal                                          |
| `neighbour-cut.json` | 15    | Cuts next to neighbours: shared and partly shared edges, T-junctions, check order              |
| `roundtrip.json`     | 9     | Grid points and their WGS84 form                                                               |

Each case has a stable kebab-case `id`, a `description`, an `input` in grid millimetres and an `expected` outcome. Expected values were worked out by hand from the rules in `grid.json` (checked with a separate BigInt calculation), not taken from the implementation. Where a case has no hand-computable value (for example `pieceAreas2Mm2` on a slanted field), only the checkable parts are given (piece count, tolerance).

Conventions:

- Areas are doubled areas in mm², written as decimal strings (`area2Mm2`), so they stay exact. `pieceAreas2Mm2` lists are sorted ascending.
- `inserted` lists the grid points a cut adds as vertices of the target, sorted by x, then y: points where a line meets an edge (snapped) and crossings of plan lines. Bend points of a line are not listed: they are input points, not computed, although they become vertices of the pieces. Vertices copied from a neighbour to conform a partly shared edge are not listed, and neither is a target vertex that a cut passes through and that is copied into a neighbour edge; both lie exactly on the edge and do not change any area. Neighbour cases list such vertices under the neighbour's `contains`.
- `validate.json` cases carry `jtsValid`: what JTS `IsValidOp` says for the same ring. It differs from `ok` only where a parcel rule is stricter (out of extent, non-integer coordinates, empty ring).
- `roundtrip.json` WGS84 values are parcel-geom's output (proj4 2.23.0 and the proj4 string in `grid.json`); the projection origin case is exact by definition. They are exact for parcel-geom. Another engine compares with a tolerance on the degrees and exactly on the grid (see WGS84 round trip below).
- `divide.json` `pieceAreas2Mm2` values are parcel-geom's reference output, not a requirement (see Divide by area below).
- All shapes are synthetic. They sit near x 650 km, y 670 km in EPSG:3812 only to use realistic coordinate sizes.

## Shared rules

These are the rules another implementation (for example JTS and PostGIS) has to follow to reproduce the results. `grid.json` states each one as a field; the field name is given in brackets.

### Units: millimetres here, metres in the parcel-service API (`metres`)

Fixtures use EPSG:3812 in integer millimetres. parcel-service's API uses EPSG:3812 in metres. 1 mm = 0.001 m, so a grid coordinate in metres has exactly 3 decimals (650058333 mm = 650058.333 m). Convert as decimals (`BigDecimal.valueOf(mm, 3)`, `movePointRight(3)`), not by floating-point arithmetic. A metre value with more than 3 decimals is not a grid point.

### Snapping and shared edges (`snapping`, `sharedEdgeRule`)

- A point computed by a cut (where a cut meets a boundary, or where two cuts cross) is rounded to the 1 mm grid once, per axis, with floor(v + 1/2): round half toward +infinity (50000.5 becomes 50001, -0.5 becomes 0). This is Java `Math.round` and JTS `PrecisionModel(1.0)`, applied to the exact value. Compute the intersection exactly (rationals) before rounding; a double can land on the wrong side of a tie. Intersections at existing vertices are used as they are.
- The same snapped vertex is inserted into every ring whose boundary contains the exact point: both pieces, the parent and every neighbour that has the exact point strictly inside one of its edges, in the same operation.
- This also holds when a cut ends at an existing vertex of the target. That vertex is not snapped and adds nothing to the target, but if it lies strictly inside a neighbour's edge (a T-junction in the input), it is inserted into that edge. Nothing moves; the neighbour's edge then ends where the cut ends (`neighbour-cut.json`: `cut-through-target-vertex-inside-neighbour-edge`, `plan-through-target-vertex-inside-neighbour-edge`, `cut-through-vertex-on-neighbour-edge`).
- If a neighbour shares only part of the edge, the end points of the shared part are first inserted into both edges (they lie exactly on the edge, so nothing moves); the snapped vertex then goes into identical edges. This holds for every edge that gets a snapped vertex, also when the exact point lies outside the shared part.
- Afterwards every ring must be valid and no two interiors may intersect, or the whole operation is refused (`cut-snap-invalid`).

### Cut lines (`cutLine`)

- A cut line is a polyline (LineString) of 2 to 64 integer grid points. A two-point line is a straight cut. The count is taken as given; consecutive repeated points are then dropped.
- The line must be simple: no two non-adjacent segments share a point (no crossing, no touching, no closed line) and no two adjacent segments fold back over each other (`cut-self-intersects`).
- The first and last points lie outside the parcel or on its boundary (else `cut-endpoint-inside`). The parts outside the parcel are dropped: ends that stick out are trimmed to the boundary. Bend points may lie inside, outside or on the boundary.
- A valid cut crosses the boundary exactly twice (in once, out once) and the part in between stays strictly inside. That part (the chord) runs from a boundary point through the bend points to a boundary point. The two boundary points are computed exactly, snapped once and inserted as in the shared-edge rule; the bend points inside become vertices of both pieces unchanged.
- Refusals for the crossing: no stretch inside is `cut-misses-parcel`; one straight segment inside more than once (it crosses a concave part, or touches a reflex corner from inside) is `cut-more-than-two-pieces`; every segment inside at most once but the line inside in two or more stretches (it leaves and comes back, or a bend point touches the boundary from inside) is `cut-reenters-parcel`. For a two-point line the old meanings are unchanged.
- Split plans: each line must be a valid cut on its own. Lines may cross each other any number of times, touch, and share stretches. Every point where two chords meet is a node; computed crossings are snapped once. Two lines with the same chord (ignoring direction and straight-through bend points) are `plan-duplicate-line`.
- Divide by area still uses straight two-point lines.

### WGS84 round trip (`wgs84`)

- grid to WGS84: inverse projection, then round the degrees to 9 decimals, half up on the binary value (`toFixed(9)`, `new BigDecimal(double).setScale(9, HALF_UP)`).
- WGS84 to grid: project, multiply metres by 1000, round half toward +infinity (`Math.round`).
- With these rules toGrid(fromGrid(p)) == p for every grid point in the extent, so WGS84 → 3812 → grid → WGS84 → grid always lands on the same grid point. 9 decimals is the smallest count that guarantees this: 1e-9 degree is at most 0.11 mm on the ground, so the rounding stays within 0.06 mm; with 8 decimals the error reaches 0.56 mm.
- The projection string (`proj4`) ends in `+type=crs`, a PROJ marker with no projection parameter. proj4 (JavaScript) ignores it; some engines reject it (Proj4J 1.4.2 does). Such an engine may drop it: `proj4WithoutTypeCrs` is the same string without it, and proj4 gives identical results for both.
- Across engines (`wgs84.crossEngine`): correct engines differ by about 1e-11 degree before rounding, so near a rounding boundary their 9-decimal values can differ by one unit (about 1% of points; `roundtrip.json/extent-min-corner` is one: PROJ gives latitude 49.293475017, proj4 49.293475016). Another engine passes a round-trip case when its degrees are within 2e-9 of `expected.lonLat` on each axis, and both its own value and `expected.lonLat` project back to `input.grid` exactly. 2e-9 allows one unit plus the binary representation; with the half unit of rounding that is at most 2.5e-9 degree, or 0.28 mm on the ground, so the value still rounds back to the same millimetre. The 9-decimal half-up rule stays exact for parcel-geom's own output.

### Area conservation for cuts and split plans (`splitConservation`)

- Against the parent with inserted vertices: exact. The doubled areas of the pieces add up to the doubled area of the parent with every inserted boundary vertex (tolerance 0).
- Against the original parent: the area changes only where a snapped vertex is inserted into the boundary. For an original edge P-Q that gets one snapped vertex, the doubled area changes by at most |PQ| × √2 / 2 mm² (exact check: 2 × delta² ≤ |PQ|²); with k vertices on one edge, by at most |PQ| × √2 + (k − 1) / 2. The total change is at most the sum over the edges.

### Divide by area (`divideTolerance`)

- Normative, for every implementation: the direction rule, the sweep side (the split-off piece or first part holds the lowest offset `dx * y - dy * x`), the piece count, every piece valid, area conservation, and each piece within `toleranceMm2` of its target.
- Reference output only: the exact cut lines, their endpoints and the exact pieces. Several cuts can meet the tolerance; in `split-off-2500-m2-rectangle` both x = 650058333 (piece 41,667 mm wide, parcel-geom's choice) and x = 650058334 (41,666 mm) do. A different cut that passes the normative checks is correct.

### Input shapes (`inputShape`)

Every argument that comes from outside is checked before it is read, and a malformed value gets a reason code, never an exception. A point is exactly two safe integers; anything else (null, undefined, NaN, strings, wrong arity, nested arrays) is `non-integer-coordinate`. A cut line is an array of points (else `non-integer-coordinate`) with 2 to 64 entries (else `cut-point-count`). In a split plan these come as `plan-line-invalid` with that `lineReason`. A divide target that is not `{ mode: 'split-off', targetMm2 }` or `{ mode: 'equal-parts', parts }` is `divide-invalid-target`; a set that is not an array of `{ id, polygon }` is `unknown-parcel`. Options that are not an object mean the defaults.

### Reason codes (`reasonCodes`, schema `$defs/reasonCode`)

Stable strings. When several checks fail, the first in `grid.json` `checkOrder` is reported:

- Cut: `non-integer-coordinate`, `cut-point-count`, `out-of-extent`, `cut-degenerate-line`, `cut-self-intersects`, `cut-endpoint-inside`, `cut-along-edge`, `cut-misses-parcel`, `cut-more-than-two-pieces`, `cut-reenters-parcel`, then `cut-snap-invalid`, then `piece-below-minimum-area`. In a set (`cutInSet`), `cut-snap-invalid` covers the pieces, the parent and every neighbour, and still comes before the minimum area (`neighbour-cut.json/snap-invalid-before-minimum-area`).
- Split plan: `plan-empty`, `plan-line-invalid` (each line as a cut of the target alone, minimum area included), `plan-duplicate-line`, `cut-snap-invalid` (all lines together, neighbours included), `piece-below-minimum-area`.
  `plan-line-invalid` runs the full single-cut check (snap validity and minimum area included) on each line alone before the plan is judged as a whole. A line that is invalid on its own is reported with its `lineIndex` and `lineReason` (`split-plan.json`: `sliver-line-refuses-plan`, `snap-collapsing-line-refuses-plan`).
- Set: `duplicate-parcel-id`, `unknown-parcel`, `set-overlap`, then the cut or split plan order.
- Divide: `divide-invalid-target`, then `divide-invalid-angle`, both before any cut. After that the reason is the first failure the search meets (`divide-angle-not-possible`, `cut-snap-invalid` or `divide-tolerance-not-met`), then the final cut or split plan (`cut-snap-invalid` before `piece-below-minimum-area`).

| Code                        | Used by                      | Meaning                                                                                                                                                                                                                            |
| --------------------------- | ---------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `non-integer-coordinate`    | validate, cut                | A coordinate is not a safe integer number of millimetres (or a point is not two numbers, or a cut line is not a list of points).                                                                                                   |
| `out-of-extent`             | validate, cut                | A point lies outside extentMm.                                                                                                                                                                                                     |
| `too-few-vertices`          | validate                     | Fewer than 3 distinct vertices.                                                                                                                                                                                                    |
| `duplicate-vertex`          | validate                     | A vertex is visited twice, not consecutively (the ring touches itself at a vertex).                                                                                                                                                |
| `zero-area`                 | validate                     | All vertices are collinear.                                                                                                                                                                                                        |
| `self-intersection`         | validate                     | Two non-adjacent edges cross or touch, or two adjacent edges fold back over each other (spike).                                                                                                                                    |
| `cut-point-count`           | cut                          | The cut line has fewer than 2 or more than 64 points (counted as given, before repeated points are dropped).                                                                                                                       |
| `cut-degenerate-line`       | cut                          | All points of the cut line are the same point.                                                                                                                                                                                     |
| `cut-self-intersects`       | cut                          | The cut line crosses or touches itself: two non-adjacent segments share a point, or two adjacent segments fold back over each other.                                                                                               |
| `cut-endpoint-inside`       | cut                          | The first or last point of the cut line lies strictly inside the parcel, so the line does not fully cross it; ends must be outside or on the boundary.                                                                             |
| `cut-along-edge`            | cut                          | A segment of the cut line overlaps a boundary edge over a positive length.                                                                                                                                                         |
| `cut-misses-parcel`         | cut                          | The cut line does not pass through the parcel interior.                                                                                                                                                                            |
| `cut-more-than-two-pieces`  | cut                          | One straight segment of the cut line passes through the interior more than once (it crosses the boundary too often), so it would make three or more pieces.                                                                        |
| `cut-reenters-parcel`       | cut                          | Each segment passes through the interior at most once, but the line is inside the parcel in more than one stretch: it leaves and comes back, or a bend point touches the boundary from inside. It would make three or more pieces. |
| `cut-snap-invalid`          | cut, split plan, set, divide | After snapping, a piece, the parent or a neighbour would be invalid, or two of them would overlap.                                                                                                                                 |
| `piece-below-minimum-area`  | cut, split plan, set, divide | A resulting piece is smaller than the minimum area.                                                                                                                                                                                |
| `plan-empty`                | split plan                   | The split plan has no lines.                                                                                                                                                                                                       |
| `plan-line-invalid`         | split plan                   | One line is not a valid two-piece cut of the original parcel; lineIndex and lineReason name it.                                                                                                                                    |
| `plan-duplicate-line`       | split plan                   | Two lines have the same part inside the parcel (the same chord, ignoring direction and straight-through bend points).                                                                                                              |
| `unknown-parcel`            | set                          | The target id is not in the set, or the set is not a list of { id, polygon } parcels.                                                                                                                                              |
| `duplicate-parcel-id`       | set                          | Two parcels in the set have the same id.                                                                                                                                                                                           |
| `set-overlap`               | set                          | The input set already contains two parcels whose interiors intersect.                                                                                                                                                              |
| `divide-invalid-target`     | divide                       | The target area is not between 0 and the parcel area, or parts is not an integer from 2 to 1000.                                                                                                                                   |
| `divide-invalid-angle`      | divide                       | The angle is not a finite number.                                                                                                                                                                                                  |
| `divide-angle-not-possible` | divide                       | A cut at this angle would cross the parcel more than once (concave parcel); choose another angle.                                                                                                                                  |
| `divide-tolerance-not-met`  | divide                       | No cut at this angle gets within the tolerance of the target.                                                                                                                                                                      |
| `geojson-invalid`           | parse                        | Not a GeoJSON Polygon (or a Feature holding one) with finite [lon, lat] positions and at least 4 positions.                                                                                                                        |
| `grid-json-invalid`         | parse                        | Not a grid-JSON object { crs: "EPSG:3812", unit: "mm", ring: [[x, y], ...] }.                                                                                                                                                      |
| `not-closed`                | parse                        | The first and last positions of a GeoJSON ring differ.                                                                                                                                                                             |
| `holes-not-supported`       | parse                        | The polygon has interior rings; parcels have no holes.                                                                                                                                                                             |

## Changes in 0.2.0

- Cut lines are polylines of 2 to 64 points (`grid.json` `cutLine`; schema `$defs/line` allows 2 or more points so that refused inputs fit). Two-point lines behave as before and every 0.1.2 case keeps its expected result. Input shapes change: a line of one point (before `non-integer-coordinate`) is now `cut-point-count`, and three or more points are no longer malformed.
- New reason codes: `cut-point-count` (fewer than 2 or more than 64 points), `cut-self-intersects` (the line crosses or touches itself) and `cut-reenters-parcel` (the line leaves the parcel and comes back, or a bend touches the boundary from inside). `checkOrder.cut` lists them in place.
- Changed meanings: `cut-degenerate-line` (all points equal), `cut-endpoint-inside` (first or last point), `cut-along-edge` (any segment), `cut-more-than-two-pieces` (one straight segment inside more than once), `plan-duplicate-line` (same inside part), `non-integer-coordinate` (a cut line is a list of points).
- `inserted` does not list bend points.
- New cases: cut.json `polyline-bent-cut-square`, `concave-field-bent-cut`, `bend-through-corner`, `ends-sticking-out-trimmed`, `repeated-point-dropped`, `sixty-four-points-allowed`, `sixty-five-points-refused`, `bend-touches-boundary-from-inside`, `leaves-and-comes-back`, `self-crossing-line`, `line-folds-back`, `closed-line-refused`, `polyline-end-inside`, `polyline-segment-crosses-concave-part`; split-plan.json `two-polylines-crossing-twice`, `polylines-sharing-a-stretch`, `plan-line-reenters`, `plan-duplicate-polyline`; neighbour-cut.json `bent-cut-next-to-neighbour`.

## Changes in 0.1.2

- Split plan: the rule that `plan-line-invalid` runs the full single-cut check on each line alone (snap validity and minimum area included) is now stated in one sentence in this README and in `grid.json` (`checkOrder.description`). The behaviour is unchanged.
- New cases `sliver-line-refuses-plan` (`lineReason` `piece-below-minimum-area`) and `snap-collapsing-line-refuses-plan` (`lineReason` `cut-snap-invalid`): a line that is invalid alone refuses the plan at that line.

## Changes in 0.1.1

- Shared-edge rule: a cut that ends at an existing target vertex lying strictly inside a neighbour's edge now inserts that vertex into the neighbour's edge (before, the neighbour was left unchanged). New cases `cut-through-target-vertex-inside-neighbour-edge` and `plan-through-target-vertex-inside-neighbour-edge`; `cut-through-vertex-on-neighbour-edge` now expects 5 vertices for b (area unchanged).
- WGS84: `proj4WithoutTypeCrs` for engines that reject `+type=crs`, and a cross-engine rule: degrees within 2e-9 of `expected.lonLat`, grid exact after projecting back. `roundtrip.json` `expected` stays parcel-geom's exact output.
- Divide by area: what is normative (direction, side, piece count, validity, conservation, tolerance) and what is reference output (exact lines and pieces, including `divide.json` `pieceAreas2Mm2`) is now stated.
- Check order: in a set, `cut-snap-invalid` (including neighbours) is reported before `piece-below-minimum-area`, as `checkOrder.cut` already said; parcel-geom 0.1.0 reported the minimum area first. New case `snap-invalid-before-minimum-area`. `checkOrder.divide` added: `divide-invalid-target` before `divide-invalid-angle` (parcel-geom 0.1.0 checked the angle first).
- Input shapes: malformed points, lines, plans, targets, options and sets get a reason code instead of an exception (`grid.json` `inputShape`); the meanings of `non-integer-coordinate` and `unknown-parcel` say so.
