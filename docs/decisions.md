# Decisions

The records below follow the evolution of the service. Earlier entries retain the tests, dependencies and API versions used at the time. For the current behaviour, start with the [split walkthrough](walkthrough.md) or the [release results](proof.md).

| Question | Decision |
| --- | --- |
| Why lock a whole dataset? | [ADR-005](#adr-005--no-overlap-enforcement-dataset-advisory-lock-deferred-trigger-as-backstop-2026-12-11) |
| What happens during a split? | [ADR-010](#adr-010--rest-api-on-contract-v030-2026-12-11) and [ADR-019](#adr-019--reads-and-splits-after-v010-2026-12-12) |
| Which geometry cases are shared with the editor? | [ADR-018](#adr-018--shared-fixtures-020-2026-12-11) |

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
- No authentication in v1. The service runs locally and in tests.

## ADR-002 · Foundation (2026-12-11)

- One entry point: mise pins Java (Temurin 25.0.5.1) and the tools (ast-grep, gitleaks, actionlint, zizmor, shellcheck, jq). Maven 3.9.16 comes from the wrapper (`./mvnw`, only-script, sha256-checked), not from mise. CI calls exactly `mise run verify` and `mise run proof smoke --seed 1`.
- Versions as planned and checked on Maven Central: Spring Boot 4.2.0, JSpecify 1.0.0, Error Prone 2.53.0, NullAway 0.14.4, ArchUnit 1.5.1. Added: shellcheck (proof and lint scripts are bash), Spotless 3.12.0 with google-java-format 2.0.0, Maven enforcer 3.7.0.
- Three Maven modules `core`, `adapters`, `app` (packages `be.kristofs.parcels.*`). `core` has no Spring on its classpath, so a framework import fails to compile; ArchUnit checks the same rule plus `adapters` never depends on `app`. A canary test runs the core rule against a known-bad test fixture. Until the layers have real classes, a marker class in each keeps the rules from passing on nothing.
- Error Prone runs on every compile; javac warnings and Error Prone warnings fail the build (`failOnWarning`). NullAway runs at error level in JSpecify mode for `be.kristofs.parcels`. The JDK compiler exports live in `.mvn/jvm.config`.
- The Maven enforcer bans `jts-io-common`, `json-simple` and jqwik. ast-grep rules ban Jackson 2 imports, jts-io-common readers and `ST_Overlaps` in Java strings; `lint/check.sh` applies the `ST_Overlaps` ban to `*.sql` by regex (no SQL grammar in ast-grep) with its own canary fixture. Every rule needs a test with at least one must-flag case.
- Proof runner is bash + jq (`proof/run.sh`). A scenario is `proof/scenarios/<name>.sh` defining `scenario`; each `check` is one assertion. A run with no assertion besides "ran to completion" fails. Started processes are killed by PID on exit. `summary.json` also records `dirty` (uncommitted changes at run time).
- Gate guard scope (needs the `gate-change` label): `.github/`, `lint/`, `proof/` (runner and scenarios), `mise.toml`, `sgconfig.yml`, the ArchUnit rules in `app/src/test/java/be/kristofs/parcels/architecture/`, and any file whose name contains `thresholds`. Renames count by old and new path. `pom.xml` is not gated (every dependency change would need the label); its compiler and enforcer settings rely on review. If the API lists fewer files than the PR reports, the guard fails closed.
- zizmor's `dangerous-triggers` finding on `gate-guard.yml` is suppressed inline: the workflow never checks out or runs PR code and has read-only permissions.
- Required checks on `main`: `verify`, `proof` and `gate-guard` (GitHub Actions), not strict (a PR need not be up to date with `main`).
- GitHub blocks `pull_request_target` on public repositories by default. A repository Actions policy allows that event for `.github/workflows/gate-guard.yml` only; without it the guard fails at startup and the required check never reports.

## ADR-003 · Spike 8 · PASS: spatial round trip (2026-12-11)

One EPSG:3812 polygon written through a JPA entity, read back through JPA and cross-checked with native SQL, against real PostGIS in Testcontainers. Passed on desk-1 and in CI.

Versions resolved (all Boot-managed except JTS and the image):

| Part | Version |
|---|---|
| Spring Boot | 4.2.0 |
| Hibernate ORM + Spatial | 7.4.15.Final (geolatte-geom 1.11) |
| JTS | 1.20.0, pinned in the root pom so core and Hibernate Spatial converge |
| Flyway | 12.11.0 (`spring-boot-starter-flyway` + `flyway-database-postgresql`) |
| PostgreSQL JDBC | 42.7.14 |
| Testcontainers | 2.0.5 (`testcontainers-postgresql`, `testcontainers-junit-jupiter`), `spring-boot-testcontainers` with `@ServiceConnection` |
| Image | `postgis/postgis:18-3.6` pinned as `postgis/postgis@sha256:4a43e3c3e5d55b9208240fc71db543b79c638766280c625a425bd0a2390989c4` = PostgreSQL 18.6 + PostGIS 3.6.4 |

Verified (`adapters/.../ParcelRoundTripIT`, every repository call commits on its own, so the read hits the database):

- JPA read-back: SRID 3812, `equalsExact` and identical coordinate arrays, every coordinate on the 1 mm grid, version 1, status `active`.
- Native SQL, not through Hibernate's type mapping: `ST_AsText` equals a hand-written WKT string, `ST_SRID` = 3812, `ST_Area` = hand-computed 878.6436255 m² (±1e-6), `GeometryType` = `POLYGON`, `ST_IsValid`.
- The database refuses a self-intersecting polygon (`parcel_geom_valid`) and a polygon with SRID 4326 (column typmod).
- `spring.jpa.hibernate.ddl-auto=validate` accepts the Flyway schema, including `geometry(Polygon,3812)`.
- The whole app starts against PostGIS with V1 applied (`app/.../ApplicationContextIT`); the smoke proof does the same with the built jar.
- Non-vacuity: changing one millimetre in the expected WKT and area makes both round-trip tests fail.

Decisions:

- Grid: coordinates stay in metres (so SRID 3812 and `ST_Area` keep their meaning), snapped with a JTS fixed `PrecisionModel(1000)` = integer millimetres. `core.geometry.CanonicalGrid` holds the factory. PostGIS stores IEEE doubles, so on-grid values come back bit-identical; the database never re-snaps.
- `core` may use JTS (`org.locationtech.jts`): a pure library, and validation and split are domain logic. The ArchUnit core rule already allowed it; no rule change.
- `parcel` schema per the plan, plus `version >= 1`, `declared_area_m2 > 0` (contract: exclusiveMinimum 0) and an index on `parent_id`. No overlap trigger or advisory lock yet.
- Versions start at 1 (contract): the entity presets `version = 1`, Hibernate keeps a preset version on insert. Ids are assigned by the application, so entities implement `Persistable` to tell Spring Data they are new.
- Docker-backed tests are `*IT` classes run by failsafe inside `./mvnw verify`, so `mise run verify` and the `verify` CI job run them; no new CI job. `./mvnw verify -DskipITs` skips them for a fast loop. The image digest lives once, in the root pom property `postgis.image`, passed to the ITs as a system property and read by the smoke proof.
- The smoke proof now starts PostGIS (`docker run --rm`, unique name, free port) because the app needs a database. `proof/run.sh` signals all tracked PIDs before waiting on any: PostgreSQL's smart shutdown waits for the app's pooled connections.

Gotchas:

- No `postgis/postgis` tag ships the planned 18.7 + 3.6.3; `18-3.6` (last rebuilt 2026-10-26) is 18.6 + 3.6.4. Same major lines; patch levels differ from the plan.
- Testcontainers `DockerImageName` cannot parse `name:tag@sha256:…`; use `name@sha256:…` with `asCompatibleSubstituteFor("postgres")`.
- Testcontainers 2 moved the class to `org.testcontainers.postgresql.PostgreSQLContainer` (not generic); the old `org.testcontainers.containers` class is still in the jar. Boot 4 serves it through the generic `JdbcContainerConnectionDetailsFactory` in `spring-boot-jdbc`.
- Boot 4 test slices moved: `org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest` (`spring-boot-starter-data-jpa-test`), `org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase`.
- Geometries read back by Hibernate have a floating `PrecisionModel` (SRID is kept). Coordinates are exact, but the domain must rebuild with `CanonicalGrid.FACTORY` before any overlay.
- The PostGIS image already creates the extension in the default database; Flyway logs a harmless "already exists" warning.
- PostgreSQL checks CHECK constraints in name order: a symmetric bowtie has zero area and fails `parcel_geom_has_area` before `parcel_geom_valid`.
- AssertJ `assertThat(geometry)` binds to the raw `Comparable` overload and fails `-Werror` with an unchecked warning; cast to `Object` or assert on parts.

## ADR-007 · API contract v0.2 (2026-12-11)

Changes after the step-0 review, released as `contract-v0.2.0`. Supersedes the matching points of ADR-001.

- Split: the shared-edge rule is part of the contract. Each cut/edge and cut/cut intersection is snapped to the 1 mm grid once and the same vertex goes into every affected ring (pieces and neighbours). The resulting active set is validated as a whole; piece areas sum exactly to the parent-with-inserted-vertices and stay within the shared fixtures' tolerance of the stored parent area; on any failure parent, pieces and neighbours roll back together. The retired parent's version is incremented.
- Overlap applies to active parcels only. A retired parent overlaps its pieces by design.
- WGS84 output must project and snap back to the same grid point, so a read-rename-save never moves a vertex. Decimals and tie rules come from parcel-editor's shared fixtures; until they are published the values in `core` are placeholders.
- `If-Match`: exactly one strong tag `"<n>"`. `*`, weak, lists and malformed values give 400; missing gives 428; mismatch gives 412. A split compares with the parent's version.
- Deleting a split piece or a retired parent is refused (409 `has-parent` / `has-children`). Chosen over keeping dangling ids in `childIds`: lineage never points at a missing parcel and the parent's version never changes on a child delete.
- 400 vs 422: the request schema checks JSON shape only. Every geometric rule, including ring size, closure and holes, is a 422 reason code, so the editor always gets a code.
- Overlap conflicts return only the polygonal part of the intersection, typed as Polygon or MultiPolygon.
- Browser access through CORS (configurable origins; preflight allows `If-Match`; `ETag`, `Location`, `Content-Crs` exposed), chosen over a dev proxy because it can be tested in this repo.

## ADR-008 · API contract v0.3: aligned with the shared fixtures 0.1.0 (2026-12-11)

parcel-editor published `parcel-fixtures` 0.1.0 and `results.json` (release v0.1.0, pinned by sha256). Released as `contract-v0.3.0`; a minor bump because reason codes change (no client used v0.2 yet).

- `grid.json` is the authority for geometry rules, reason codes, check order, canonical ring form, extent, cut-point snapping and area conservation. The contract points to it instead of restating values.
- Reason codes are the fixture codes; one reason is returned, the first in `checkOrder`. Server-only extras: `too-many-positions` and `below-minimum-area` (the fixtures' validate has no minimum-area check), checked after the fixture rules.
- Split reasons: `plan-empty`, `plan-line-invalid` with `lineIndex` and `lineReason` (single-cut code), `plan-duplicate-line`, `cut-snap-invalid`, `piece-below-minimum-area`. `pieceCount` dropped. An empty plan is now 422, not a schema 400.
- Cut lines are two-position LineStrings, as in the fixtures.
- EPSG:3812 input must be on the grid (≤ 3 decimals in metres); off-grid metres are refused with `non-integer-coordinate` instead of being snapped. WGS84 input is rounded to the grid by the fixtures' `toGrid` rule. Output WGS84 has 9 decimals, half up.
- Output rings use the fixtures' canonical form. `/rules` reports `fixturesVersion` and the extent.

## ADR-006 · Gate hardening (2026-12-11)

Closes the gate holes found by the step-0 review. Supersedes the gate-guard scope of ADR-002 and its `mise run proof smoke` CI call.

Gate guard:

- Gated paths (label `gate-change`): `.github/` (workflows and the guard logic in `.github/gate-guard/`), `lint/`, `proof/` (runner, helpers, self-test, scenarios), `build/` (gate parent and compiler canaries), `.mvn/`, `mvnw`, `mvnw.cmd`, `mise.toml`, `sgconfig.yml`, `core/pom.xml` (the core classpath is a gate), the ArchUnit rules folder, every `archfixture/` package, every `.*ignore` file, gitleaks config, every `*thresholds*` file. Both names of a rename count.
- Build config lives in `build/gates/pom.xml`, the parent of the root pom: the Spring Boot parent, Java release, JSpecify, compiler + Error Prone + NullAway, surefire, failsafe, enforcer and Spotless. Versions are literals, so a child property cannot override them. The root pom keeps the modules, app dependency versions and the PostGIS digest. A Spring Boot upgrade changes plugin versions and so needs the label.
- Every other `pom.xml` is checked from the patch in `pulls/{n}/files`: changed lines may only be dependency entries (`dependency`, `exclusion(s)`, `groupId`, `artifactId`, `version`, `scope`, `type`, `classifier`, `optional`), `*.version` / `*.image` properties (not `*-plugin.version`), blank lines and comments without markup. Anything else (`build`, `plugin`, `profiles`, `skip*` properties, a new `<dependencies>` section, an added, removed or renamed pom, a pom without a patch) needs the label; routine dependency bumps do not. A line check cannot see that a `groupId`/`artifactId` sits in `<parent>`, so `lint/check.sh` requires the root's parent to be the gates pom and every module's parent to be the root (canary `lint/fixtures/006-pom-parent.xml`).
- Rejected: gating whole poms (every bump would need the label); a verify-side pom check as the only layer (it runs PR code).
- The workflow sparse-checks-out `.github/gate-guard/` from the base branch (no credentials, never the PR head) and runs `check.sh`. `.github/gate-guard/test.sh` runs the same decision against sample responses in `cases.json` (renames both ways, dependency-only pom change, plugin config, skip property, missing patch, truncated list) in `verify`. Guard changes take effect after merge.

Lint:

- `004-core-allowlist`: `core/src/main/**/*.java` may only use `java.`, `org.locationtech.jts.`, `org.jspecify.` and `be.kristofs.parcels.core.`. Imports of all four forms and qualified names in type positions and annotations are matched structurally. Qualified names in expressions (static calls, static fields, method references) are matched by shape (lowercase segments, then a type name), because ast-grep cannot resolve names; a one-segment package root slips through. The enforcing layers for that form are the core classpath (JTS and JSpecify only, `core/pom.xml` gated) and ArchUnit `CORE_IS_PURE` on bytecode, where import and fully qualified name look the same (canary `CoreClassUsingSpringByName`).
- The 004 canaries run in a scratch copy of `sgconfig.yml` and the rules, with the fixtures under `core/src/main/java/` (must be flagged, except `Allowed.java`) and under `adapters/` and `core/src/test/` (must not be flagged), so the `files` glob is tested both ways.
- ast-grep's own walk skips files named in `.gitignore` or `.ignore`, so the Java and SQL checks pass `git ls-files` explicitly; the 004 canary tree has `*` in both ignore files. `ast-grep-ignore` comments in Java fail lint.
- 001 and 002 also match fully qualified names, with a canary per form. 002 now targets what jts-io-common 1.20.0 ships (`io.geojson`, `io.twkb`); `io.kml` and `io.gml2` are in jts-core and no longer flagged.
- Compiler canaries in `build/canaries/` inherit the gates pom and must each fail with their own id: `[DeadException]` (Error Prone), `[NullAway]`, and a raw type warning under `failOnWarning`. New ArchUnit canary: adapters must not depend on app.

Proof:

- `mise run proof` without a scenario runs the whole inventory; CI runs `mise run proof --seed 1` on PRs and on `main`. An empty inventory fails. Touched-only selection can come when the pack gets slow; it must then select both sides of a rename, handle deletions, and run everything when the runner, `proof/lib/` or the build changes.
- Each scenario runs in its own `bash -euo pipefail` process (`inherit_errexit`) that writes a completion marker only after `scenario` returns. All output for the sha and seed is deleted first, including scenarios since renamed or deleted. The runner writes `summary.json` last and judges it from disk: green only with this run's `runId`, timestamps after the run start, `completed`, at least one scenario assertion, every assertion passing, exit 0, the completion marker and a clean cleanup. Verdict: `proof/out/<sha>/run-<seed>.json`.
- Cleanup: `track_pid` processes get SIGTERM; one still alive after its grace period is killed and fails the run. `track_container` containers must be gone afterwards; a failing `docker rm` or `docker inspect` fails the run. Testcontainers cleans up on the Maven side.
- `proof/selftest/run.sh` (in `verify`) runs the real runner in a scratch repo against fake scenarios: early `exit 0`, crash at load, killed, no assertions, failing assertion, unchecked failing command, forged summary, stale summary, renamed and leftover scenarios, hung process, failing `docker rm` (stub), empty inventory are red; good scenarios and a removable container are green.
- smoke: the jar is deleted, rebuilt and must be newer than the scenario start; Flyway's V1 row is read from `flyway_schema_history` (`success = true`) with psql in the container; the pinned image is recorded in `imageDigests`.

Parked: `gitleaks git` skips merge-commit diffs. Accepted because `main` is squash-only with push protection.

## ADR-004 · Core geometry; Spike 9 · PASS: JTS side of the shared fixtures 0.1.1 (2026-12-11)

`core.geometry` implements parcel-editor's fixture rules (`fixtures/parcel-editor/v0.2.0/fixtures/grid.json` is the authority; first written against 0.1.1, then 0.1.2, ADR-018) on exact integer millimetres, with JTS for overlay and as an oracle.

Fixtures:

- The release is vendored under `fixtures/parcel-editor/v0.2.0/` (0.1.1, then 0.1.2 before; each bump replaces the folder) (tarball, `results.json`, `SHA256SUMS`, extracted `fixtures/`). `lint/fixtures-pin.sh` (run by `lint/check.sh`, so in `verify`, no network) checks the three files against `lint/fixtures-pin.sha256`, the release's own `SHA256SUMS`, and `diff -r` of the tarball against the committed tree. A new version is a new folder plus a pin change.
- `fixtures/extra/` holds parcel-service cases in the same format (extent corners, a sub-millimetre coordinate, endpoints on the boundary, a segment ending on a reflex vertex, two lines from one boundary point, collinear lines with different chords, explicit snapping).

Spike 9 (`FixtureCorpusTest`, every case through core; ok/reason, lineIndex/lineReason, piece count, sorted piece areas, parent area, inserted points, neighbours; for ok cases the piece, parent and neighbour rings must equal `results.json` vertex for vertex, and `jtsValid` must equal JTS `IsValidOp` on the millimetre ring):

| File | Passed | Skipped |
|---|---|---|
| validate.json | 31 / 31 | 0 |
| cut.json | 39 / 39 (0.2.0 adds 14 polyline cases) | 0 |
| split-plan.json | 20 / 20 (0.1.2 adds `sliver-line-refuses-plan`, `snap-collapsing-line-refuses-plan`; 0.2.0 adds 4 polyline cases) | 0 |
| neighbour-cut.json | 15 / 15 (0.2.0 adds `bent-cut-next-to-neighbour`) | 0 |
| divide.json | 0 | 10: divide-by-area not implemented (no API endpoint) |
| roundtrip.json | 0 | 9: WGS84 belongs to the API edge (proj4j) |

No case disagrees. Against 0.1.0, one case disagreed by design (`cut-through-vertex-on-neighbour-edge`); 0.1.1 fixed the fixture.

Decisions:

- Validation (`PolygonValidator.validateRing`) is exactly the fixtures' `validate`: one reason in `checkOrder`, open or closed input, consecutive repeats removed silently, canonical output (counter-clockwise, lexicographically smallest vertex first, collinear vertices kept). `validate(polygon, rules)` adds the server rules in this order: `holes-not-supported`, `too-many-positions` (checked before the quadratic checks), the fixture rules, `below-minimum-area`, then JTS validity on the metre doubles PostGIS stores (`self-intersection`). `validateInput` adds the parse codes `geojson-invalid`, `not-closed`, `holes-not-supported`. Off-grid EPSG:3812 input is refused, not snapped (ADR-008); `CanonicalGrid.snap` is the explicit `toGrid` rounding (`Math.round(m * 1000) / 1000`, half toward +infinity).
- `ValidPolygon` has one constructor, which needs a `PolygonValidator.Proof` that only the validator can create.
- Rules defaults: minimum area 1 m² (`minAreaMm2Default` 1,000,000 mm², inclusive), at most 1000 distinct positions. Extent per `extentMm`.
- Cut and plan (`SplitPlanner.cut`, `plan`, `split`, `splitInSet`): cut lines are 2-point segments; intersections are exact rationals (`BigInteger`), snapped once with floor(v + 1/2); points at existing vertices are used as is. A parent edge that gets a snapped vertex is first conformed with partly shared neighbour edges; neighbours get the vertex when the exact point is strictly inside one of their edges, also at an existing target vertex (0.1.1). Pieces are the faces of the parent ring plus the snapped cut paths; afterwards every ring must be valid (exactly and as metre doubles) and no two interiors may intersect (exact on millimetres), else `cut-snap-invalid`, which comes before `piece-below-minimum-area`. `splitInSet` uses cut codes for one line and plan codes otherwise; malformed input (a line that is not two points, a set member that is not a valid on-grid single ring) gets a reason code, never an exception.
- `plan-line-invalid`: each line is first checked as a full single cut of the target alone (no neighbours), snapping and minimum area included, so its `lineReason` can be `cut-snap-invalid` or `piece-below-minimum-area`. Only when every line passes are snapping (neighbours included) and minimum area judged on the whole arrangement. Aligned with parcel-geom and `grid.json` (README "Reason codes"); the first version checked lines only up to `cut-more-than-two-pieces`, which no 0.1.1 case exercised; fixtures 0.1.2 add two cases for it and both pass. Extra case `fixtures/extra/split-plan.json` `plan-line-alone-below-minimum-area`.
- Piece order: canonical rings compared vertex by vertex (x, then y), as `results.json`.
- Area: shoelace on integers, `twiceAreaMm2` exact (`long`, `BigInteger` fallback). Pieces sum exactly to the returned parent (with inserted vertices). Against the original parent the change is at most `|PQ| * sqrt(2) / 2` per edge with one snapped vertex (exact check `2 * delta^2 <= |PQ|^2`) and `|PQ| * sqrt(2) + (k - 1) / 2` with k vertices (`SplitPlanner.areaChangeBoundDoubledMm2`).
- Overlap: `Overlap.interiorsIntersect` = intersects and not touches, evaluated on integer millimetres for on-grid input. In metres a vertex exactly on a neighbour's edge (a T-junction) is usually a hair off it in IEEE doubles and can look like a sliver overlap. `overlapGeometry` is the polygonal part of an OverlayNG intersection on the 1 mm precision model. `ActiveSet.check` validates a final set (pieces, updated neighbours, others) as a whole.
- `Topology.insert` from the first plan is dropped: the shared-edge rule needs the exact point, so `splitInSet` updates the neighbours in the same computation. `EdgeInsertion` still records which original parent edge got which snapped point.
- Test dependency: `junit-jupiter` (Boot-managed) in core test scope; fixtures are read with a small JSON reader in test code.

Properties (own seeded generator; `@ParameterizedTest` over fixed seeds 1-4 plus one extra seed from `PROPERTY_SEED`, fixed when `CI` is set, else the clock, printed; every failure prints seed, case and WKT). 5,000 cases per seed, so 25,000 per property across five seeds in CI, all core tests take about 15 s:

- validator: agrees with JTS `IsValidOp` on millimetre rings (valid and broken ones); valid output canonical, valid in metres, exact area, idempotent; off-grid input refused; snapping idempotent and on the grid.
- single cut: two pieces, valid, interior-disjoint, covered by the parent, exact conservation, the area bound and its exact one-vertex form; the line classification agrees with a JTS oracle (polygonize the boundary noded with the unsnapped line: one face = misses, three or more = more than two pieces).
- split plan: same invariants; every line alone is a valid cut; `plan-line-invalid` names a line whose cut gives that code; `piece-below-minimum-area` only when the plan without a minimum has such a piece; with rectilinear parents and axis-parallel grid lines (nothing rounded) the plan equals cutting line by line. With slanted lines that is not guaranteed: a crossing snapped in the plan differs from where a later line meets an already snapped cut.
- neighbours: after `splitInSet` (neighbour from an earlier cut, or a T-junction on a convex parent's edge line) the active set has no problem and every piece edge with a snapped vertex that overlaps a neighbour edge is identical to it.
- overlap: symmetric, equals `relate(a, b, "T********")`, true for equality and containment, false for a shared edge or vertex only; overlap geometry polygonal, on the grid, no larger than either input up to the snap-rounding band (perimeter x 1 mm).
- Non-vacuity checked once: letting a line through the parcel three times count as one pass makes the single-cut property fail with seed and WKT.

At this stage the database could mistake a shared T-junction for an overlap. ADR-005 resolves this with an integer-millimetre column. Divide-by-area remains an editor operation.

## ADR-005 · No-overlap enforcement: dataset advisory lock, deferred trigger as backstop (2026-12-11)

Invariant: no two active parcels in a dataset share interior area (`ST_Intersects AND NOT ST_Touches`; containment and equality count, shared edges and corners do not; retired parcels are ignored).

- **The guard is the lock.** Every write runs in `DatasetTransactions.inDatasetLock`: a new READ COMMITTED transaction whose first statement is `pg_advisory_xact_lock(key)`, then the checks (existence, version, overlap query), then the writes. A second writer to the same dataset waits in the lock call until the first commits; its next statement takes a fresh snapshot that includes the first writer's rows. Under REPEATABLE READ the snapshot would date from the lock statement itself (before the wait), so the isolation level is part of the design. The wrapper refuses to join an outer transaction, so the lock is always the first statement. It takes a unit of work, so a split (retire parent, insert pieces, update neighbours) is one locked transaction that rolls back as a whole.
- **Key:** `msb XOR lsb` of the dataset UUID, computed in Java (`DatasetLock.keyOf`), not with PostgreSQL's internal `hashtextextended`. Two datasets sharing a key only serialize each other's writers.
- **Cannot be skipped:** `DatasetLock.lock` (propagation MANDATORY) returns a `LockedDataset` token bound to the transaction's JDBC connection holder; every `ParcelStore` write requires a token of the current transaction, and `ParcelRepository` and `ParcelEntity` are package-private (`ParcelWritesNeedTheLockTest`), so a JPA write path without the lock does not compile, and a token kept past its transaction is refused. The lock and JPA share the connection (`DatasetLockIT`, via `pg_backend_pid()`).
- **The trigger is a backstop** (V2, `CONSTRAINT TRIGGER ... DEFERRABLE INITIALLY DEFERRED`, raises 23P01 `exclusion_violation` naming both ids; it fires on insert and on updates of every column it reads: `id`, `geom`, `status`, `dataset_id`). It checks the final state at commit, so a split may insert pieces before retiring the parent. Under READ COMMITTED it cannot see another transaction's uncommitted rows, so on its own it does not stop two concurrent writers. The guarantee covers writes through the service; direct SQL writers are only covered by the backstop.
- **Exact predicates on integer millimetres.** Geometry is stored in metres, where most grid points are not exact doubles. Probe and test (`OverlapBackstopIT`): for the 999 integer-millimetre points inside the edge (0,0)–(3,7) (offset to 650000/670000), a vertex of one parcel on the other's edge (a legal T-junction) is reported as overlapping in **432 of 999** cases on metre doubles, **0 of 999** on an integer-mm copy. Fix: generated column `geom_mm = ST_SnapToGrid(ST_SetSRID(ST_Scale(geom, 1000, 1000), 0), 1)` with its own GiST index; the trigger and the overlap query evaluate predicates and the overlap on it (overlap scaled back to metres, area divided by 10⁶). Integers below 2⁵³ are exact doubles, so GEOS decides exactly, matching core's `Overlap.interiorsIntersect`. This closes the DB gap listed in ADR-004.
- **Trade-off:** one writer per dataset at a time. Writes are short (one lock, one indexed overlap query, a few rows) and a dataset is the unit of editing. Reads never take the lock.
- **Stale edits:** under the lock an explicit `version == expectedVersion` check returns `Stale(currentVersion)` before any other rule; `@Version` stays on the entity as a second line. Delete refuses split pieces (`HasParent`) and parents (`HasChildren`).
- **Race test** (`ParcelWriteRaceIT`, full Spring context, two threads, two pooled connections, real transactions). Pause points come from a test-only `BeanPostProcessor` that adds advice to the `DatasetLock` and `OverlapQuery` proxies; production code has no test hooks. Pairs: overlap, containment, equality, shared edge. Placement 1: a `CyclicBarrier` holds both writers inside their transactions right before the lock call and releases them together. Placement 2: the first writer pauses after its overlap query while holding the lock; the test sees the second writer waiting in `pg_locks` before releasing the first. **20 iterations per pair and placement, 160 races**: every time exactly one winner for the three conflicting pairs and both for the shared edge; the loser's conflict names the winner with the expected area; a native self-join on the persisted rows finds no overlapping active pair.
- **Non-vacuity:** with the lock statement replaced by a no-op, 7 of the 8 race cases fail: overlap and containment get two winners in the first iteration, equality is caught only by the trigger at commit (the request errors instead of returning a clean conflict), and all four placement-2 cases never see the second writer wait. Only shared edge with placement 1 passes, as it should.
- **Negative control** (`OverlapBackstopIT`, plain JDBC, no lock). Deterministic: each transaction runs its deferred check (`SET CONSTRAINTS ALL IMMEDIATE`) while the other's insert is uncommitted; both pass, both commit, one overlapping active pair remains. Racing commits after a barrier, 20 iterations: **both committed in 14, the trigger rejected one writer in 6** (local run; the ratio varies by run, the test asserts only one-or-two commits and prints the counts). The trigger does reject an overlap written in one transaction or against committed rows.

## ADR-009 · Proof runner: no wall-clock ordering in the verdict (2026-12-11)

A CI run of the runner self-test went red twice in one second with "summary timestamps are not from this run" on scenarios that were fresh. The verdict required `startedAt >= run start` and `finishedAt >= startedAt`, which assumes a monotonic wall clock; a CI VM clock can step backwards. Freshness is already proven by the unique run id in every summary and by deleting all output for the sha and seed before the run (ADR-006), so the ordering check is dropped. Summaries must still carry both timestamps.

## ADR-010 · REST API on contract v0.3.0 (2026-12-11)

Controllers in `app/.../api`, response DTOs as records in `api.dto`, a hand-written GeoJSON mapper (`GeoMapper`), Proj4J at the edge, the split as one locked unit of work (`ParcelSplitService`). JPA entities and JTS types stay out of the DTOs and controller signatures (ArchUnit `API_DTOS_ARE_PLAIN`, `CONTROLLER_SIGNATURES_ARE_PLAIN`, each with a canary fixture).

Dependencies (latest on Maven Central, checked 2026-12-11; `dependency:tree` shows no Jackson 2 artifact except `jackson-annotations`, which Jackson 3 itself uses):

| Artifact | Version | Scope | Why |
|---|---|---|---|
| `org.locationtech.proj4j:proj4j` + `proj4j-epsg` | 1.5.0 | runtime | WGS84 ↔ EPSG:3812 at the API edge (plan). `EPSG:4326` comes from proj4j-epsg. |
| `org.springdoc:springdoc-openapi-starter-webmvc-ui` | 3.2.1 | runtime | OpenAPI page (`/v3/api-docs`, `/swagger-ui/index.html`). Built against Boot 4.2.0; swagger-core 3.0.0 is on Jackson 3. |
| `com.networknt:json-schema-validator` | 3.0.9 | test | Contract test. JSON Schema 2020-12 with format assertions, on Jackson 3 (`tools.jackson`, `jackson-dataformat-yaml` 3); no exception to lint rule 001 needed. |

Requests:

- Bodies are read as a JSON tree (floats as `BigDecimal`, duplicate keys and trailing content refused) into request records (`RequestReader`). Only the JSON shape of the request schemas is checked there: 400 `bad-request`. Every geometric rule is a 422.
- Order per request: `crs` and `If-Match` (400, 428), path ids (a non-UUID id is 404: it names no resource, and GET operations declare no 400), the body (400), geometry (422), then the write under the lock (404, 409, 412, 422 `overlap`). The first implementation checked retirement before the version on split. ADR-019 records the change to check the version first on every update, split and delete. A delete never returns `retired`: a retired parent always has children, so it is `has-children`.
- `If-Match`: exactly one header line holding one strong tag `"<n>"` (`^"[1-9][0-9]*"$`, surrounding whitespace ignored). Missing: 428. `*`, `W/"n"`, lists, unquoted, `"0"`, leading zeros, a second header line: 400. A well-formed tag larger than a `long` matches no version: 412.
- Geometry: the fixtures' parse checks run on the positions as sent (`geojson-invalid`: no ring, fewer than 4 positions, non-finite such as `1e400`; `not-closed`; `holes-not-supported`), then `PolygonValidator.validateInput` on the grid. EPSG:3812 values are checked as decimals (more than 3 decimals is `non-integer-coordinate`); a value off the grid whose nearest double is a grid point (`650000.0000000000000001`) is passed on as the next double up, so core still reports it at its place in check order. WGS84 is projected and rounded (`toGrid`); a position Proj4J cannot project becomes (0, 0), which is `out-of-extent`. Cut-line coordinates off the grid become NaN, which core reports as `plan-line-invalid` / `non-integer-coordinate`. Reason positions and overlap geometry are returned in the request CRS.
- Output: EPSG:3812 with at most 3 decimals, WGS84 with 9 (`new BigDecimal(double).setScale(9, HALF_UP)`), both written without exponent; rings as stored (canonical). `areaM2` is exact: twice the area in mm² over 2,000,000. Lists and `childIds` are in PostgreSQL's uuid order (the text order), not Java's signed `UUID.compareTo`.

Error mapping (`type` = `urn:parcel-service:problem:<slug>`, body `application/problem+json`):

| Cause | Status | Slug | Extra |
|---|---|---|---|
| JSON shape, unknown `crs` or `status`, malformed `If-Match` | 400 | `bad-request` | |
| Dataset or parcel missing, id not a UUID | 404 | `not-found` | |
| Change of a retired parcel (replace, split) | 409 | `retired` | |
| Delete of a split parent / piece | 409 | `has-children` / `has-parent` | |
| `If-Match` not the current version | 412 | `stale` | `currentVersion` |
| `If-Match` missing | 428 | `precondition-required` | |
| Geometry rule | 422 | `invalid-geometry` | one `reasons` entry, fixture code |
| Overlap (create, replace, split's final check) | 422 | `overlap` | `conflicts` (polygonal part, request CRS) |
| Split refused | 422 | `invalid-split` | one `reasons` entry with `lineIndex`, `lineReason` |
| Framework errors (405, 415, unknown path) | as is | `bad-request` / `not-found` | |

Split (`POST .../split`), one `inDatasetLock` transaction:

1. Load the parent (404 if missing). On the current branch, compare its version with `If-Match` (412 if stale), then check for retirement (409).
2. Find active neighbours whose envelope meets the parent's envelope grown by 1 mm. ADR-019 describes how PostGIS narrows the search. Nothing outside can take part: a neighbour gets a vertex only where one of its edges contains a point of the parent's boundary, which lies inside the parent's envelope; every piece lies within one snap (0.5 mm per axis) of the parent, so a parcel whose interior meets a piece meets the grown envelope. The database check in step 5 covers every active parcel of the dataset regardless.
3. `SplitPlanner.planInSet` (added to core: `splitInSet` with plan rules also for one line, so a single bad line is `plan-line-invalid` with `lineIndex` 0 and its cut code as `lineReason`, never a bare cut code). Then the area against the stored parent must stay within `areaChangeBoundDoubledMm2` (else `cut-snap-invalid`).
4. Retire the parent (version + 1), insert the pieces (`parentId`, "<parent name> 1..n" in core's piece order, no description or declared area), update the changed neighbours (re-validated to canonical form, version + 1).
5. `OverlapQuery` for every piece and updated neighbour against all other active parcels, then `ActiveSet.check` on pieces and candidates. A failure throws inside the transaction, so parent, pieces and neighbours roll back together (tested by faking one database conflict: 422 `overlap`, parent still active at its version, neighbour unchanged). The deferred trigger checks the final state again at commit.

Response 201 `SplitResult`: retired parent with `childIds`, pieces, updated neighbours (by id).

Proj4J round trip (`GridProjectionTest`, first Proj4J run of the shared fixtures): `proj4WithoutTypeCrs` for the grid, `EPSG:4326` from proj4j-epsg. Proj4J treats WGS84 and GRS80 with zero `+towgs84` as the same datum, so no shift is applied (a GRS80 `+proj=longlat` gives identical results). All 9 `roundtrip.json` cases are exact: deviation 0 on both axes (well inside 2e-9), including `extent-min-corner`, where Proj4J agrees with proj4 (49.293475016) and not with PROJ; both its own value and `expected` project back to the grid point exactly. Seeded property: 4 seeds × 10,000 random grid points in the extent, toGrid(fromGrid(p)) == p for all 40,000 (about 0.4 s). Proj4J 1.5.0 still rejects `+type=crs` (`UnsupportedParameterException`). Non-vacuity: 8 decimals instead of 9 fails 12 of 15 tests (the property prints seed and point), `floor` instead of `Math.round` in `toGrid` fails 14 of 15.

Contract test (`ApiContractIT`, real HTTP, real PostGIS): every response is validated against `contracts/openapi.yaml` (declared status, declared media type, body schema, every declared header present and valid, no body where none is declared). It requires all 33 (operation, status) pairs the contract declares, both 422 types of create, replace and split, and the 409 types `retired`, `has-children`, `has-parent`. Also covered there: canonical rings, overlap, containment and equality refused, shared edge accepted, WGS84 read-rename-save leaves every vertex in place (shared split vertex included), CORS for two configured origins (preflight with `If-Match` and `Content-Type`, exposed `ETag`, `Location`, `Content-Crs`, other origins and headers refused), the OpenAPI page. `ContractValidatorTest` shows the checker reports a missing field, a bad enum, a bad uuid format, a wrong media type, a missing header, an undeclared status and a body on 204. Non-vacuity on the real app: renaming `areaM2` in the DTO fails the test with "required property 'areaM2' not found" on create and replace.

Contract issues found (contract unchanged, reported):

- `OverlapGeometry` has a `discriminator` on `type` without `mapping`. The implicit mapping takes the value as a schema name, so `"Polygon"` points at `#/components/schemas/Polygon`, which is not in the `oneOf`; a discriminator-aware validator (networknt with the OpenAPI 3.1 dialect) rejects every valid overlap response. Fix for the next contract version: `mapping: {Polygon: OverlapPolygon, MultiPolygon: OverlapMultiPolygon}`. Until then the contract test uses the plain 2020-12 dialect, where `discriminator` is an annotation and `oneOf` decides (OpenAPI 3.1.1: a discriminator must not change the validation outcome).
- `listParcels` and `getParcel` declare no 400, but the description makes an unknown `crs` a 400 (and the server refuses an unknown `status` the same way). The server returns 400 `bad-request`; the contract test checks it outside the validator.

Also in this change: `DatasetLock.lock` reads `current_setting('transaction_isolation')` in the lock statement itself and refuses (throws, the transaction rolls back) unless it is `read committed` (`DatasetLockIT`: REPEATABLE READ and SERIALIZABLE refused). CORS origins come from `parcel-service.cors.allowed-origins` (default `http://localhost:5173`).

Review fixes (`ApiAdversarialIT`, each test failed before its fix):

- A replace with identical content returned 200 but kept the version (Hibernate skips the update of an unchanged entity), so a second client holding the old ETag could still write. `ParcelStore.update` now always marks the row changed: every replace gets a new version, as the contract says.
- A name or description with U+0000 was a 500 (PostgreSQL text cannot hold it); an unpaired surrogate was stored as `?`. Both are now 400 `bad-request`. A `declaredAreaM2` beyond PostgreSQL `numeric` (more than 131072 integer digits or 16383 decimals) was a 500 and is now 400.
- Overlap rings came back clockwise, as GEOS returns them. They now follow the contract's output form: shell counter-clockwise, holes clockwise, each ring starting at its smallest vertex.
- With contract v0.3.1 the contract test uses networknt's OpenAPI 3.1 dialect, so discriminator mappings are enforced (`ContractValidatorTest`: with the v0.3.0 `OverlapGeometry` a valid overlap is rejected), and the unknown-`crs` 400 of `getParcel` and `listParcels` is validated like any other response. Every problem body is checked for a contract type, `status` equal to the HTTP status and no stack trace or SQL in `detail`.

## ADR-011 · API contract v0.3.1 (2026-12-11)

Two contract bugs found by the contract test in the API PR, fixed as a patch (no behaviour change):

- `OverlapGeometry`'s discriminator had no `mapping`, so a validator that enforces discriminators resolved `"Polygon"` to the parcel `Polygon` schema and rejected valid overlap responses. Mapping added: `Polygon` → `OverlapPolygon`, `MultiPolygon` → `OverlapMultiPolygon`.
- `listParcels` and `getParcel` now declare 400: an unknown `crs` was already a 400 per the description.

## ADR-012 · Differential test: parcel-geom vs core vs PostGIS (2026-12-11)

Compare parcel-geom’s published `results.json`, the Java geometry module and PostGIS on the shared validation, area and split cases. The [results](proof.md#shared-geometry-cases) explain the sole documented discrepancy on metre coordinates. `DifferentialIT` in `app/src/test/java/be/kristofs/parcels/app/differential/` (Testcontainers, the pinned PostGIS digest, Flyway schema, plain JDBC; no Spring context, no Node). It lives in app because it needs core, the adapters' migrations and a JSON reader: Jackson 3 is already on the app test classpath, while core's `MiniJson` is package-private test code that another module could only share through a test-jar (a gated `core/pom.xml` change). No new dependency.

Pin integrity (`Corpus`, proved by `CorpusPinTest` on a temporary copy): `results.json` and the release tarball must match `lint/fixtures-pin.sha256`; `results.json` `fixturesVersion` must equal the tarball's `VERSION` (0.2.0) and `fixturesSha256` must name exactly the tarball's case files with their sha256; the committed `fixtures/` tree must equal the tarball. The case files are read out of the tarball itself, `results.json` only from its pinned path.

PostGIS side: every polygon is inserted as EPSG:3812 metre WKT (exact decimal text, as the API stores it) into a temporary table whose `geom_mm` column uses the generation expression of the production `parcel.geom_mm` column, read from the migrated schema (ADR-005). Exact predicates run on `geom_mm`.

Compared per case (`target/differential/differential.json`: file, id, and for validity, area and split the results.json / core / PostGIS values, the verdict and every problem; `differential.md` next to it):

- Validity, `validate.json`: results.json `ok`/`reason` vs core `PolygonValidator.validateRing` (and the canonical ring) vs PostGIS. PostGIS must say: `ST_IsValid(geom_mm)` and `ST_IsValid(geom)` each equal to the fixture's `jtsValid`; a "parcel by PostGIS" verdict (constructible, non-empty, valid on both copies, `geom_mm` covered by the extent, every scaled coordinate within 0.001 mm of an integer) equal to `ok`; and the refusal visible in PostGIS:

  | Fixture reason | PostGIS | Cases |
  |---|---|---|
  | `self-intersection` | `ST_IsValidReason(geom_mm)` "Self-intersection" or "Ring Self-intersection" | 8 |
  | `duplicate-vertex` | "Ring Self-intersection" | 1 |
  | `zero-area` | "Self-intersection" (GEOS reports the collinear fold, no area check) | 1 |
  | `too-few-vertices` | not constructible ("geometry requires more points"), "Too few points", or empty | 3 |
  | `out-of-extent` (parcel rule, `jtsValid` true) | `NOT ST_CoveredBy(geom_mm, extent)` | 1 |
  | `non-integer-coordinate` (parcel rule, `jtsValid` true) | scaled coordinate off the integer by 0.5 mm | 1 |

  `empty-ring` is the third parcel-only case: `jtsValid` true, PostGIS `POLYGON EMPTY` valid, refused as empty. `too-few-after-repeats` is valid in no copy: its millimetre copy collapses to `POLYGON EMPTY` (ST_SnapToGrid drops the 3-point ring), which counts as invalid for a non-empty input; in production the column check on `geom` refuses the row first.
- Validity, cut / split-plan / neighbour-cut: results.json vs core on `ok`, `reason`, `lineIndex`, `lineReason`; every input parcel is a PostGIS parcel; a refusal must be visible in PostGIS where it is geometric, on the millimetre copies: `cut-endpoint-inside` `ST_Contains(target, endpoint)`, `cut-misses-parcel` `NOT ST_Relate(line, target, 'T********')`, `cut-along-edge` `ST_Relate(line, ST_Boundary(target), '1********')`, `cut-degenerate-line` zero length (all points equal), `cut-more-than-two-pieces` `ST_Split` gives more than 2, `out-of-extent` line not covered by the extent, `plan-line-invalid` the named line's `lineReason`, `plan-duplicate-line` the clipped chords are `ST_Equals` (same chord; a shared stretch is not a duplicate, ADR-018), `set-overlap` two inputs' interiors intersect. Parcel rules without a PostGIS counterpart (snapping: `cut-snap-invalid`, also as `lineReason`; `piece-below-minimum-area`; `plan-empty`; `unknown-parcel`) are listed as such: 16 refusals shown by PostGIS, 7 parcel-only.
- Area (every ok ring, piece, parent with inserted vertices and neighbour; 147 values): results.json `area2Mm2` = core `twiceAreaMm2` = PostGIS shoelace in `numeric` over the stored `geom_mm` vertices, all exact. `ST_Area(geom_mm) * 2` must also be exact when PostGIS's double shoelace (`sum (x_i - x_0)(y_(i-1) - y_(i+1))`) keeps every partial sum below 2^53 (145 values); otherwise within `2 n ulp(S)`. `ST_Area(geom) * 2e6` on metre doubles within `4 eps (n W + 2 P) + 4 n u S` (eps one ulp of a coordinate below 2^20 m, in mm; u = 2^-53; W width, P perimeter in mm); observed at most 6.6 doubled mm², 0.02 of the bound.
- Split (32 ok cases): pieces, parent and neighbours equal results.json vertex for vertex (in order; neighbours canonical, plus the `changed` flag). PostGIS on parcel-geom's rings: every piece, parent and neighbour a PostGIS parcel; no two pieces and no piece and neighbour (and no two neighbours) with intersecting interiors (`ST_Relate(a, b, 'T********')` on `geom_mm`, 134 pairs); `ST_Union(pieces)` `ST_Equals` the parent with inserted vertices and their symmetric difference has area 0; the exact piece areas sum to the exact parent area. `ST_Split(target_mm, lines)` (unsnapped) gives the same piece count, and its sorted doubled areas differ from core's by at most `k sqrt(2)/2 (P + 2k)/2` plus the metre bound per piece (k inserted points; moving one vertex by d changes the doubled area by at most `|d| P/2`); observed at most 99,900 doubled mm² (`snap-near-tie-rounds-down`), 0.47 of the bound.

Results for fixtures 0.2.0 (PostGIS 3.6.4, GEOS 3.14.1, recorded in the table; the counts in the bullets above are from 0.1.2, ADR-018 has the 0.2.0 totals):

| File | Cases | Compared | Validity | Area (n/a) | Split (n/a) | Skipped |
|---|---|---|---|---|---|---|
| validate.json | 31 | 31 | 30 agree, 1 allowlisted | 16 (15) | n/a | 0 |
| cut.json | 39 | 39 | 39 | 20 (19) | 20 (19) | 0 |
| split-plan.json | 20 | 20 | 20 | 10 (10) | 10 (10) | 0 |
| neighbour-cut.json | 15 | 15 | 15 | 11 (4) | 11 (4) | 0 |
| divide.json | 10 | 0 | | | | 10: divide-by-area not in core (ADR-004) |
| roundtrip.json | 9 | 0 | | | | 9: projection, not validity/area/split; `GridProjectionTest` (ADR-010) |

One disagreement, allowlisted (the allowlist excuses only the named problem; any other problem in the same aspect still fails, and an entry that matches nothing fails too):

- `validate.json/exact-long-edge-touch`: the ring touches itself exactly at (655000029, 625000023) on a 290 km edge. On `geom_mm` PostGIS says Ring Self-intersection, as core and parcel-geom; on metre doubles the vertex is a hair off the edge and `ST_IsValid(geom)` says valid. The service refuses the ring in core before any write, but the column check `parcel_geom_valid` runs on `geom` and would accept it from a direct SQL writer. Follow-up: also check `ST_IsValid(geom_mm)` in the table (a migration, not part of this change).

Other findings: `ST_Area(geom_mm)` is not exact beyond 2^53: `exact-nearly-collinear-triangle` has doubled area 1 mm², PostGIS says 0 (bound 64); `exact-long-edge-near-miss` is 7 off (bound 192). No pair of pieces or neighbours overlaps on metre doubles only (the fixtures' T-junctions are exact as doubles here; ADR-005's 432 of 999 are a different edge).

Non-vacuity: `aCorruptedResultsEntryIsReported` corrupts an in-memory copy (one area, a parcel-rule reason, a cut reason, a piece vertex, a neighbour's `changed` flag) and asserts that exactly those cases are reported, with readable messages. Shrinking the ST_Split bound to 0.1 fails 6 cases, the metre area bound to 0.01 fails 20 area values. A changed `results.json` fails the pin before anything is compared.

## ADR-013 · Mutation testing: PIT on core geometry, named critical mutants (2026-12-11)

PIT 1.30.2 with pitest-junit5-plugin 1.2.3 (latest release on Maven Central), as the Maven profile `mutation` in `build/gates/pom.xml`. `mise run mutation` runs `./mvnw -pl core -P mutation verify` (unit and property tests first, then PIT) and then `build/mutation/check.sh`; it exits non-zero when the gate fails, so it can gate a release. It runs per release in `release.yml` and via `workflow_dispatch` there, not nightly and not on PRs (no scheduled workflows). Report at a stable path (`timestampedReports` off): `core/target/pit-reports/` (`index.html` and per-package HTML, `mutations.xml`).

- Scope: core only, `be.kristofs.parcels.core.geometry` classes `PolygonValidator`, `SplitPlanner`, `Cutter`, `Exact`, `Overlap`, `CanonicalGrid`, and the helpers holding the rounding and exact arithmetic: `GridPoint`, `Rational`, `RationalPoint`, `ActiveSet` (nested classes included). Not mutated: `Faces`, `Area`, `ValidPolygon`, the records. Tests: every core test (unit, fixture corpus, property tests at full size, 20,000 cases per property).
- Mutators: `STRONGER` (in 1.30 that is the defaults with the remove-conditional mutators instead of negate-conditionals). 4 threads. Property tests get `PROPERTY_SEED=20261211` so the extra seed is fixed and a run is reproducible.
- Gate: `build/mutation/mutation-thresholds.json` (gated). 19 named critical mutants that must be generated and `KILLED`; a critical mutant that survives, has no coverage, times out, or is not generated at all (a refactor dropped or moved it) fails. Each entry names class, method, mutator and an anchor: text on exactly one line of the class's source, so the line follows the code and reformatting elsewhere does not break the entry; an anchor that is gone or ambiguous fails. Plus a kill-ratio floor in whole percent (detected / generated), set to the measured ratio rounded down. The floor is raised by hand; there is no automatic ratchet.
- `build/mutation/test.sh` (in `mise run verify`) runs the checker on fixture reports: one passes; a surviving critical mutant, a missing one, a moved anchor, a ratio under the floor and a missing report each fail with their own message.

Critical mutants (all 19 killed):

| Rule | Where | Mutators |
|---|---|---|
| Snap to the 1 mm grid | `GridPoint.snap` (x 1000, round); `Exact.roundHalfUp` (floor(v + 1/2) for computed points: the tie, and floor below zero) | Math; ConditionalsBoundary, RemoveConditional_ORDER_ELSE |
| Two pieces per cut | `Cutter.check` `inside > 1` (cut-more-than-two-pieces); `SplitPlanner.run` exactly two pieces after snapping (cut-snap-invalid) | ConditionalsBoundary, RemoveConditional_ORDER_ELSE; RemoveConditional_EQUAL_ELSE |
| Self-intersection | `Exact.firstSelfIntersection` non-adjacent edges meet; `Exact.segmentsIntersect` proper crossing; `PolygonValidator.validateGrid` reports it | RemoveConditional_EQUAL_ELSE / ORDER_ELSE |
| Overlap = intersects AND NOT touches | `Cutter.interiorsIntersect` (millimetres), `Overlap.interiorsIntersect` (off the grid, metres) | RemoveConditional_EQUAL_IF and _ELSE |
| Minimum area | `PolygonValidator.validate` (below-minimum-area), `SplitPlanner.run` (piece-below-minimum-area) | ConditionalsBoundary, RemoveConditional_ORDER_ELSE |
| Plan line is a full single cut | `SplitPlanner.run` (plan-line-invalid) | RemoveConditional_EQUAL_IF and _ELSE |

Six of them survived the first run; `CriticalRulesPropertyTest` (seeded generator, `@ParameterizedTest` over the property seeds, failures print seed and WKT) kills them: rounding below zero and at ties against `Math.floorDiv`; a parcel and two cut pieces of exactly the minimum area (and 1 mm² less); a line a*x + b*y = 1 just past a corner, whose entry and exit both snap onto the corner (one piece after snapping, cut-snap-invalid); one polygon on the grid and one off it overlapping by 0.4 mm (overlap in metres, only touching on the grid), sharing an edge, or 0.4 mm apart. Before the new test no test reached `Overlap.interiorsIntersect` off the grid.

Result: 880 mutants, 657 detected (74.66 %), 194 survived, 29 without coverage; floor 74 %. Runtime 17 min for PIT (20 min for the task, with compile and the plain test run) on a 12-core desktop with 4 threads.

Non-vacuity, locally: with the "area == minimum is valid" check removed from `CriticalRulesPropertyTest` (and PIT narrowed to `PolygonValidator` to save time), `mise run mutation` fails with `critical min-area-parcel: ... PolygonValidator.validate line 136 SURVIVED: changed conditional boundary`, lists the 17 critical mutants outside the narrowed scope as not generated, and reports the ratio (70 %) under the floor. Restored afterwards.

Notable survivors (not on the list):

- `Exact.firstSelfIntersection` fold-back check (`dot > 0`): removing it changes only the reported position; the non-adjacent edge check still finds every fold-back of a ring with 4 or more vertices, and 3 collinear vertices are zero-area first. The boundary `> 0` to `>= 0` is equivalent (collinear with dot 0 means a repeated vertex).
- `Exact.segmentsIntersect`: boundary mutants on the proper-crossing test are equivalent once the collinear cases are handled above; some collinear-touch branches survive.
- `Exact.twiceSignedArea` BigInteger fallback: no coverage; the extent keeps every sum inside `long`.
- `GridPoint.inExtent` (no coverage in core) and the boundaries of `CanonicalGrid.inExtent`: positions exactly on the extent edge are not generated.
- `Cutter.build` (30) and `Cutter.check` (16): defensive snap checks and stop bookkeeping that the generated cuts do not reach separately.
- `SplitPlanner.areaChangeBoundDoubledMm2` (7): the bound is only checked as an upper bound; `PolygonValidator.distinctConsecutive` (8): the too-many-positions count off by one is not pinned.

## ADR-014 · Validity also checked on the millimetre copy (2026-12-11)

The differential test (ADR-012) found `validate.json/exact-long-edge-touch`: a ring that touches itself exactly at one grid point on a 290 km edge. GEOS calls it valid in metres (the point is not an exact double there) and invalid on the integer-millimetre copy, as core and parcel-geom do. Core refuses it before any write, but `parcel_geom_valid` alone would let a direct SQL insert store it. V3 adds `parcel_geom_valid_on_grid CHECK (ST_IsValid(geom_mm))`, named to sort after `parcel_geom_valid` so ordinary invalid rings keep reporting the original constraint (PostgreSQL checks CHECK constraints in name order). Test: `ParcelRoundTripIT.databaseRejectsRingThatTouchesItselfExactlyInMillimetres`. The differential allowlist entry stays: it records the metre-vs-millimetre disagreement in PostGIS itself.

## ADR-015 · Proof scenarios: api-flow, race, differential (2026-12-11)

Three scenarios join `smoke` in `proof/scenarios/`; CI runs all four with `mise run proof --seed 1` and uploads `proof/out` (unchanged job, 30 min timeout; the four take 96 s on desk-1 with a warm Maven cache). Assertions with seed 1: api-flow 30, differential 19, race 14, smoke 6. Shared steps (jar build, PostGIS container, app start, psql, failsafe run and report parsing) moved to `proof/lib/service.sh`, which the scenarios source; `smoke` uses it unchanged in behaviour.

- **api-flow** drives the built jar over HTTP only (curl + jq, `?crs=EPSG:3812`). The layout comes from the seed through an own LCG (not bash's `RANDOM`), in integer millimetres, and is written to `layout.json`: rectangle A, B overlapping A's north-east quarter, C sharing A's east edge, a vertical cut through A and a horizontal cut ending on the shared edge. API checks: B is 422 `overlap` with one conflict naming A and the exact overlap area; C is 201; two reads give the same ETag, the first PUT with it is 200 (version 2), the second 412 `stale` (`currentVersion` 2); no `If-Match` is 428; the split is 201 with 4 pieces whose `parentId` is A and C in `updatedNeighbours` at version 2 with the cut vertex. Oracle: psql in the database container, not the API: no two active parcels of the dataset with `ST_Relate(geom_mm, geom_mm, 'T********')`; 6 rows (B never stored); A retired at version 3; 4 active pieces; A's doubled area `2 w h` mm²; the pieces' doubled areas sum to exactly A's (every cut point is an axis-aligned grid point on A's edge, so A with the inserted vertices encloses the same region as A); `ST_Union(pieces)` `ST_Equals` A with symmetric difference area 0; C at version 2 holds the vertex and kept its area. Each request and response is saved as `NN-<step>.http.txt`. Non-vacuity: expecting 5 pieces turns the scenario red ("got 6, expected 7" rows).
- **race** and **differential** run one integration test class each through failsafe after `mvnw clean verify -pl app -am` (`-Dit.test=<Class>`, unit tests filtered out), because `target/` can hold classes of deleted tests. The failsafe XML must be newer than the scenario start, have tests > 0, failures = errors = skipped = 0 and one `<testcase>` per counted test; each test case is its own assertion; the XML and the Maven log are copied. race: `ParcelWriteRaceIT` (ADR-005, 8 cases). differential: `DifferentialIT` (ADR-012); `differential.json` and `.md` are copied; no aspect is `disagree`, the `allowlisted` aspects are exactly the allowlist keys, and per file the case count equals `.cases | length` of the pinned fixture file itself (compared + skipped).
- Seeds: only api-flow uses the seed (its layout); race and differential are deterministic or seeded inside their tests. CI uses seed 1; any seed must pass.

## ADR-016 · Release pipeline and proof pack (2026-12-11)

`.github/workflows/release.yml` runs on a pushed `v*` tag and on `workflow_dispatch`. A dispatch is a dry run: the same jobs, the pack is uploaded as a workflow artifact (`proof-pack`) and nothing is published. No scheduled workflow: this is a demo repository, so the heavy checks (mutation testing, long property runs) run once per release, where a failure blocks something, and not nightly. They do not run on PRs either.

- **Jobs:** `verify` (`mise run verify`), `proof` (`mise run proof --seed 1`), `long property run` (`mise run property:long`) and `mutation` (`mise run mutation`, fails on a critical mutant that survived or was not generated, or a kill ratio under the floor; ADR-013) run in parallel. `proof pack` needs all four, downloads their outputs (upload/download-artifact) into the paths the tasks write locally and runs `mise run proof:pack <tag>`. `publish` (tag push only) downloads the zip and creates the release, or uploads to an existing one with `--clobber`. Separate jobs rather than one: the wall time is the longest job, not the sum; each job starts from a clean tree, which matters because the race and differential scenarios run `mvnw clean` and `property:long` replaces `core/target/surefire-reports`; and only `publish` has `contents: write`, in a job that checks out no code and runs only `gh` with `GITHUB_TOKEN`. Everything else has `contents: read`. Actions are SHA-pinned as in `ci.yml`, checkout without persisted credentials.
- **No caches in `release.yml`** (no `actions/cache`, `mise-action` with `cache: false`; zizmor `cache-poisoning`): a release is built from fresh downloads, so nothing another workflow run wrote to a cache can end up in it. Cost: Maven and the JDK download in each job (a minute or two); the resolver retries below cover Maven Central rate limits.
- **Pack** (`proof/pack.sh`, `mise run proof:pack [tag] [--allow-missing]`): `proof/out/pack/proof-pack-<tag>.zip` and a `.sha256`, tag default `dev-<short sha>`. Contents: `proof/out/<sha>/` (run verdicts, per scenario and seed `summary.json`, assertion and Maven logs, `*.http.txt`, `layout.json`, failsafe XML, `differential.json` and `.md`), Surefire XML of core and app, Failsafe XML of adapters and app, the long property reports, `core/target/pit-reports/` (HTML and `mutations.xml`), the thresholds file and the output of `build/mutation/check.sh`, which the pack runs again. `index.md` lists the verdict per scenario and seed with assertion counts, test counts per module, the effective property case count, the PIT summary line, commit, Java, Maven, PIT and the PostGIS image (pinned digest in `pom.xml`, and the one each scenario recorded; they must match). The pack fails and writes no zip (and removes an older one of the same name) when an input is missing or red: no proof run for the commit, a run or summary that is red, of another commit or missing, a scenario of the inventory without a green summary, missing or failing JUnit reports, no stated case count, no PIT report, a failing mutation gate. `--allow-missing` is for local dry runs: it packs what is there, lists the gaps at the top of `index.md` and names the zip `-incomplete`. `proof/selftest/pack-test.sh` (in verify) runs the real script and the real mutation gate on fake inputs in a scratch repository: one complete pack (contents, checksum, index), 13 ways to fail, the dry-run flag, tag validation and the default tag.
- **Long property run:** `PROPERTY_CASES_PER_SEED` raises `PropertySupport.CASES_PER_SEED`; it is refused below the default 5,000 (the knob only makes runs longer), and the effective count is printed (`property tests: cases per seed = N (source), 5 seeds`; the pack reads it from the Surefire XML). `mise run property:long` runs the core `*PropertyTest` classes with 100,000 per seed: 400,000 cases per property on the fixed seeds plus 100,000 on the extra seed (fixed in CI). Measured on desk-1 (12 cores) for the property classes alone: 21 s Maven total at 5,000 (16 s in the tests) and 4 min 16 s at 100,000 (one thread, so about 8 min expected on a 4-vCPU `ubuntu-latest` runner, still shorter than the mutation job it runs beside). `CriticalRulesPropertyTest` has its own fixed counts and `GridProjectionTest` (app, 4 x 10,000 points) its own constant in another module; neither is scaled.
- **Maven Central retries** (`.mvn/maven.config`): CI failed twice on a 429 from Maven Central. The wrapper pins Maven 3.9.16 with resolver 1.9.27, whose default transport is the native HTTP one. Its retry handler (`aether.connector.http.retryHandler.*`, names checked in `maven-resolver-transport-http-1.9.27.jar`) defaults to 3 retries, 5 s interval, on 429 and 503. Now 6 retries, 10 s interval, 429 and 503 stated explicitly. A bad value for `serviceUnavailable` stops Maven with "Illegal HTTP codes", so the setting is read; Maven starts and resolves normally with the new values.
- **Mutation job timeout:** 120 min. The first `workflow_dispatch` dry run on `ubuntu-latest` (0543c4c, 880 mutants) took 44 min for `mutation`, near the earlier 60 min limit; ADR-018 raised the count to 1013.
- **First dry run:** `long property run` failed at 100,000 cases per seed in `PolylinePropertyTest`; four cases were oracle gaps fixed in ADR-018, the fifth a JTS double oracle dropping a sub-micrometre inside part (core correct, oracle made exact, #27).

## ADR-017 · API contract v0.4.0: polyline cut lines (2026-12-11)

Scope change from the project owner: a cut is a polyline, not only a straight two-point line. Released as `contract-v0.4.0`; a minor bump because a request shape and a reason code change.

- `CutLine` is a LineString with 2 to 64 positions (was exactly 2). Bend points may lie inside the parcel; both ends lie outside or on the boundary (`cut-endpoint-inside` otherwise).
- The line must be simple: no self-intersection, no self-touch, ends do not meet. New `lineReason` `cut-self-intersects`, checked after `cut-degenerate-line`.
- The line meets the parcel boundary exactly twice (entry and exit) with the part between them inside the parcel. Ends that stick out are trimmed to the boundary. Leaving and re-entering, touching the boundary between entry and exit, or any other cut into more than two pieces reuses `cut-more-than-two-pieces`. Not fully crossing reuses `cut-endpoint-inside`.
- Split plans keep several lines (at most 32); lines may cross each other, also more than once. Divide by area is unchanged.
- Check order and codes still follow the shared fixtures' `grid.json`; if parcel-editor's next fixtures order `cut-self-intersects` differently, `grid.json` wins and the contract follows.
- v0.4.1 (patch, aligned with parcel-fixtures 0.2.0 `grid.json`): new `lineReason` `cut-point-count` (fewer than 2 or more than 64 positions, counted before consecutive repeats are dropped; checked after `non-integer-coordinate`), so the CutLine schema no longer limits the array length. New `cut-reenters-parcel`: every segment inside at most once, but the line leaves and comes back or a bend touches the boundary from inside; `cut-more-than-two-pieces` keeps one straight segment inside more than once and other cuts into more than two pieces. Fold-backs count as `cut-self-intersects`.

Implementation (2026-12-11). Core keeps exact arithmetic: a cut line is a list of grid positions, and each segment's contacts with the boundary are rational path parameters (segment index plus the parameter along it). Checks in order: `non-integer-coordinate`, `cut-point-count`, `out-of-extent`, `cut-degenerate-line` (two consecutive equal positions), `cut-self-intersects` (adjacent segments fold back onto each other, or two non-adjacent segments share a point, which includes a closed line), `cut-endpoint-inside` (first or last position strictly inside), `cut-along-edge` (any segment, also in a part outside the parcel), then the stretches between contacts and positions are classified inside or outside; an inside run ends where the line leaves or touches the boundary. No run is `cut-misses-parcel`; one run is the chord; more than one is `cut-more-than-two-pieces` if a single segment has two inside runs, else `cut-reenters-parcel`. Building the pieces is the existing shared-edge rule: entry and exit and every crossing of two chord segments are snapped once and inserted into every affected ring; bend points between entry and exit are grid points and go into the cut path as they are. An exact point at a bend point (a bend on the boundary, or another line crossing through it) goes into the rings but is not listed as `inserted`: it is an input point, not computed. Two lines whose inside parts are collinear and overlap over a positive length are `plan-duplicate-line` (the old "same chord" rule, per segment). Two-point lines give the same results as before: the 105 parcel-editor 0.1.2 cases and every earlier test pass unchanged.

- API: `SplitPlanner.planInSet` takes each line as its positions (a one-position line is no JTS `LineString`), so a line of 0, 1 or 65 positions reaches core and is a 422 `plan-line-invalid` with `lineReason` `cut-point-count`. The request reader keeps a hard cap of 10,000 positions per line (400 above it), next to the existing 32 lines.
- Cases: 16 polyline cases in `fixtures/extra` (cut: bend inside, concave field, bends at a corner and on an edge, segment through a corner, self-intersecting, closed, repeated position, end inside, one segment inside twice, leave and re-enter, bend touching the boundary from inside, 65 positions, along an edge; split-plan: two polylines crossing twice into five pieces, `plan-line-invalid` with `cut-self-intersects`, two polylines sharing a stretch). `ApiContractIT` splits a parcel with a bent line and gets 422 `plan-line-invalid` for `cut-self-intersects` and, for 65 positions and for one position, `cut-point-count`.
- Differential (`DifferentialIT`): the polyline cases run like the shared fixtures, with the hand-worked values in place of `results.json`; PostGIS checks core's rings (valid, disjoint, union, exact sums, `ST_Split` with the whole polyline as blade). Refusals shown by PostGIS: `cut-self-intersects` as `NOT ST_IsSimple(l) OR ST_IsClosed(l)`, `cut-reenters-parcel` as `ST_Split` giving more than two pieces, `cut-point-count` as `ST_NumPoints`; `cut-degenerate-line` is now two equal consecutive points. Every accepted split, of the shared fixtures too, is also compared with a JTS polygonize oracle (the original boundary noded with the unsnapped lines): same piece count, areas within the `ST_Split` bound. Result: 16/16 polyline cases agree; the shared fixtures are unchanged (37 splits compared with `ST_Split` and with polygonize).
- Property test `PolylinePropertyTest` (seeded generator, 20,000 cases per property plus the extra seed): random polylines of 2 to 8 positions across random valid parents (bends inside, anywhere in the envelope, at vertices, on edges; sometimes closed, folded or repeated). Each refusal must match what JTS sees (`isSimple`/`isClosed`, an end in the interior, a shared stretch with the boundary, one face, three or more faces with or without a segment inside twice); accepted cuts have two pieces, two oracle faces and piece areas within the snap bound of the faces. Plans of one to three polylines: accepted plans have as many pieces as the oracle has faces, areas within the bound and an exact sum. About 33 % of single polylines and 16 % of plans are accepted; every refusal code is exercised.
- Mutation: two more critical mutants, the self-intersection check in `Cutter.check` and the non-adjacent segment test in `Cutter.simple`; `build/mutation/check.sh` found every earlier anchor unchanged. Result: 992 mutants, 770 detected (77.62 %), 193 survived, 29 without coverage; critical 21/21 killed; floor stays 74 %. PIT took 28 min (37 min for the task) with 4 threads, up from 17 min: the polyline property tests run for every mutant they cover.
- Proof scenarios: `differential` also counts the polyline cases of `fixtures/extra` with jq (21 checks); `api-flow` now cuts parcel A with a stepped polyline (two bend points inside A) and a straight line, still four pieces with exact areas (30 checks).
- v0.4.2 (text only, per parcel-fixtures 0.2.0 and ADR-018): consecutive equal positions are dropped before the checks, so `cut-degenerate-line` means all positions are equal; plan lines may share stretches, and `plan-duplicate-line` means the same chord.

## ADR-018 · Shared fixtures 0.2.0 (2026-12-11)

parcel-editor release v0.3.1 publishes parcel-fixtures 0.2.0 (polyline cut lines). Vendored under `fixtures/parcel-editor/v0.2.0/`, replacing `v0.1.2/` as the 0.1.2 bump replaced 0.1.1. Pins in `lint/fixtures-pin.sha256`: tarball `2b997a36a373becb645c9213f65df959666a995960decce6c33757f966d6dfbb`, `results.json` `96915526e96088c118c31c6a6cce1233f8749abeda917a73b070c40be58bad87` (parcel-geom 0.3.1, 124 cases), `SHA256SUMS` `47eb4f5eafe3c5e5a0f90f775e2c2b22fa5a9aef402558379c6b83d6faa01cf2`.

Two cases disagreed with core; both are consistent with `grid.json`, so core changed (ADR-017 choices made before the release):

- `cut.json` `repeated-point-dropped`: core refused `cut-degenerate-line`. `grid.json` `cutLine.repeatedPoints`: consecutive repeats are dropped before the checks (the point count is taken before). `cut-degenerate-line` now means all points are equal. `Cutter.check` drops the repeats.
- `split-plan.json` `polylines-sharing-a-stretch`: core refused `plan-duplicate-line`. `grid.json` `cutLine.splitPlan`: lines may cross, touch and share stretches; `plan-duplicate-line` is the same chord only (same inside part, ignoring direction and straight-through bend points). `Cutter.sameChord` compares the chord vertices; `Cutter.build` puts the ends of a shared collinear stretch on both cut paths, so the stretch is one edge.

The other ADR-017 choices agree with the fixtures: a closed line is `cut-self-intersects` (`closed-line-refused`); `cut-along-edge` holds for any segment (`grid.json` names no exception for trimmed ends); 65 positions is `cut-point-count` (`sixty-five-points-refused`). The 10,000-position cap of the request reader (400) is a request size limit outside the fixtures. No errata, no new allowlist entries.

Results:

| Kind | Core (`FixtureCorpusTest`) | Differential vs PostGIS (`DifferentialIT`) |
|---|---|---|
| validate | 31 / 31 | 30 agree, 1 allowlisted (`exact-long-edge-touch`, unchanged) |
| cut (14 new polyline cases) | 39 / 39 | 39 / 39 |
| split-plan (4 new polyline cases) | 20 / 20 | 20 / 20 |
| neighbour-cut (1 new) | 15 / 15 | 15 / 15 |
| divide, roundtrip | 10 and 9 skipped (as before) | 10 and 9 skipped |
| `fixtures/extra` polyline cases | 14 cut, 5 split-plan | 19 / 19 |

PostGIS witnesses changed with the meanings: `cut-degenerate-line` is `ST_Length(l) = 0`; `plan-duplicate-line` is `ST_Equals` of the two clipped chords. Differential observed: 49 splits compared with `ST_Split` and the JTS polygonize oracle, at most 0.47 of the `ST_Split` bound; 183 disjoint pairs. `mise run proof differential`: 21 / 21 checks.

Extra cases: `polyline-repeated-position` now splits (was `cut-degenerate-line`); new `polyline-all-positions-equal` (`cut-degenerate-line`); `polylines-share-a-stretch` now splits into four pieces (was `plan-duplicate-line`); new `polyline-duplicate-reversed` (reversed line with a straight-through point: `plan-duplicate-line`) and `polylines-share-a-stretch-past-a-point` (a shared stretch with a straight-through point of one line inside it).

Property test `PolylinePropertyTest`: the generator also makes lines whose positions are all equal; JTS sees each line with repeats removed. Accepted plans may have fewer pieces than the unsnapped oracle has faces when two exact points snap to one grid point and close the face between them; such a face must be no larger than the snap bound. The snap bound counts each line's entry and exit, which snap but are not listed as inserted when they land on a parent vertex.

Contract v0.4.2 clarified the handling of consecutive equal positions. Its introduction and the example for `GET /rules` still refer to fixtures 0.1.0. The service reports and uses fixtures 0.2.0. Keep the published [contract checksum](proof.md#reproduce) stable and correct those references in the next contract release.

Mutation: `Cutter.check` and `Cutter.sameChord` changed; every anchor in `build/mutation/mutation-thresholds.json` still matches. PIT: 1013 mutants, 786 detected (77.59 %), 198 survived, 29 without coverage; critical 21/21 killed; floor stays 74 %. PIT took 27.5 min.

## ADR-019 · Reads and splits after v0.1.0 (2026-12-12)

- **Stale splits.** When two editors split the same parcel, the first save retires the parent and advances its version. The second editor needs to know that their version has changed. Checking `If-Match` before retirement returns `412` and the current version. A fresh request to split an already retired parent still gets `409`. [ApiContractIT](../app/src/test/java/be/kristofs/parcels/app/api/ApiContractIT.java) exercises both paths.
- **Neighbour search.** The original split loaded every active polygon while the writer held the dataset lock. [ParcelRepository](../adapters/src/main/java/be/kristofs/parcels/adapters/persistence/ParcelRepository.java) now asks PostGIS for active parcels whose bounding boxes intersect the parent’s envelope expanded by 1 mm. The query can use the existing GiST index. PostGIS may return extra candidates, so Java still checks the exact bounds. The final overlap check continues to cover the full dataset.
- **Parcel history.** A request for `status=all` already returns parents and children in ID order. [ParcelController](../app/src/main/java/be/kristofs/parcels/app/api/ParcelController.java) groups children from those same rows to populate `childIds`. This avoids a separate query per retired parcel and keeps lineage consistent with the returned snapshot.
