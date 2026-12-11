# parcel-service

Backend for [parcel-editor](https://github.com/kristofsbe/parcel-editor): land parcels as GeoJSON over REST, stored in PostGIS, with server-side geometry validation, atomic polyline splits, and concurrent write guards.

![parcel-service animated walkthrough: atomic 1 mm grid polyline split, concurrent write guard, three-way TS/JTS/PostGIS differential check, and v0.1.0 proof numbers](docs/media/demo.gif)

[Watch as MP4 (30 fps)](docs/media/demo.mp4)

Key numbers from `v0.1.0` (method and sources in [docs/proof.md](docs/proof.md)):

- **Concurrent writes**: 160 barrier-controlled races on real PostGIS transactions: one winner per conflicting pair, both writers for a shared edge. With the lock replaced by a no-op, 7 of 8 race cases fail; with the trigger alone (no lock), both overlapping writers committed in 10 of 20 races in `v0.1.0` (14 of 20 locally; deterministic interleaving always commits both).
- **1 mm integer grid**: T-junctions misjudged as overlap drop from 432 of 999 on metre doubles to 0 of 999 on the integer-millimetre copy `geom_mm`.
- **Three-way differential agreement**: 105/105 compared cases of shared fixtures `0.2.0` agree across TypeScript (`parcel-geom` 0.3.1), Java (`core`/JTS), and PostGIS `3.6.4` / GEOS `3.14.1` (+ 1 allowlisted PostGIS metre-vs-mm validation case, 19 divide/roundtrip cases skipped, 0 disagree), plus 19/19 service polyline cases.
- **Tests and proof scenarios**: 410 tests in `mise run verify` (234 core, 76 app unit, 47 adapter integration, 53 app integration; 0 failures, 19 skipped fixture cases), 4/4 proof scenarios green (71/71 assertions: api-flow 30, differential 21, race 14, smoke 6), and 500,000 cases per property in the long property run (100,000/seed × 5 seeds, 70 tests, 0 failures).
- **Mutation testing**: 786 of 1,013 core-geometry mutants detected (77.59%, floor 74%), with 21 of 21 named critical mutants killed.

## Proof

Every release carries a proof pack: [proof-pack-v0.1.0.zip](https://github.com/kristofsbe/parcel-service/releases/download/v0.1.0/proof-pack-v0.1.0.zip) (411.61 KiB, start with `index.md` inside). What each part proves, and how to rebuild it: [docs/proof.md](docs/proof.md).

## Architecture and the claim

```mermaid
flowchart LR
  client["parcel-editor<br/>REST adapter"] -->|"GeoJSON, ETag / If-Match"| app
  subgraph service["parcel-service"]
    app["app<br/>Spring Boot 4 REST<br/>problem+json, If-Match"]
    core["core<br/>pure geometry, exact arithmetic<br/>on the 1 mm EPSG:3812 grid"]
    adapters["adapters<br/>Hibernate Spatial, dataset advisory lock,<br/>Flyway migrations"]
    app --> core
    app --> adapters
    adapters --> core
  end
  adapters --> db[("PostgreSQL 18 + PostGIS 3.6<br/>deferred overlap trigger (backstop)<br/>geom_mm integer-mm copy")]
```

**Claim:** two clients writing overlapping parcels at the same time can never both succeed.

Overlap means shared interior area (`ST_Intersects AND NOT ST_Touches`): containment and equality count, a shared edge or corner does not. Every write (create, update, split) runs in a `READ COMMITTED` transaction whose first statement is `pg_advisory_xact_lock` on the dataset. A deferred constraint trigger checks the final state at commit as a backstop. `core` has no Spring, JPA, Jackson, or I/O; ArchUnit and a lint allowlist enforce the boundary.

Limits:

- One PostgreSQL database: the lock lives there. Several service instances on one database would share it, though only a single instance is tested.
- One writer per dataset at a time. Writes are short and reads never take the lock. Two datasets whose lock keys collide only wait for each other.
- The guarantee covers writes through the service. Direct SQL writers only meet the trigger, which under `READ COMMITTED` does not see another transaction's uncommitted rows (shown by the negative control above).
- Out of scope: holes and multipolygons, divide-by-area, authentication. The service is not deployed publicly.

## Invariants

| Invariant | Enforcement layer | File | Proof command |
|---|---|---|---|
| No two active parcels overlap, also under concurrent writes | Dataset advisory lock as first statement | [`DatasetTransactions.java`](app/src/main/java/be/kristofs/parcels/app/service/DatasetTransactions.java), [`DatasetLock.java`](adapters/src/main/java/be/kristofs/parcels/adapters/persistence/DatasetLock.java) | `mise run proof race` |
| No write path skips the lock | Lock token required by every store write; repository and entity package-private | [`ParcelStore.java`](adapters/src/main/java/be/kristofs/parcels/adapters/persistence/ParcelStore.java), [`ParcelWritesNeedTheLockTest.java`](app/src/test/java/be/kristofs/parcels/app/service/ParcelWritesNeedTheLockTest.java) | `mise run verify` |
| Final state has no overlap (backstop) | Deferred constraint trigger on `geom_mm` | [`V2__parcel_overlap_backstop.sql`](adapters/src/main/resources/db/migration/V2__parcel_overlap_backstop.sql) | `mise run verify` (`OverlapBackstopIT`) |
| Stored geometry is valid, SRID 3812, non-zero area, no holes | DB CHECK constraints, after core validation | [`V1__datasets_and_parcels.sql`](adapters/src/main/resources/db/migration/V1__datasets_and_parcels.sql), [`V3__parcel_geom_valid_on_grid.sql`](adapters/src/main/resources/db/migration/V3__parcel_geom_valid_on_grid.sql), [`PolygonValidator.java`](core/src/main/java/be/kristofs/parcels/core/geometry/PolygonValidator.java) | `mise run verify` (`ParcelRoundTripIT`) |
| Shared edges stay exact after a split | Exact rationals, snapped once to the mm grid, inserted into every affected ring | [`SplitPlanner.java`](core/src/main/java/be/kristofs/parcels/core/geometry/SplitPlanner.java), [`ActiveSet.java`](core/src/main/java/be/kristofs/parcels/core/geometry/ActiveSet.java) | `mise run verify` (property tests), `mise run proof api-flow` |
| A split is atomic | One locked transaction for parent, pieces, and neighbours | [`ParcelSplitService.java`](app/src/main/java/be/kristofs/parcels/app/service/ParcelSplitService.java) | `mise run proof api-flow` |
| Stale edits are refused | Version check under the lock, ETag / `If-Match` (412, 428) | [`ParcelController.java`](app/src/main/java/be/kristofs/parcels/app/api/ParcelController.java), [`ParcelStore.java`](adapters/src/main/java/be/kristofs/parcels/adapters/persistence/ParcelStore.java) | `mise run proof api-flow` |
| Client, server, and database agree | Differential test on the pinned fixtures | [`DifferentialIT.java`](app/src/test/java/be/kristofs/parcels/app/differential/DifferentialIT.java) | `mise run proof differential` |
| Responses match the contract | Contract test over real HTTP | [`ApiContractIT.java`](app/src/test/java/be/kristofs/parcels/app/api/ApiContractIT.java) | `mise run verify` |
| `core` stays pure; JPA and JTS types stay out of the API | ArchUnit, lint rule 004, core classpath | [`LayerRules.java`](app/src/test/java/be/kristofs/parcels/architecture/LayerRules.java) | `mise run verify` |

## Reproduce

Requires Docker and [mise](https://mise.jdx.dev).

```sh
mise install
mise run verify   # static gates, unit, property, and integration tests
mise run proof    # all proof scenarios; --seed N pins the api-flow layout
```

Output: `proof/out/<sha>/<scenario>/<seed>/summary.json`. Mutation testing (`mise run mutation`, ~35 min), the long property run (`mise run property:long`), and the proof pack (`mise run proof:pack`) are described in [docs/proof.md](docs/proof.md#reproduce).

## Numbers and method

- **Race** (`ParcelWriteRaceIT`): two threads, two pooled connections, real transactions. Pairs: overlap, containment, equality, shared edge. Either a barrier releases both writers right before the lock call, or the first writer pauses while holding the lock and the test observes the second waiting in `pg_locks`. 20 iterations per pair and pause point (160 races). A self-join on the stored rows confirms no overlapping active pair.
- **Non-vacuity**: replacing the lock statement with a no-op fails 7 of 8 race cases.
- **Differential** (`DifferentialIT`): compares parcel-editor's published `results.json`, `core` (JTS on integer millimetres), and PostGIS on validity, area, and split; the single PostGIS metre-vs-mm disagreement (`validate.json/exact-long-edge-touch`) is allowlisted by name.
- **Property tests**: custom seeded generator, `@ParameterizedTest` per seed, 25,000 cases per property on every build (5,000/seed × 5 seeds) and 500,000 per property in the release run (100,000/seed × 5 seeds, 70 tests); failures print seed and WKT.

Full numbers and sources: [docs/proof.md](docs/proof.md#numbers).

## Tested matrix and known limits

| Part | Version |
|---|---|
| Java | Temurin 25.0.5.1 |
| Spring Boot | 4.2.0 (Jackson 3) |
| Hibernate ORM + Spatial | 7.4.15.Final |
| JTS / Proj4J | 1.20.0 / 1.5.0 |
| Flyway | 12.11.0 |
| PostgreSQL / PostGIS / GEOS | 18.6 / 3.6.4 / 3.14.1, image `postgis/postgis@sha256:4a43e3c3…` (pinned in `pom.xml`) |
| Testcontainers | 2.0.5 |
| Maven | 3.9.16 (wrapper) |

Known limits, besides those of the claim:

- Divide-by-area is not implemented (10 fixture cases skipped).
- PostGIS `ST_Area` on `geom_mm` loses exactness beyond 2^53; the service computes area directly on integers.
- No lock-wait latency measurements yet.

For production deployment, add authentication and per-dataset authorisation, a lock wait timeout with wait-time metrics, and restrict direct SQL write access to `parcel`.

## Mutation testing and corrections ledger

PIT 1.30.2 on core geometry (`STRONGER` mutators): 1,013 mutants generated, 786 detected (77.59%: 780 killed, 6 timed out), 198 survived, 29 no coverage; floor 74% in [`mutation-thresholds.json`](build/mutation/mutation-thresholds.json). All 21 named critical mutants (grid snapping, two pieces per cut, self-intersection, the touches exclusion, minimum area, full plan lines) must be generated and killed; 21/21 are. Runs per release, not on PRs. Details: ADR-013, ADR-017, and ADR-018.

Corrections ledger: each rule in [`lint/rules/`](lint/rules) records a real agent mistake with a must-flag test. `lint/check.sh` enforces them in `mise run verify`.

| Rule | Message |
|---|---|
| `001-no-jackson2-imports` | Import Jackson 3 from `tools.jackson.*` (only `com.fasterxml.jackson.annotation` keeps its old package). |
| `002-no-jts-io-common` | Map GeoJSON by hand (DTO records + `GeometryFactory`) instead of using jts-io-common readers and writers. |
| `003-no-st-overlaps` | Test overlap with `ST_Intersects(a, b) AND NOT ST_Touches(a, b)`, not `ST_Overlaps` (also checked in `*.sql`). |
| `004-core-allowlist` | `core` may only use `java.*`, `org.locationtech.jts.*`, `org.jspecify.*`, and its own packages. |

`lint/check.sh` also rejects `ast-grep-ignore` comments, any `pom.xml` that drops the gates parent, and `parcel-editor` fixtures that do not match their sha256 pin.

## Contract

[`contracts/openapi.yaml`](contracts/openapi.yaml), version `0.4.2`, published as [contract-v0.4.2](https://github.com/kristofsbe/parcel-service/releases/tag/contract-v0.4.2) (`openapi.yaml`, 31.33 KiB, sha256 `dc26cb031b51ce7dd48cbc3d8d5947bcd9cfb5651d9b7be0c36bc28338529e98`) so clients pin it by URL and checksum. Geometry rules follow parcel-editor's shared fixtures, vendored under `fixtures/parcel-editor/v0.2.0/` and pinned by sha256 in [`lint/fixtures-pin.sha256`](lint/fixtures-pin.sha256). Errors use `application/problem+json`; the OpenAPI UI is served at `/swagger-ui/index.html`.

## Decisions and how this was built

[docs/decisions.md](docs/decisions.md):

| ADR | Title |
|---|---|
| 001 | API contract v0.1 |
| 002 | Foundation |
| 003 | Spike: spatial round trip |
| 004 | Core geometry; spike: JTS side of the shared fixtures |
| 005 | No-overlap enforcement: dataset advisory lock, deferred trigger as backstop |
| 006 | Gate hardening |
| 007 | API contract v0.2 |
| 008 | API contract v0.3: aligned with the shared fixtures |
| 009 | Proof runner: no wall-clock ordering in the verdict |
| 010 | REST API on contract v0.3.0 |
| 011 | API contract v0.3.1 |
| 012 | Differential test: parcel-geom vs core vs PostGIS |
| 013 | Mutation testing: PIT on core geometry, named critical mutants |
| 014 | Validity also checked on the millimetre copy |
| 015 | Proof scenarios: api-flow, race, differential |
| 016 | Release pipeline and proof pack |
| 017 | API contract v0.4.0: polyline cut lines |
| 018 | Shared fixtures 0.2.0 |

How this was built: coding agents wrote the code against a written plan, claim, and contract. A lead agent planned each step and ran one implementer subagent at a time; the larger PRs (database guard, REST API) also got a separate verifier subagent that wrote adversarial tests before merging. Every PR had to pass the same gates: `mise run verify`, `mise run proof --seed 1`, and the gate guard, which fails a PR that touches gate files (`.github/`, `lint/`, `proof/`, `build/`, ArchUnit rules, thresholds) without the `gate-change` label.

Agent changes rejected by the checks:

- **Database guard PR**: the overlap trigger did not fire on `UPDATE OF id`, and the public JPA repository allowed writes without the lock. The verifier caught both. The trigger now lists every column it reads (`id`, `geom`, `status`, `dataset_id`), and the repository and entity are package-private so a write without the lock token does not compile (`ParcelWritesNeedTheLockTest`).
- **REST API PR**: a replace with identical content returned 200 without incrementing the version, so a second client holding the old ETag could still write (lost update). Strings containing U+0000 and oversized `declaredAreaM2` values returned 500. The verifier's tests in `ApiAdversarialIT` failed before each fix.
- **Overlap on metre doubles**: a probe in `OverlapBackstopIT` showed a legal T-junction reported as overlap in 432 of 999 cases. Fixed before merge with the generated integer-millimetre column `geom_mm` (0 of 999).

## License

[MIT](LICENSE)
