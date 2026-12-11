# shellcheck shell=bash
# shellcheck disable=SC2016 # jq filters name jq variables ($f, $n) in single quotes on purpose
# Scenario: differential. Runs DifferentialIT (ADR-012: parcel-geom's published results vs core vs
# PostGIS on the pinned shared fixtures) through Maven failsafe after a clean build, judges
# failsafe's XML report, and reads the test's own output (differential.json, copied here with
# differential.md): no disagreement outside the allowlist, and per file the case count equals the
# number of cases in the fixture file itself, counted here with jq (compared + skipped included);
# the polyline cases of fixtures/extra (ADR-017) are counted the same way.
# Run by proof/run.sh with proof/lib/helpers.sh (check, track_pid, track_container, record_image,
# started_marker, free_port, ROOT, OUT, SEED).

# shellcheck source=proof/lib/service.sh
source "$ROOT/proof/lib/service.sh"

scenario() {
  local result="$ROOT/app/target/differential/differential.json" fixtures file want
  rm -rf "$ROOT/app/target/differential"
  judge_failsafe_it be.kristofs.parcels.app.differential.DifferentialIT

  check "differential.json and differential.md written by this run" \
    test -s "$result" -a "$result" -nt "$(started_marker)" -a -s "${result%.json}.md"
  cp "$result" "${result%.json}.md" "$OUT/"
  result="$OUT/differential.json"

  check "differential: verdict agree, no structural problem" \
    jq -e '.verdict == "agree" and .structural == []' "$result"
  check "differential: no aspect of any case disagrees" \
    jq -e '[.cases[] | (.validity, .area, .split) | select(.verdict == "disagree")] | length == 0' \
    "$result"
  check "differential: every allowlisted aspect is listed in the allowlist" jq -e '
    (.allowlist | keys) as $keys
    | [.cases[] as $c | ("validity", "area", "split") as $a
       | select($c[$a].verdict == "allowlisted") | "\($c.file)/\($c.id)/\($a)"] as $hits
    | ($hits | length) == ($keys | length) and ($hits | sort) == ($keys | sort)' "$result"

  # Independent count: the fixture files of the pinned release, not the test's own bookkeeping.
  fixtures="$ROOT/fixtures/parcel-editor/v0.1.2/fixtures"
  check "differential: counts cover exactly the six case files and the two polyline files" jq -e \
    '(.counts | keys) == ["cut.json", "divide.json", "extra/cut.json", "extra/split-plan.json",
                          "neighbour-cut.json", "roundtrip.json", "split-plan.json",
                          "validate.json"]' "$result"
  for file in validate.json cut.json split-plan.json neighbour-cut.json divide.json roundtrip.json; do
    want=$(jq '.cases | length' "$fixtures/$file")
    check "differential: $file has $want cases in the fixture file, all compared or skipped" \
      jq -e --arg f "$file" --argjson n "$want" \
      '.counts[$f] | .cases == $n and .compared + .skipped == $n and $n > 0' "$result"
  done
  # Polyline cuts (ADR-017): cases of fixtures/extra with a line of more than two positions.
  for file in cut.json split-plan.json; do
    want=$(jq '[.cases[] | .input | select(any((.line // empty), (.lines // [])[]; length > 2))]
               | length' "$ROOT/fixtures/extra/$file")
    check "differential: extra/$file has $want polyline cases, all compared" \
      jq -e --arg f "extra/$file" --argjson n "$want" \
      '.counts[$f] | .cases == $n and .compared == $n and $n > 0' "$result"
  done
}
