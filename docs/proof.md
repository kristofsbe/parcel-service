# Proof

**Claim:** two clients writing overlapping parcels at the same time can never both succeed. Overlap means shared interior area (`ST_Intersects AND NOT ST_Touches`): containment and equality count, a shared edge or corner does not.

Every release carries a proof pack: [proof-pack-v0.1.0.zip](https://github.com/kristofsbe/parcel-service/releases/download/v0.1.0/proof-pack-v0.1.0.zip) (411.61 KiB, sha256 `03531607c8ef2c7909231de0f62b7474d492a73146e9a8d944f1c9b9b42ff247`, built from commit `db148a3`). Start with `index.md` inside the zip. Numbers marked *per release* come directly from the `v0.1.0` proof pack and are re-measured by the release workflow on every `v*` tag; the remaining controls are recorded in [decisions.md](decisions.md).

## Numbers

| What | Result (`v0.1.0`) | Source |
|---|---|---|
| Barrier-controlled races, real PostGIS transactions | 160 (4 pair kinds × 2 pause points × 20): one winner per conflicting pair, both writers for a shared edge | `ParcelWriteRaceIT`, ADR-005; *per release* |
| Same races with the dataset lock replaced by a no-op | 7 of 8 race cases fail | ADR-005 |
| Trigger only, no lock (negative control) | Both overlapping writers committed in 10 of 20 racing commits in `v0.1.0` (14 of 20 locally in ADR-005; ratio varies by timing, deterministic interleaving always commits both) | `OverlapBackstopIT`, ADR-005; *per release* |
| T-junctions misjudged as overlap | 432 of 999 on metre doubles, 0 of 999 on the integer-millimetre copy `geom_mm` | `OverlapBackstopIT`, ADR-005; *per release* |
| Differential across TS (`parcel-geom` 0.3.1), Java (`core`/JTS), and PostGIS 3.6.4 / GEOS 3.14.1 | `fixtures 0.2.0`: 105/105 compared cases agree (`validate` 30 agree + 1 allowlisted PostGIS metre-vs-mm case `exact-long-edge-touch`, also refused by the V3 `CHECK` on `geom_mm`; `cut` 39/39; `split-plan` 20/20; `neighbour-cut` 15/15; 19 divide/roundtrip skipped; 0 disagree) + 19/19 service polyline cases (`fixtures/extra`: 14 cut, 5 split-plan); all 49 accepted splits also checked against `ST_Split` and a JTS polygonize oracle (183 disjoint pairs, 0 overlapping on metre doubles only) | `DifferentialIT`, ADR-012, ADR-014, ADR-017, ADR-018; *per release* |
| Shared fixtures `parcel-editor 0.2.0` | 124 cases: 105 compared and agreed in core, 19 skipped (10 divide, 9 roundtrip) | `FixtureCorpusTest`, ADR-004, ADR-018; *per release* |
| Verify test suite (`mise run verify`) | 410 tests total, 0 failures, 0 errors (19 skipped fixture cases): 234 `core` surefire (19 skipped), 76 `app` surefire, 47 `adapters` failsafe, 53 `app` failsafe | `proof-pack-v0.1.0/index.md`; *per release* |
| Property tests (core) | 25,000 cases/property on every build (5,000/seed × 5 seeds); 500,000 cases/property in the long property run (`mise run property:long`: 100,000/seed × 5 seeds, 7 classes, 70 tests, 0 failures) | ADR-004, ADR-016; *per release* |
| Proj4J 1.5.0 EPSG:3812 round trip | 9/9 fixture cases exact, 40,000 random grid points | `GridProjectionTest`, ADR-010; *per release* |
| Contract test | 35 `(operation, status)` pairs checked against `contracts/openapi.yaml` `v0.4.2` (sha256 `dc26cb031b51ce7dd48cbc3d8d5947bcd9cfb5651d9b7be0c36bc28338529e98`) | `ApiContractIT`, ADR-011, ADR-017; *per release* |
| Mutation testing (PIT 1.30.2, core geometry) | 1,013 mutants generated, 786 detected (77.59%, floor 74%: 780 killed, 6 timed out, 198 survived, 29 no coverage); critical 21/21 killed | ADR-013, ADR-017, ADR-018; *per release* |
| Proof scenarios (seed 1) | 4/4 green, 71/71 assertions: `api-flow` 30/30, `differential` 21/21, `race` 14/14, `smoke` 6/6 | ADR-015; *per release* |

## What each part proves

- **race** scenario: runs `ParcelWriteRaceIT`. Two writers in real transactions are released together right before the lock, or the second is observed waiting in `pg_locks` while the first holds it. One wins for overlap, containment, and equality; both win for a shared edge; a self-join on the stored rows finds no overlapping active pair.
- **api-flow** scenario: drives the built jar over HTTP only, with a layout generated from the seed. Overlap is refused with 422, a shared edge is accepted, ETag and `If-Match` stop a stale update (412, 428), and an atomic split by a stepped polyline and a straight line yields four pieces and updates the neighbour. `psql` against the database verifies the result directly, not through the API.
- **differential** scenario: runs `DifferentialIT`. Compares parcel-editor's published `results.json`, `core` (JTS on integer millimetres), and PostGIS on validity, area, cut, and split; the single known PostGIS metre-vs-mm disagreement is allowlisted by name.
- **smoke** scenario: starts the jar against the PostGIS image pinned by digest in `pom.xml`, confirms the health endpoint reports `UP`, and checks `flyway_schema_history`.
- **Property tests**: custom seeded generator, `@ParameterizedTest` per seed; failures print seed, case index, and WKT. Properties cover validation, overlap, cut, split plans, neighbour cuts, and polyline cuts (against an exact JTS polygonize oracle).
- **Mutation testing**: PIT mutates core geometry code (`STRONGER` mutators); 21 named critical mutants (grid snapping, two pieces per cut, self-intersection of parcels and cut lines, the touches exclusion, minimum area, full plan lines) must each be generated and killed, and the detection ratio must stay at or above the 74% floor. A release fails otherwise.
- **Static gates** (`mise run verify`): Error Prone, NullAway, Spotless, ArchUnit layer rules, ast-grep rules (for example no `ST_Overlaps`), gitleaks, actionlint, zizmor, shellcheck, and self-tests of every gate script.

## Reproduce

Requires Docker and [mise](https://mise.jdx.dev); run `mise install` once.

```sh
mise run verify               # static gates, unit, property, and integration tests
mise run proof                # all proof scenarios; --seed N pins the api-flow layout
mise run property:long        # core property tests at 100,000 cases per seed
mise run mutation             # PIT on core geometry plus the critical-mutant gate (~35 min)
mise run proof:pack v0.1.0    # builds proof/out/pack/proof-pack-v0.1.0.zip from the outputs above
```

`mise run property:long` and the proof scenarios run `clean` or overwrite `core/target/surefire-reports`, so run them before `mise run verify` and `mise run mutation` when building a pack locally. The pack refuses to build when any input is missing or red; `--allow-missing` builds a dry run named `-incomplete`.

The release workflow (`.github/workflows/release.yml`) runs these commands in parallel on every pushed `v*` tag and attaches the zip and `.sha256` to the GitHub release.
