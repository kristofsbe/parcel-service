# Verifying Parcel Service

The key test is whether two people can create overlapping fields at the same time. Run `mise run proof race --seed 1` with Docker available, or open `proof-pack-v0.1.0/index.md` in the [release archive](https://github.com/kristofsbe/parcel-service/releases/download/v0.1.0/proof-pack-v0.1.0.zip). The index lists the test results and paths to the raw reports.

The figures below refer to [v0.1.0](https://github.com/kristofsbe/parcel-service/releases/tag/v0.1.0), commit `db148a3`. The current branch also tests stale splits on retired parcels and limits the rows loaded to find neighbours. The [HTTP walkthrough](walkthrough.md) targets the current branch.

## Concurrent edits

[ParcelWriteRaceIT](../app/src/test/java/be/kristofs/parcels/app/service/ParcelWriteRaceIT.java) uses two database connections and two real transactions. One test releases both writers immediately before they request the dataset lock. A second pauses the first writer after checking for overlap and waits until PostgreSQL reports the other writer blocked in `pg_locks`.

Each arrangement runs 20 times for each pair of shapes. A separate SQL query compares the stored parcels after every race.

| Relationship | Expected result | Observed |
| --- | --- | --- |
| Partial overlap | One save | 40 of 40 |
| One parcel contains the other | One save | 40 of 40 |
| Identical polygons | One save | 40 of 40 |
| Shared edge only | Both save | 40 of 40 |

**Why the lock matters.** A [control test](../adapters/src/test/java/be/kristofs/parcels/adapters/persistence/OverlapBackstopIT.java) bypassed the lock and kept the deferred trigger. Both conflicting transactions committed in 10 of 20 races in the release run. The count varies with timing. Forcing both transactions to check before either commits reproduces the problem consistently. A separate experiment in [ADR-005](decisions.md#adr-005--no-overlap-enforcement-dataset-advisory-lock-deferred-trigger-as-backstop-2026-12-11) replaced the lock statement with a no-op and failed seven of eight test cases.

## Shared geometry cases

[Parcel Editor v0.3.1](https://github.com/kristofsbe/parcel-editor/releases/tag/v0.3.1) publishes 124 geometry examples and their TypeScript results. The [Java comparison](../app/src/test/java/be/kristofs/parcels/app/differential/DifferentialIT.java) uses [pinned copies](../lint/fixtures-pin.sha256) and checks the corresponding geometry operations in PostGIS.

| Case | Compared | Result |
| --- | ---: | --- |
| Validation | 31 | Java matched TypeScript in all 31. One PostGIS check on metre coordinates differed. |
| Single cuts | 39 | All matched |
| Split plans | 20 | All matched |
| Cuts next to neighbours | 15 | All matched |
| Divide by area | 0 | 10 skipped. The API has no divide-by-area operation. |
| Coordinate round trips | 0 | 9 skipped here. [GridProjectionTest](../app/src/test/java/be/kristofs/parcels/app/api/GridProjectionTest.java) checks all nine and 40,000 generated points separately. |

In `exact-long-edge-touch`, a vertex lies exactly on a 290 km edge. With floating-point metres the point moves just enough for PostGIS to consider the ring valid. The integer-millimetre copy catches the self-intersection. Both the Java validator and the [database constraint](../adapters/src/main/resources/db/migration/V3__parcel_geom_valid_on_grid.sql) reject this parcel.

The same precision issue can make a legal boundary junction look like a sliver of overlap. Of 999 valid junctions, the metre representation misclassified 432. The millimetre representation misclassified none.

A further 19 service-specific polyline cases cover 14 cuts and five plans. Across the two sets, the test compared 49 accepted splits with PostGIS `ST_Split` and an independent JTS polygonisation, checking 183 pairs of pieces for overlap.

## Numbers

| Release check | Result |
| --- | --- |
| [HTTP workflow](../proof/scenarios/api-flow.sh) | 30/30 assertions. Two lines split a field into four plots. Direct SQL checks the areas, shared point, lineage and absence of overlap. |
| Geometry comparison | 21/21 assertions covering the cases above and the one documented exception |
| Concurrent writes | 14/14 assertions covering the 160 races |
| Startup | 6/6 assertions for the JAR, health endpoint and Flyway migration |
| Maven tests | 410 reported, 391 passed, 19 skipped. Core reported 234 including skips, app 76 unit and 53 integration, adapters 47 integration. |
| [API contract](../app/src/test/java/be/kristofs/parcels/app/api/ApiContractIT.java) | 35 operation and status combinations tested over HTTP against the OpenAPI contract |
| [Generated geometry tests](../core/src/test/java/be/kristofs/parcels/core/geometry/PropertySupport.java) | 25,000 examples per property in a normal build, 500,000 per property in the release run. Failures include the seed, case index and geometry. |
| [Mutation testing](../build/mutation/mutation-thresholds.json) | PIT detected 786 of 1,013 mutations (77.59%, minimum 74%). Tests killed 780 including all 21 critical mutations, 6 timed out, 198 survived and 29 had no coverage. |

The release ran on Temurin 25.0.5.1, Maven 3.9.16, Spring Boot 4.2.0, JTS 1.20.0 and PostgreSQL 18.6 with PostGIS 3.6.4 and GEOS 3.14.1. The [root POM](../pom.xml) pins the PostGIS image by digest.

## Reproduce

Install Docker and [mise](https://mise.jdx.dev), then run `mise install` in the repository root. To exercise a single scenario, run `mise run proof api-flow --seed 1`. Its request and response files appear under `proof/out/<sha>/api-flow/1/`.

To build the whole archive locally, use this order. The proof scenarios clean Maven output and the long property run replaces the core test reports.

```sh
mise run proof --seed 1
mise run property:long
mise run verify
mise run mutation
mise run proof:pack
```

The [release workflow](../.github/workflows/release.yml) can run the first four commands in parallel because each starts in a separate checkout. It combines the reports and uploads a ZIP archive and SHA-256 checksum on a release tag.

| Download | SHA-256 |
| --- | --- |
| [Proof pack v0.1.0](https://github.com/kristofsbe/parcel-service/releases/download/v0.1.0/proof-pack-v0.1.0.zip) | `03531607c8ef2c7909231de0f62b7474d492a73146e9a8d944f1c9b9b42ff247` |
| [OpenAPI v0.4.2](https://github.com/kristofsbe/parcel-service/releases/download/contract-v0.4.2/openapi.yaml) | `dc26cb031b51ce7dd48cbc3d8d5947bcd9cfb5651d9b7be0c36bc28338529e98` |

**Contract note.** The published OpenAPI introduction and example response mention fixtures 0.1.0. The running service reports 0.2.0 at `GET /rules`, matching the [geometry rules](../fixtures/parcel-editor/v0.2.0/fixtures/grid.json). The published file stays byte-for-byte identical for clients that pin its checksum.
