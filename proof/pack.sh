#!/usr/bin/env bash
# Release proof pack: proof/pack.sh [tag] [--allow-missing]
#
# Builds proof/out/pack/proof-pack-<tag>.zip (tag default dev-<short sha>) from what the release
# jobs left in the working tree for the current commit:
#   proof/out/<sha>/                          mise run proof (run-<seed>.json, per scenario and seed
#                                             summary.json, logs, *.http.txt, failsafe XML, ...)
#   {core,app}/target/surefire-reports/       unit tests (mise run verify)
#   {adapters,app}/target/failsafe-reports/   integration tests (mise run verify)
#   core/target/long-property-reports/        mise run property:long
#   core/target/pit-reports/                  mise run mutation; build/mutation/check.sh is run
#                                             again here and its output packed
# plus index.md: verdicts, key numbers, commit and tool versions.
#
# Every input must be present and green, otherwise the pack fails and no zip is written.
# --allow-missing (local dry runs only) packs what is there, lists the gaps at the top of index.md
# and names the zip proof-pack-<tag>-incomplete.zip.
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT=$PWD

usage() {
  echo "usage: mise run proof:pack [tag] [--allow-missing]" >&2
  exit 2
}

tag=""
allow_missing=false
while (($#)); do
  case "$1" in
    --allow-missing)
      allow_missing=true
      shift
      ;;
    -*) usage ;;
    *)
      [[ -z "$tag" ]] || usage
      tag=$1
      shift
      ;;
  esac
done

SHA=$(git rev-parse HEAD)
tag=${tag:-dev-$(git rev-parse --short=12 HEAD)}
[[ "$tag" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*$ ]] || {
  echo "pack: tag '$tag' must match [A-Za-z0-9][A-Za-z0-9._-]*" >&2
  exit 2
}
DIRTY=false
[[ -z "$(git status --porcelain)" ]] || DIRTY=true

PACK_OUT=$ROOT/proof/out/pack
name=proof-pack-$tag
mkdir -p "$PACK_OUT"
# A failed pack must not leave an older zip of the same name looking current.
rm -f "$PACK_OUT/$name.zip" "$PACK_OUT/$name.zip.sha256" \
  "$PACK_OUT/$name-incomplete.zip" "$PACK_OUT/$name-incomplete.zip.sha256"

stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
dest=$stage/$name
mkdir -p "$dest"
body=$stage/body.md
: >"$body"

problems=()
problem() {
  problems+=("$1")
  echo "pack: $1" >&2
}
md() { printf '%s\n' "$@" >>"$body"; }

# suite_attr <file> <attribute>: an attribute of the root <testsuite> element of a JUnit XML report.
suite_attr() {
  awk -v a="$2" '
    /<testsuite[ >]/ {
      if (match($0, " " a "=\"[^\"]*\"")) { print substr($0, RSTART + length(a) + 3, RLENGTH - length(a) - 4) }
      exit
    }' "$1"
}

# sum_reports <dir>: "tests failures errors skipped files" summed over <dir>/TEST-*.xml.
sum_reports() {
  local f t=0 fl=0 e=0 s=0 n=0 v k
  for f in "$1"/TEST-*.xml; do
    [[ -f "$f" ]] || continue
    n=$((n + 1))
    for k in tests failures errors skipped; do
      v=$(suite_attr "$f" "$k")
      [[ "$v" =~ ^[0-9]+$ ]] || {
        echo "x"
        return
      }
      case $k in
        tests) t=$((t + v)) ;;
        failures) fl=$((fl + v)) ;;
        errors) e=$((e + v)) ;;
        skipped) s=$((s + v)) ;;
      esac
    done
  done
  echo "$t $fl $e $s $n"
}

# --- Proof scenarios ---------------------------------------------------------------------------
md "## Proof scenarios" "" \
  "\`mise run proof\` (proof/run.sh); each scenario writes \`summary.json\` in \`proof/<scenario>/<seed>/\`." ""
proof_dir=proof/out/$SHA
inventory=()
for f in proof/scenarios/*.sh; do
  [[ -f "$f" ]] && inventory+=("$(basename "$f" .sh)")
done
runs=()
for f in "$proof_dir"/run-*.json; do
  [[ -f "$f" ]] && runs+=("$f")
done
green=" "
images=""
if ((${#runs[@]} == 0)); then
  problem "no proof run for $SHA ($proof_dir/run-*.json); run mise run proof"
else
  mkdir -p "$dest/proof"
  cp -R "$proof_dir"/. "$dest/proof/"
  find "$dest/proof" -name '.*' -type f -delete
  md "| Scenario | Seed | Verdict | Assertions passed | Output |" "|---|---|---|---|---|"
  for run in "${runs[@]}"; do
    seed=$(jq -r '.seed' "$run")
    jq -e '.pass == true' "$run" >/dev/null || problem "proof run $(basename "$run") is red"
    while IFS= read -r scenario; do
      summary=$proof_dir/$scenario/$seed/summary.json
      if [[ ! -f "$summary" ]]; then
        problem "no summary.json for scenario $scenario seed $seed ($summary)"
        md "| $scenario | $seed | MISSING | | |"
        continue
      fi
      row=$(jq -r --arg sha "$SHA" --arg s "$scenario" --argjson seed "$seed" '
        ([.assertions[]? | select(.source == "scenario")]) as $own
        | (if .completed == true and .pass == true and .sha == $sha and .scenario == $s
              and .seed == $seed and ($own | length) > 0 then "GREEN" else "RED" end)
          + "\t\([$own[] | select(.pass == true)] | length)/\($own | length)"' "$summary" 2>/dev/null) ||
        row=$'RED\tunreadable'
      verdict=${row%%$'\t'*}
      md "| $scenario | $seed | $verdict | ${row#*$'\t'} | \`proof/$scenario/$seed/\` |"
      if [[ $verdict == GREEN ]]; then
        green+="$scenario "
      else
        problem "scenario $scenario seed $seed is red ($summary)"
      fi
      images+=$(jq -r '.imageDigests // {} | to_entries[] | "\(.key)=\(.value)"' "$summary" 2>/dev/null || true)$'\n'
    done < <(jq -r '.results[].scenario' "$run")
  done
  for s in "${inventory[@]}"; do
    [[ "$green" == *" $s "* ]] || problem "scenario $s has no green run for $SHA"
  done
fi
md ""

# --- Unit and integration tests -----------------------------------------------------------------
md "## Tests" "" "JUnit XML from \`mise run verify\` (Surefire: unit, property and architecture tests; Failsafe: integration tests on Testcontainers PostGIS)." "" \
  "| Module | Plugin | Report files | Tests | Failures | Errors | Skipped |" "|---|---|---|---|---|---|---|"
for spec in core:surefire app:surefire adapters:failsafe app:failsafe; do
  module=${spec%%:*}
  kind=${spec#*:}
  dir=$module/target/$kind-reports
  read -r t fl e s n <<<"$(sum_reports "$dir")"
  if [[ "$t" == x ]]; then
    problem "unreadable report in $dir"
    md "| $module | $kind | unreadable | | | | |"
  elif ((n == 0)); then
    problem "no $kind reports in $dir; run mise run verify"
    md "| $module | $kind | MISSING | | | | |"
  else
    mkdir -p "$dest/reports/$module/$kind-reports"
    cp "$dir"/TEST-*.xml "$dest/reports/$module/$kind-reports/"
    md "| $module | $kind | $n | $t | $fl | $e | $s |"
    ((t > 0 && fl == 0 && e == 0)) || problem "$dir: tests=$t failures=$fl errors=$e"
  fi
done
md ""

# --- Long property run -------------------------------------------------------------------------
md "## Long property run" ""
dir=core/target/long-property-reports
read -r t fl e s n <<<"$(sum_reports "$dir")"
if [[ "$t" == x || "$n" == 0 ]]; then
  problem "no long property reports in $dir; run mise run property:long"
  md "MISSING"
else
  mkdir -p "$dest/reports/core/long-property-reports"
  cp "$dir"/TEST-*.xml "$dest/reports/core/long-property-reports/"
  cases=$(grep -ho 'cases per seed = [0-9]* ([A-Z_a-z]*), [0-9]* seeds' "$dir"/TEST-*.xml | sort -u || true)
  if [[ $(grep -c . <<<"$cases") -ne 1 ]]; then
    problem "$dir does not state one effective case count (found: ${cases:-none})"
  fi
  md "Core property tests (\`mise run property:long\`): $cases; $n classes, $t tests, $fl failures, $e errors, $s skipped. Reports in \`reports/core/long-property-reports/\`."
  ((t > 0 && fl == 0 && e == 0)) || problem "$dir: tests=$t failures=$fl errors=$e"
fi
md ""

# --- Mutation testing --------------------------------------------------------------------------
md "## Mutation testing" ""
pit=core/target/pit-reports
if [[ ! -s "$pit/mutations.xml" || ! -f "$pit/index.html" ]]; then
  problem "no PIT report in $pit (mutations.xml and index.html); run mise run mutation"
  md "MISSING"
else
  mkdir -p "$dest/mutation"
  cp -R "$pit" "$dest/mutation/pit-reports"
  cp build/mutation/mutation-thresholds.json "$dest/mutation/"
  check_exit=0
  build/mutation/check.sh >"$dest/mutation/check.txt" 2>&1 || check_exit=$?
  ((check_exit == 0)) || problem "mutation gate failed (build/mutation/check.sh exit $check_exit, see mutation/check.txt)"
  line=$(grep -h '^mutation: generated ' "$dest/mutation/check.txt" || echo "no summary line")
  md "PIT on core geometry (\`mise run mutation\`, ADR-013), gate \`build/mutation/check.sh\` exit $check_exit:" "" \
    "    ${line#mutation: }" "" \
    "HTML report \`mutation/pit-reports/index.html\`, raw \`mutation/pit-reports/mutations.xml\`, gate output \`mutation/check.txt\`, thresholds \`mutation/mutation-thresholds.json\`."
fi
md ""

# --- Versions ----------------------------------------------------------------------------------
java_runtime=$(java -version 2>&1 | head -n 1 || true)
pom_image=$(sed -n 's:.*<postgis.image>\(.*\)</postgis.image>.*:\1:p' pom.xml | head -n 1)
md "## Versions" "" \
  "- Java: ${java_runtime:-not on PATH} (mise.toml: $(sed -n 's/^java = "\(.*\)"/\1/p' mise.toml))" \
  "- Maven: $(sed -n 's:.*apache-maven/\([^/]*\)/.*:\1:p' .mvn/wrapper/maven-wrapper.properties) (wrapper)" \
  "- PostGIS image (pom.xml): \`${pom_image:-not found}\`" \
  "- PIT: $(grep -A1 '<artifactId>pitest-maven</artifactId>' build/gates/pom.xml | sed -n 's:.*<version>\(.*\)</version>.*:\1:p')"
while IFS= read -r ref; do
  [[ -n "$ref" ]] || continue
  md "- Image used by the proof run: \`$ref\`"
  [[ "${ref#*=}" == "$pom_image" ]] || problem "proof run used image ${ref#*=}, pom.xml pins $pom_image"
done < <(printf '%s' "$images" | sort -u)
md ""

# --- index.md ----------------------------------------------------------------------------------
verdict=PASS
((${#problems[@]} == 0)) || verdict=INCOMPLETE
{
  echo "# Proof pack $tag"
  echo
  echo "parcel-service at commit \`$SHA\`$([[ $DIRTY == true ]] && echo ' (working tree had uncommitted changes)'), packed $(date -u +%Y-%m-%dT%H:%M:%SZ)."
  echo
  if [[ $verdict == PASS ]]; then
    echo "Verdict: **PASS**. Every input below is present and green."
  else
    echo "Verdict: **INCOMPLETE** (local dry run, \`--allow-missing\`). Not a release pack:"
    echo
    printf -- '- %s\n' "${problems[@]}"
  fi
  echo
  cat "$body"
  echo "## Reproduce"
  echo
  echo "\`mise run verify\`, \`mise run proof --seed <seed>\`, \`mise run property:long\`, \`mise run mutation\`, then \`mise run proof:pack <tag>\`. See docs/proof.md."
} >"$dest/index.md"

if [[ $verdict != PASS && $allow_missing != true ]]; then
  echo "pack: FAIL ${#problems[@]} problem(s); no zip written" >&2
  exit 1
fi
[[ $verdict == PASS ]] || name=$name-incomplete
if [[ $verdict != PASS ]]; then
  mv "$dest" "$stage/$name"
  dest=$stage/$name
fi
(cd "$stage" && zip -q -r -X "$name.zip" "$name")
mv "$stage/$name.zip" "$PACK_OUT/$name.zip"
(cd "$PACK_OUT" && sha256sum "$name.zip" >"$name.zip.sha256")
echo "pack: $verdict $PACK_OUT/$name.zip ($(find "$dest" -type f | wc -l) files, $(du -h "$PACK_OUT/$name.zip" | cut -f1))"
