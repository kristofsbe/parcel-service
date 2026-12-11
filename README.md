<!-- draft: needs Gemini pass -->
# parcel-service

Backend for [parcel-editor](https://github.com/kristofsbe/parcel-editor): land parcels as GeoJSON over REST, stored in PostGIS, with the geometry rules checked on the server.

<!-- docs/media/demo.gif is recorded later: an overlapping parcel refused, conflict highlighted. -->
![Overlap refused, conflict highlighted](docs/media/demo.gif)

Key numbers (method and sources in [docs/proof.md](docs/proof.md)):

- 160 barrier-controlled races on real PostGIS transactions: exactly one winner per conflicting pair, both writers for a shared edge.
- Lock replaced by a no-op: 7 of 8 race cases fail. Trigger only, no lock: both overlapping writers committed in 14 of 20 races.
- T-junctions reported as overlap: 432 of 999 on metre doubles, 0 of 999 on the integer-millimetre copy `geom_mm`.
- Client, server and database agree on the shared fixtures 0.2.0: 124 cases, 105 compared in core (19 divide and round-trip cases skipped); validate 30/31 (+1 allowlisted), cut 39/39, split-plan 20/20, neighbour-cut 15/15 against PostGIS 3.6.4 / GEOS 3.14.1.
- Mutation testing on core geometry: 1013 mutants, 77.59 % killed (floor 74 %), 21 of 21 critical mutants killed.

## Proof

Every release carries a proof pack: [proof-pack-v0.1.0.zip](https://github.com/kristofsbe/parcel-service/releases/download/v0.1.0/proof-pack-v0.1.0.zip) (start with `index.md` inside). What each part proves, and how to rebuild it: [docs/proof.md](docs/proof.md).

## 1. Video

<!-- TODO: link the 60-90 s video (docs/media/demo.mp4 or a release asset) once recorded. -->
Video: not recorded yet.

## 2. Architecture and the claim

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

Overlap means shared interior area (`ST_Intersects AND NOT ST_Touches`): containment and equality count, a shared edge or corner does not. Every write (create, update, split) runs in a READ COMMITTED transaction whose first statement is `pg_advisory_xact_lock` on the dataset. A deferred constraint trigger checks the final state at commit as a backstop. Layers: `core` has no Spring, JPA, Jackson or I/O; ArchUnit and a lint allowlist enforce it.

Limits:

- One PostgreSQL database: the lock lives there. Several service instances on one database would share it, but only a single instance is tested.
- One writer per dataset at a time. Writes are short, reads never take the lock. Two datasets whose lock keys collide only wait for each other.
- The guarantee covers writes through the service. Direct SQL writers only meet the trigger, which under READ COMMITTED does not see another transaction's uncommitted rows (shown by the negative control above).
- Out of scope: holes and multipolygons, divide-by-area, authentication. The service is not deployed anywhere.

## 3. Invariants

| Invariant | Enforcement layer | File | Proof command |
|---|---|---|---|
| No two active parcels overlap, also under concurrent writes | Dataset advisory lock as first statement | [`DatasetTransactions.java`](app/src/main/java/be/kristofs/parcels/app/service/DatasetTransactions.java), [`DatasetLock.java`](adapters/src/main/java/be/kristofs/parcels/adapters/persistence/DatasetLock.java) | `mise run proof race` |
| No write path skips the lock | Lock token required by every store write; repository and entity package-private | [`ParcelStore.java`](adapters/src/main/java/be/kristofs/parcels/adapters/persistence/ParcelStore.java), [`ParcelWritesNeedTheLockTest.java`](app/src/test/java/be/kristofs/parcels/app/service/ParcelWritesNeedTheLockTest.java) | `mise run verify` |
| Final state has no overlap (backstop) | Deferred constraint trigger on `geom_mm` | [`V2__parcel_overlap_backstop.sql`](adapters/src/main/resources/db/migration/V2__parcel_overlap_backstop.sql) | `mise run verify` (`OverlapBackstopIT`) |
| Stored geometry is valid, SRID 3812, non-zero area, no holes | DB CHECK constraints, after core validation | [`V1__datasets_and_parcels.sql`](adapters/src/main/resources/db/migration/V1__datasets_and_parcels.sql), [`V3__parcel_geom_valid_on_grid.sql`](adapters/src/main/resources/db/migration/V3__parcel_geom_valid_on_grid.sql), [`PolygonValidator.java`](core/src/main/java/be/kristofs/parcels/core/geometry/PolygonValidator.java) | `mise run verify` (`ParcelRoundTripIT`) |
| Shared edges stay exactly shared after a split | Exact rationals, snapped once to the mm grid, inserted into every affected ring | [`SplitPlanner.java`](core/src/main/java/be/kristofs/parcels/core/geometry/SplitPlanner.java), [`ActiveSet.java`](core/src/main/java/be/kristofs/parcels/core/geometry/ActiveSet.java) | `mise run verify` (property tests), `mise run proof api-flow` |
| A split is atomic | One locked transaction for parent, pieces and neighbours | [`ParcelSplitService.java`](app/src/main/java/be/kristofs/parcels/app/service/ParcelSplitService.java) | `mise run proof api-flow` |
| Stale edits are refused | Version check under the lock, ETag / `If-Match` (412, 428) | [`ParcelController.java`](app/src/main/java/be/kristofs/parcels/app/api/ParcelController.java), [`ParcelStore.java`](adapters/src/main/java/be/kristofs/parcels/adapters/persistence/ParcelStore.java) | `mise run proof api-flow` |
| Client, server and database agree | Differential test on the pinned fixtures | [`DifferentialIT.java`](app/src/test/java/be/kristofs/parcels/app/differential/DifferentialIT.java) | `mise run proof differential` |
| Responses match the contract | Contract test over real HTTP | [`ApiContractIT.java`](app/src/test/java/be/kristofs/parcels/app/api/ApiContractIT.java) | `mise run verify` |
| `core` stays pure; JPA and JTS types stay out of the API | ArchUnit, lint rule 004, core classpath | [`LayerRules.java`](app/src/test/java/be/kristofs/parcels/architecture/LayerRules.java) | `mise run verify` |

## 4. Reproduce

Needs Docker and [mise](https://mise.jdx.dev).

```sh
mise install
mise run verify   # static gates, unit, property and integration tests
mise run proof    # all proof scenarios; --seed N to pin the api-flow layout
```

Output: `proof/out/<sha>/<scenario>/<seed>/summary.json`. Mutation testing (`mise run mutation`, about 35 min) and the proof pack (`mise run proof:pack`) are described in [docs/proof.md](docs/proof.md#reproduce).

## 5. Numbers and method

- **Race** (`ParcelWriteRaceIT`): two threads, two pooled connections, real transactions. Pairs: overlap, containment, equality, shared edge. Either a barrier releases both writers right before the lock call, or the first writer pauses while holding the lock and the test sees the second waiting in `pg_locks`. 20 iterations per pair and pause point. A self-join on the stored rows finds no overlapping pair.
- **Non-vacuity**: the same test with the lock statement replaced by a no-op fails 7 of 8 cases.
- **Differential** (`DifferentialIT`): parcel-editor's published `results.json`, core and PostGIS compared on validity, area and split; the one known disagreement is allowlisted by name.
- **Property tests**: own seeded generator, `@ParameterizedTest` per seed, 20,000 cases per property on every build, 400,000 per property in the release run; a failure prints seed and WKT.

All numbers with their sources: [docs/proof.md](docs/proof.md#numbers).

## 6. Tested matrix and known limits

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
- PostGIS `ST_Area` on `geom_mm` is not exact beyond 2^53; the service computes area itself on integers.
- No lock-wait measurements yet.

What I'd add in production: authentication and per-dataset authorisation, a lock wait timeout with metrics on wait time, and no direct SQL write access to `parcel` besides the service.

## 7. Mutation testing and corrections ledger

PIT 1.30.2 on core geometry (`STRONGER` mutators): 1013 mutants, 786 killed (77.59 %), floor 74 % in [`mutation-thresholds.json`](build/mutation/mutation-thresholds.json). 21 named critical mutants (grid snapping, two pieces per cut, self-intersection, the touches exclusion, minimum area, full plan lines) must each be generated and killed; all 21 are. Runs per release, not on PRs. Details: ADR-013, ADR-017 and ADR-018.

Corrections ledger: each rule in [`lint/rules/`](lint/rules) records one mistake an agent made, with a must-flag test. `lint/check.sh` runs them in `mise run verify`.

| Rule | Message |
|---|---|
| `001-no-jackson2-imports` | Import Jackson 3 from `tools.jackson.*` (only `com.fasterxml.jackson.annotation` keeps its old package). |
| `002-no-jts-io-common` | Map GeoJSON by hand (DTO records + `GeometryFactory`) instead of using jts-io-common readers and writers. |
| `003-no-st-overlaps` | Test overlap with `ST_Intersects(a, b) AND NOT ST_Touches(a, b)`, not `ST_Overlaps` (also checked in `*.sql`). |
| `004-core-allowlist` | `core` may only use `java.*`, `org.locationtech.jts.*`, `org.jspecify.*` and its own packages. |

`lint/check.sh` also refuses `ast-grep-ignore` suppression comments, a pom that does not inherit the gates pom, and parcel-editor fixtures that do not match their sha256 pin.

## Contract

[`contracts/openapi.yaml`](contracts/openapi.yaml), version 0.4.1, also published as the [contract-v0.4.1](https://github.com/kristofsbe/parcel-service/releases/tag/contract-v0.4.1) release asset so other repos pin it by URL and sha256. The geometry rules follow parcel-editor's shared fixtures, vendored under `fixtures/parcel-editor/v0.2.0/` and pinned by sha256 in [`lint/fixtures-pin.sha256`](lint/fixtures-pin.sha256). Errors are `application/problem+json`; the OpenAPI page is served at `/swagger-ui/index.html`.

## 8. Decisions and how this was built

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

How this was built: coding agents wrote the code against a written plan, claim and contract. A lead agent planned each step and ran one implementer subagent at a time; the larger PRs (database guard, REST API) also got a separate verifier subagent that wrote adversarial tests before merging. Every PR had to pass the same gates: `mise run verify`, `mise run proof --seed 1`, and the gate guard, which fails a PR that touches gate files (`.github/`, `lint/`, `proof/`, `build/`, ArchUnit rules, thresholds) without the `gate-change` label.

Agent changes the checks rejected:

- Database guard PR: the overlap trigger did not fire on `UPDATE OF id`, and the public JPA repository let code write without the lock. The verifier caught both. The trigger now lists every column it reads; repository and entity are package-private, so a write without the lock token does not compile (`ParcelWritesNeedTheLockTest`).
- REST API PR: a replace with identical content returned 200 but kept the version, so a second client holding the old ETag could still write (lost update). Text with U+0000 and an oversized `declaredAreaM2` gave 500. The verifier's tests in `ApiAdversarialIT` failed before each fix.
- Overlap compared on metre doubles: a probe in `OverlapBackstopIT` showed a legal T-junction reported as overlap in 432 of 999 cases. Fixed before merge with the integer-millimetre column `geom_mm` (0 of 999).

## License

[MIT](LICENSE)
