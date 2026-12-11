#!/usr/bin/env bash
# Self-test for the proof pack (proof/pack.sh): runs the real script and the real mutation gate in a
# scratch git repo with fake inputs (proof run, JUnit XML, long property run, PIT report from
# build/mutation/fixtures/) and checks that a complete set gives a zip with index.md, and that every
# missing or red input fails the pack without writing a zip.
set -euo pipefail
cd "$(dirname "$0")/../.."
MUTATION_FIXTURES=$PWD/build/mutation/fixtures

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
repo=$work/repo
log=$work/pack.log
mkdir -p "$repo/proof/scenarios" "$repo/build/mutation" "$repo/build/gates" "$repo/.mvn/wrapper" \
  "$repo/core/src/main/java"
cp proof/pack.sh "$repo/proof/"
cp build/mutation/check.sh "$repo/build/mutation/"
cp "$MUTATION_FIXTURES/thresholds.json" "$repo/build/mutation/mutation-thresholds.json"
cp -R "$MUTATION_FIXTURES/src/." "$repo/core/src/main/java/"
: >"$repo/proof/scenarios/alpha.sh"
: >"$repo/proof/scenarios/beta.sh"
image=postgis/postgis@sha256:0000000000000000000000000000000000000000000000000000000000000000
printf '<project>\n  <properties>\n    <postgis.image>%s</postgis.image>\n  </properties>\n</project>\n' \
  "$image" >"$repo/pom.xml"
printf '<artifactId>pitest-maven</artifactId>\n<version>9.9.9</version>\n' >"$repo/build/gates/pom.xml"
printf '[tools]\njava = "temurin-0.0.0"\n' >"$repo/mise.toml"
echo 'distributionUrl=https://repo.example.invalid/maven2/org/apache/maven/apache-maven/9.9.9/apache-maven-9.9.9-bin.zip' \
  >"$repo/.mvn/wrapper/maven-wrapper.properties"
printf 'proof/out/\ntarget/\n' >"$repo/.gitignore"
git -C "$repo" init -q
git -C "$repo" add -A
git -C "$repo" -c user.name=selftest -c user.email=selftest@example.invalid \
  -c commit.gpgsign=false -c core.hooksPath=/dev/null commit -q -m selftest
sha=$(git -C "$repo" rev-parse HEAD)
proof_out=$repo/proof/out/$sha
zip_ok=$repo/proof/out/pack/proof-pack-v9.zip

# junit <file> <tests> <failures> [system-out]: a minimal JUnit XML report.
junit() {
  mkdir -p "$(dirname "$1")"
  printf '<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="t" time="0.1" tests="%s" errors="0" skipped="0" failures="%s">\n<testcase name="a"/>\n<system-out><![CDATA[%s]]></system-out>\n</testsuite>\n' \
    "$2" "$3" "${4:-}" >"$1"
}

# summary <scenario> [pass]: a completed summary.json for seed 1 of this commit.
summary() {
  mkdir -p "$proof_out/$1/1"
  jq -n --arg sha "$sha" --arg s "$1" --arg image "$image" --argjson pass "${2:-true}" \
    '{sha: $sha, scenario: $s, seed: 1, completed: true, pass: $pass, imageDigests: {postgis: $image},
      assertions: [{name: "one", pass: true, source: "scenario"}, {name: "two", pass: $pass, source: "scenario"}]}' \
    >"$proof_out/$1/1/summary.json"
  echo "proof log of $1" >"$proof_out/$1/1/assertions.log"
}

# complete: every input present and green.
complete() {
  rm -rf "$repo/proof/out" "$repo/core/target" "$repo/app/target" "$repo/adapters/target"
  summary alpha
  summary beta
  jq -n --arg sha "$sha" '{sha: $sha, seed: 1, pass: true,
    results: [{scenario: "alpha", green: true}, {scenario: "beta", green: true}]}' >"$proof_out/run-1.json"
  junit "$repo/core/target/surefire-reports/TEST-core.xml" 5 0
  junit "$repo/app/target/surefire-reports/TEST-app.xml" 3 0
  junit "$repo/adapters/target/failsafe-reports/TEST-adapters.xml" 2 0
  junit "$repo/app/target/failsafe-reports/TEST-app.xml" 4 0
  junit "$repo/core/target/long-property-reports/TEST-prop.xml" 5 0 \
    'property tests: cases per seed = 100000 (PROPERTY_CASES_PER_SEED), 5 seeds'
  mkdir -p "$repo/core/target/pit-reports"
  cp "$MUTATION_FIXTURES/pass.xml" "$repo/core/target/pit-reports/mutations.xml"
  echo '<html></html>' >"$repo/core/target/pit-reports/index.html"
}

failures=0
cases=0
pass() {
  cases=$((cases + 1))
  echo "pack test: ok   $1"
}
fail() {
  cases=$((cases + 1))
  failures=$((failures + 1))
  echo "pack test: FAIL $1 - $2" >&2
  sed 's/^/    | /' "$log" >&2
}

pack() {
  rc=0
  "$repo/proof/pack.sh" "$@" >"$log" 2>&1 || rc=$?
}

# expect_fail <case> <message>: exit 1, the message in the output and no zip for tag v9.
expect_fail() {
  pack v9
  if ((rc == 1)) && grep -qF -- "$2" "$log" && [[ ! -e "$zip_ok" ]]; then
    pass "$1"
  else
    fail "$1" "expected exit 1, no zip and '$2'; got exit $rc"
  fi
}

complete
pack v9
index=$work/index.md
listing=$work/listing.txt
unzip -p "$zip_ok" proof-pack-v9/index.md >"$index" 2>/dev/null || : >"$index"
unzip -Z1 "$zip_ok" >"$listing" 2>/dev/null || : >"$listing"
missing_entries=""
for entry in index.md proof/run-1.json proof/alpha/1/summary.json proof/beta/1/assertions.log \
  reports/core/surefire-reports/TEST-core.xml reports/app/failsafe-reports/TEST-app.xml \
  reports/adapters/failsafe-reports/TEST-adapters.xml reports/core/long-property-reports/TEST-prop.xml \
  mutation/pit-reports/mutations.xml mutation/pit-reports/index.html mutation/check.txt \
  mutation/mutation-thresholds.json; do
  grep -qx "proof-pack-v9/$entry" "$listing" || missing_entries+=" $entry"
done
if ((rc == 0)) && [[ -z "$missing_entries" ]] && (cd "$repo/proof/out/pack" && sha256sum -c --quiet proof-pack-v9.zip.sha256); then
  pass "complete inputs give a zip with every artifact and a checksum"
else
  fail "complete inputs give a zip with every artifact and a checksum" "exit $rc, missing:${missing_entries:- none}"
fi
index_missing=""
for text in "Verdict: **PASS**" "commit \`$sha\`" "| alpha | 1 | GREEN | 2/2 |" "| core | surefire | 1 | 5 | 0 | 0 | 0 |" \
  "| app | failsafe | 1 | 4 | 0 | 0 | 0 |" "cases per seed = 100000 (PROPERTY_CASES_PER_SEED), 5 seeds" \
  "critical 2/2 killed" "check.sh\` exit 0" "PostGIS image (pom.xml): \`$image\`" "PIT: 9.9.9" "Maven: 9.9.9"; do
  grep -qF -- "$text" "$index" || index_missing+=" [$text]"
done
if [[ -z "$index_missing" ]]; then
  pass "index.md holds verdicts, counts, commit and versions"
else
  fail "index.md holds verdicts, counts, commit and versions" "missing:$index_missing"
fi

complete
rm "$proof_out/beta/1/summary.json"
expect_fail "missing summary.json fails (and removes the earlier zip)" "no summary.json for scenario beta seed 1"

complete
summary beta false
expect_fail "red scenario summary fails" "scenario beta seed 1 is red"

complete
jq '.pass = false' "$proof_out/run-1.json" >"$work/run.json" && mv "$work/run.json" "$proof_out/run-1.json"
expect_fail "red proof run fails" "proof run run-1.json is red"

complete
jq '.results |= map(select(.scenario == "alpha"))' "$proof_out/run-1.json" >"$work/run.json" &&
  mv "$work/run.json" "$proof_out/run-1.json"
rm -r "$proof_out/beta"
expect_fail "scenario without a run fails" "scenario beta has no green run for $sha"

complete
rm "$proof_out/run-1.json"
expect_fail "no proof run fails" "no proof run for $sha"

complete
jq '.sha = "0000"' "$proof_out/alpha/1/summary.json" >"$work/s.json" && mv "$work/s.json" "$proof_out/alpha/1/summary.json"
expect_fail "summary of another commit fails" "scenario alpha seed 1 is red"

complete
rm -r "$repo/adapters/target/failsafe-reports"
expect_fail "missing failsafe reports fail" "no failsafe reports in adapters/target/failsafe-reports"

complete
junit "$repo/app/target/surefire-reports/TEST-app.xml" 3 1
expect_fail "failing unit test fails" "app/target/surefire-reports: tests=3 failures=1 errors=0"

complete
rm -r "$repo/core/target/long-property-reports"
expect_fail "missing long property run fails" "no long property reports in core/target/long-property-reports"

complete
junit "$repo/core/target/long-property-reports/TEST-prop.xml" 5 0 'no count printed'
expect_fail "long property run without an effective count fails" "does not state one effective case count"

complete
rm "$repo/core/target/pit-reports/mutations.xml"
expect_fail "missing PIT report fails" "no PIT report in core/target/pit-reports"

complete
cp "$MUTATION_FIXTURES/survived.xml" "$repo/core/target/pit-reports/mutations.xml"
expect_fail "surviving critical mutant fails" "mutation gate failed (build/mutation/check.sh exit 1"

complete
sed -i "s/0000000000000000000000000000000000000000000000000000000000000000/$(printf '1%.0s' {1..64})/" "$repo/pom.xml"
expect_fail "proof run on another image than the pin fails" "proof run used image $image, pom.xml pins"
git -C "$repo" checkout -q pom.xml

complete
rm -r "$repo/core/target/pit-reports"
pack v9 --allow-missing
incomplete=$repo/proof/out/pack/proof-pack-v9-incomplete.zip
if ((rc == 0)) && [[ -f "$incomplete" && ! -e "$zip_ok" ]] &&
  unzip -p "$incomplete" proof-pack-v9-incomplete/index.md | grep -qF "Verdict: **INCOMPLETE**"; then
  pass "--allow-missing packs a dry run named -incomplete"
else
  fail "--allow-missing packs a dry run named -incomplete" "exit $rc"
fi

complete
pack 'v9/../x'
if ((rc == 2)); then pass "tag with a slash is rejected"; else fail "tag with a slash is rejected" "exit $rc"; fi

complete
pack
if ((rc == 0)) && [[ -f "$repo/proof/out/pack/proof-pack-dev-${sha:0:12}.zip" ]]; then
  pass "default tag is dev-<short sha>"
else
  fail "default tag is dev-<short sha>" "exit $rc"
fi

if ((failures > 0)); then
  echo "pack test: $failures of $cases cases failed" >&2
  exit 1
fi
echo "pack test: all $cases cases passed"
