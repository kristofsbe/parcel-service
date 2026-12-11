# shellcheck shell=bash
# Self-test fixture for proof/run.sh (never part of the real inventory). Runs against the docker
# stub: GREEN when the stub removes the container, RED when STUB_DOCKER_RM_FAILS=1.
scenario() {
  : >"$STUB_DOCKER_STATE/proof-selftest-db"
  track_container proof-selftest-db
  check "container exists" docker container inspect proof-selftest-db
}
