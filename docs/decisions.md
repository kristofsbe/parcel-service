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
