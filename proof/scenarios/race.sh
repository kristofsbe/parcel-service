# shellcheck shell=bash
# Scenario: race. Runs the barrier-controlled race test ParcelWriteRaceIT (ADR-005: two writers in
# real transactions against Testcontainers PostGIS, both released together before the lock or the
# second one seen waiting in pg_locks) through Maven failsafe, after a clean build, and judges
# failsafe's XML report: tests ran, no failures or errors, one assertion per test case. The report
# and the Maven log are copied to the output directory.
# Run by proof/run.sh with proof/lib/helpers.sh (check, track_pid, track_container, record_image,
# started_marker, free_port, ROOT, OUT, SEED).

# shellcheck source=proof/lib/service.sh
source "$ROOT/proof/lib/service.sh"

scenario() {
  judge_failsafe_it be.kristofs.parcels.app.service.ParcelWriteRaceIT
}
