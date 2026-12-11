# parcel-service

Backend for parcel-editor: parcels as GeoJSON over REST, stored in PostGIS. Claim: two clients writing overlapping parcels at the same time can never both succeed. Contract: `contracts/openapi.yaml`.

- `mise install` once, then `mise run verify` (lint ledger, gitleaks, actionlint, zizmor, shellcheck, Maven build with Error Prone, NullAway, Spotless, ArchUnit).
- `mise run proof [scenario] [--seed N]` writes `proof/out/<sha>/<scenario>/<seed>/summary.json`.
- `mise run mutation`: PIT on core geometry, then the critical-mutant list and kill-ratio floor in `build/mutation/mutation-thresholds.json` (ADR-013). Report: `core/target/pit-reports/`.
- Done = `verify` green and the proof output of the touched scenarios attached to the PR.
- Stop when: the same check fails 3 times with no new hypothesis, or the next step needs a credential, a deploy or a new dependency without an ADR in `docs/decisions.md`. Write the question down.
- If you were corrected, add a rule (`lint/rules/`) or a test, not a sentence here.
- Gated paths (list in `.github/gate-guard/gated.jq`, ADR-006) need the `gate-change` label at PR creation: `.github/`, `lint/`, `proof/`, `build/` (all plugin config), `.mvn/`, `mvnw*`, `mise.toml`, `core/pom.xml`, ArchUnit rules and fixtures, ignore files. Other poms: dependency changes only.
- Layers: `core/` pure domain (no Spring, JPA, Jackson, I/O), `adapters/`, `app/`. ArchUnit enforces it.
- Heavy local runs (Maven test builds, Testcontainers): `flock /tmp/engineer-portfolio-heavy.lock <cmd>`.

Pointers:
- Spring Boot 4 uses Jackson 3: `tools.jackson.*` (annotations stay `com.fasterxml.jackson.annotation`).
- Testcontainers 2 renamed artifacts: `org.testcontainers:testcontainers-postgresql`, `testcontainers-junit-jupiter`.
- No jts-io-common (pulls in json-simple): map GeoJSON by hand to `GeometryFactory`.
- Overlap = `ST_Intersects(a, b) AND NOT ST_Touches(a, b)`; `ST_Overlaps` misses containment and equality.
- Every write (create, update, split) runs `pg_advisory_xact_lock(dataset)` as its first statement.
- No jqwik: seeded generator + `@ParameterizedTest`, print seed and WKT.
