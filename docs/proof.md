# Proof

Claim: two clients writing overlapping parcels at the same time can never both succeed. Overlap means shared interior area (`ST_Intersects AND NOT ST_Touches`): containment and equality count, a shared edge or corner does not.

Every release carries a proof pack: [proof-pack-v0.1.0.zip](https://github.com/kristofsbe/parcel-service/releases/download/v0.1.0/proof-pack-v0.1.0.zip). Start with `index.md` inside it. Numbers marked *per release* are measured again by the release workflow; the values below are from the runs recorded in [decisions.md](decisions.md).

## Numbers

| What | Result | Source |
|---|---|---|
| Barrier-controlled races, real transactions on PostGIS | 160 (4 pair kinds x 2 pause points x 20): one winner per conflicting pair, both writers for a shared edge | `ParcelWriteRaceIT`, ADR-005; *per release*, see index.md in the zip |
| Same races with the dataset lock replaced by a no-op | 7 of 8 cases fail | ADR-005 |
| Trigger only, no lock (negative control) | both overlapping writers committed in 14 of 20 races | `OverlapBackstopIT`, ADR-005 |
| T-junction reported as overlap | 432 of 999 on metre doubles, 0 of 999 on the integer-millimetre copy `geom_mm` | `OverlapBackstopIT`, ADR-005 |
| Differential vs PostGIS 3.6.4 / GEOS 3.14.1 | fixtures 0.2.0: validate 30/31 (+1 allowlisted, also refused by the V3 CHECK on `geom_mm`), cut 39/39, split-plan 20/20, neighbour-cut 15/15; polyline cases of `fixtures/extra` 19/19; every accepted split also against a JTS polygonize oracle | `DifferentialIT`, ADR-012, ADR-014, ADR-017, ADR-018; *per release* |
| Shared fixtures parcel-editor 0.2.0 | 124 cases: 105 agree with core, 19 skipped (divide 10, roundtrip 9) | `FixtureCorpusTest`, ADR-004, ADR-018 |
| Property tests (core) | 20,000 cases per property (4 seeds x 5,000) on every build, 400,000 per property (4 seeds x 100,000) plus an extra seed in the release run | ADR-004, ADR-016; *per release* |
| Proj4J 1.5.0 EPSG:3812 round trip | 9/9 fixture cases exact, 40,000 random grid points | `GridProjectionTest`, ADR-010 |
| Contract test | 33 (operation, status) pairs checked against `contracts/openapi.yaml` v0.3.1 | `ApiContractIT`, ADR-011 |
| Mutation testing (PIT, core geometry) | 1013 mutants, 786 killed (77.59 %), floor 74 %, critical 21/21 killed | ADR-013, ADR-017, ADR-018; *per release* |
| Proof scenarios (seed 1) | api-flow 30, differential 21, race 14, smoke 6 assertions | ADR-015; *per release* |

## What each part proves

- **race** scenario: runs `ParcelWriteRaceIT`. Two writers in real transactions are released together right before the lock, or the second is seen waiting in `pg_locks` while the first holds it. Exactly one wins for overlap, containment and equality; both win for a shared edge; a self-join on the stored rows finds no overlapping pair.
- **api-flow** scenario: drives the built jar over HTTP only, with a layout from the seed. Overlap is refused with 422, a shared edge is accepted, ETag and `If-Match` stop a stale update (412, 428), and an atomic split by a polyline and a straight line gives four pieces and updates the neighbour. psql in the database checks the result, not the API.
- **differential** scenario: runs `DifferentialIT`: parcel-editor's published `results.json`, core (JTS on integer millimetres) and PostGIS must agree on validity, area, cut and split; the one known disagreement is allowlisted by name.
- **smoke** scenario: the jar starts against the PostGIS image pinned by digest in `pom.xml`, reports healthy and has applied the Flyway migrations.
- **Property tests**: own seeded generator, `@ParameterizedTest` per seed; a failure prints seed, case index and WKT. Properties cover validation, overlap, cut, split plans, neighbour cuts and polyline cuts (against a JTS polygonize oracle).
- **Mutation testing**: PIT changes core geometry code; 21 named critical mutants (grid snapping, two pieces per cut, self-intersection of parcels and of cut lines, the touches exclusion, minimum area, full plan lines) must each be generated and killed, and the kill ratio must stay at or above the floor. A release fails otherwise.
- **Static gates** (`mise run verify`): Error Prone, NullAway, Spotless, ArchUnit layer rules, ast-grep rules (for example no `ST_Overlaps`), gitleaks, actionlint, zizmor, shellcheck, and self-tests of every gate script.

## Reproduce

Needs Docker and [mise](https://mise.jdx.dev); `mise install` once.

```sh
mise run verify               # static gates, unit, property and integration tests
mise run proof                # all proof scenarios; --seed N to pin the api-flow layout
mise run property:long        # core property tests at 100,000 cases per seed
mise run mutation             # PIT on core geometry plus the critical-mutant gate (about 35 min)
mise run proof:pack v0.1.0    # proof/out/pack/proof-pack-v0.1.0.zip from the outputs above
```

`mise run property:long` and the proof scenarios run `clean` or replace `core/target/surefire-reports`, so run them before `mise run verify` and `mise run mutation` when building a pack locally. The pack refuses to build when an input is missing or red; `--allow-missing` builds a dry run named `-incomplete`.

The release workflow (`.github/workflows/release.yml`) runs the same commands on a pushed `v*` tag and attaches the zip to the GitHub release.
