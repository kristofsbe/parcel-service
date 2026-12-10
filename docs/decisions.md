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
