# Parcel Service

A land management team needs to split a field in two. The new dividing line ends on a neighbour’s boundary. A colleague still has the original field open and could overwrite the change.

Parcel Service is the Java backend for [Parcel Editor](https://github.com/kristofsbe/parcel-editor). It saves both new plots and the updated boundary together, keeps a record of the original field and tells the second editor when their copy is out of date.

![A 100 m square field becomes two 5,000 m² plots. The neighbouring field gains the same boundary point. A second save based on the old version is refused.](docs/media/demo.gif)

[Watch the illustrated example (MP4, 24 seconds)](docs/media/demo.mp4) · [Still image](docs/media/overview.png) · [Replay the requests](docs/walkthrough.md)

## What happens when someone saves

In the [example tested over HTTP](app/src/test/java/be/kristofs/parcels/app/api/ApiContractIT.java), field A shares its eastern edge with B. A cut halfway up A creates two plots of 5,000 m² each. B keeps its area and gains a point along the shared edge. All three active plots now refer to exactly the same point.

A stays in the register as a retired parcel, linked to both new plots. If a check fails, the transaction rolls back and the original fields stay as they were.

## Architecture

![Spring Boot coordinates each request. The geometry module plans the split. The persistence adapter locks the dataset and writes the result to PostGIS, which checks for overlap at commit.](docs/media/architecture.svg)

The application is one Spring Boot service with three Maven modules. The [HTTP layer](app/src/main/java/be/kristofs/parcels/app/api) accepts GeoJSON and delegates the transaction to [ParcelSplitService](app/src/main/java/be/kristofs/parcels/app/service/ParcelSplitService.java). [Core](core/src/main/java/be/kristofs/parcels/core/geometry) handles geometry with Java and JTS, independent of Spring and the database. The [persistence adapter](adapters/src/main/java/be/kristofs/parcels/adapters/persistence) uses Hibernate Spatial and PostGIS.

### Two ways a save can go wrong

- **Two people edit the same field.** The editor sends the parcel’s last known `ETag` in the `If-Match` header. A stale version returns `412` with the current version. A missing precondition returns `428`.
- **Two people draw different fields over the same ground.** Neither field has a prior version to check. Writers take a [PostgreSQL advisory lock](adapters/src/main/java/be/kristofs/parcels/adapters/persistence/DatasetLock.java) for the dataset before checking the other parcels. Under `READ COMMITTED`, the next writer sees the first commit when it checks for overlap. A conflict returns `422` with the affected parcels and overlap geometry.

The lock serialises even unrelated edits within one dataset. Reads can continue. A [deferred trigger](adapters/src/main/resources/db/migration/V2__parcel_overlap_backstop.sql) checks the final state at commit. On its own it can miss another writer’s uncommitted changes, so the concurrency guarantee depends on all writers using the service.

### Where the boundary goes

A shared edge or corner is legal. Containment and identical polygons both count as overlap. The [spatial query](adapters/src/main/java/be/kristofs/parcels/adapters/persistence/OverlapQuery.java) uses `ST_Intersects AND NOT ST_Touches` to cover all four cases.

The [split planner](core/src/main/java/be/kristofs/parcels/core/geometry/SplitPlanner.java) computes intersections as fractions, rounds each new point once to a 1 mm grid in Belgian Lambert 2008 and reuses it on both sides. The grid defines numerical precision. Survey accuracy depends on the source data.

## Evidence

| Question | Result |
| --- | --- |
| Can two conflicting saves both succeed? | Across [160 controlled races](app/src/test/java/be/kristofs/parcels/app/service/ParcelWriteRaceIT.java) on PostGIS, one write succeeded for each conflicting pair. Both succeeded when the fields only shared an edge. |
| Does the grid make a measurable difference? | Using floating-point metres, PostGIS flagged 432 of 999 valid boundary junctions as overlaps. With integer millimetres, it flagged none. |
| Do the editor and server agree? | Java matched the editor in all 105 cases compared. Of the 124 shared cases, the suite skips 10 area divisions and 9 coordinate conversions. PostGIS had [one documented discrepancy](docs/proof.md#shared-geometry-cases) within the 105. |

The [v0.1.0 release](https://github.com/kristofsbe/parcel-service/releases/tag/v0.1.0) includes [test reports and scenario results](https://github.com/kristofsbe/parcel-service/releases/download/v0.1.0/proof-pack-v0.1.0.zip). Its four scenarios passed all 71 assertions. The [test notes](docs/proof.md) cover the race setup, negative controls, property tests and mutation results. Throughput and lock-wait times remain unmeasured.

## Run locally

From the repository root, use Docker and [mise](https://mise.jdx.dev) to start the API with a disposable database. The Maven wrapper builds the executable JAR. Flyway applies the schema on startup.

```sh
mise install
mise exec -- ./mvnw -DskipTests package
image=$(awk -F '[<>]' '/<postgis.image>/ {print $3}' pom.xml)
docker run -d --rm --name parcel-demo-db -p 127.0.0.1:55432:5432 \
  -e POSTGRES_DB=parcels -e POSTGRES_USER=parcels -e POSTGRES_PASSWORD=demo-only "$image"
docker exec parcel-demo-db pg_isready -h 127.0.0.1 -U parcels -d parcels
```

Once `pg_isready` reports `accepting connections` (repeat the last command if needed), start the service.

```sh
SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:55432/parcels \
SPRING_DATASOURCE_USERNAME=parcels SPRING_DATASOURCE_PASSWORD=demo-only \
  mise exec -- java -jar app/target/parcel-service.jar --server.address=127.0.0.1
```

Open [the geometry rules](http://localhost:8080/rules) or [Swagger UI](http://localhost:8080/swagger-ui/index.html). To try a split, [follow the HTTP walkthrough](docs/walkthrough.md) or start the map in another terminal from the [Parcel Editor](https://github.com/kristofsbe/parcel-editor) repository root with Node 26 and Vite+.

```sh
vp install
VITE_PARCEL_SERVICE_URL=http://localhost:8080 vp run demo:dev
```

Open [the local editor](http://localhost:5173), add the sample set, split a field and save. Reload to see the stored result. The public editor demo uses browser storage. The server commits each split atomically, though a whole editing session may involve several requests.

Stop the API and editor with Ctrl+C. Run `docker stop parcel-demo-db` to remove the disposable database and its data.

## Tests and further reading

```sh
mise run verify           # Static checks, unit tests and container integration tests
mise run proof --seed 1   # HTTP workflow, write races, geometry comparisons and startup
```

- [OpenAPI contract](contracts/openapi.yaml) · [Versioned download](https://github.com/kristofsbe/parcel-service/releases/tag/contract-v0.4.2) · [Design decisions](docs/decisions.md)
- **Scope.** Single-ring polygons, no holes. The server supports straight and bent cuts. Divide-by-area runs in the editor. The API has no authentication and is intended for local use. A shared deployment would need per-dataset permissions, restricted database write access and a limit on lock waits.
- **Development.** AI coding agents implemented the service from a written contract. One review found that saving identical content left the old version valid, which let a second writer reuse a stale ETag. The [regression tests](app/src/test/java/be/kristofs/parcels/app/api/ApiAdversarialIT.java) cover that case.

[MIT licence](LICENSE)
