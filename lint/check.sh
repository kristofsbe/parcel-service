#!/usr/bin/env bash
# Corrections ledger gate. Fails when a rule has no failing fixture, a canary is not flagged,
# a suppression comment appears, or the source tree breaks a rule.
set -euo pipefail
cd "$(dirname "$0")/.."

status=0
fail() {
  echo "lint: $*" >&2
  status=1
}

# java_files / sql_files: every tracked file of that type (plus untracked, not ignored ones), lint
# fixtures excluded. Tracked files are always listed, so an ignore file cannot hide them.
source_files() {
  local f
  while IFS= read -r -d '' f; do
    if [[ -f "$f" ]]; then printf '%s\n' "$f"; fi
  done < <(git ls-files -z --cached --others --exclude-standard -- "$1" ':!:lint/fixtures/**')
}

# sg_scan <sgconfig> <file...>: ast-grep scan of exactly these files, JSON findings on stdout.
# Paths are passed explicitly because ast-grep's own walk skips files named in .gitignore or .ignore.
sg_scan() {
  local config=$1
  shift
  ast-grep scan --config "$config" --json=compact "$@" 2>/dev/null || true
}

# suppressions <file...>: files with an ast-grep-ignore comment, which would silence a rule.
suppressions() {
  grep -lE '(//|/\*).*ast-grep-ignore' -- "$@" || true
}

# 1. Every ast-grep rule has a test file with at least one invalid (must-flag) case.
for rule in lint/rules/*.yml; do
  id=$(sed -n 's/^id: *//p' "$rule")
  test_file="lint/rule-tests/${id}-test.yml"
  if [[ ! -f "$test_file" ]]; then
    fail "$rule has no $test_file"
    continue
  fi
  invalid=$(awk '/^invalid:/ {f = 1; next} /^[a-z]/ {f = 0} f && /^  - / {n++} END {print n + 0}' "$test_file")
  if [[ "$invalid" -lt 1 ]]; then
    fail "$test_file has no invalid case"
  fi
done

# 2. The rule tests: invalid cases must be flagged, valid cases must pass.
ast-grep test --skip-snapshot-tests || status=1

# 3. Canary for rule 004 and its files glob, in a scratch copy of the config: every fixture except
# Allowed.java is flagged under core/src/main, none is flagged under adapters/ or core/src/test,
# and an .ignore / .gitignore entry does not hide a file from the scan.
canary_dir=$(mktemp -d)
trap 'rm -rf "$canary_dir"' EXIT
mkdir -p "$canary_dir/lint"
cp sgconfig.yml "$canary_dir/"
cp -r lint/rules lint/rule-tests "$canary_dir/lint/"
in_core=core/src/main/java/be/kristofs/parcels/core/canary
outside=(adapters/src/main/java/be/kristofs/parcels/adapters/canary core/src/test/java/be/kristofs/parcels/core/canary)
for dir in "$in_core" "${outside[@]}"; do
  mkdir -p "$canary_dir/$dir"
  cp lint/fixtures/004-core-allowlist/*.java "$canary_dir/$dir/"
done
printf '*\n' >"$canary_dir/.ignore"
printf '*\n' >"$canary_dir/.gitignore"
mapfile -t canary_files < <(find "$canary_dir/core" "$canary_dir/adapters" -name '*.java' | sort)
flagged=$(sg_scan "$canary_dir/sgconfig.yml" "${canary_files[@]}" |
  jq -r --arg root "$canary_dir/" '.[] | select(.ruleId == "004-core-allowlist") | .file | ltrimstr($root)' | sort -u)
fixtures=0
for fixture in lint/fixtures/004-core-allowlist/*.java; do
  name=$(basename "$fixture")
  fixtures=$((fixtures + 1))
  hit=$(grep -cxF "$in_core/$name" <<<"$flagged" || true)
  if [[ "$name" == Allowed.java && "$hit" -ne 0 ]]; then
    fail "canary: rule 004 flags the known-good $fixture"
  elif [[ "$name" != Allowed.java && "$hit" -eq 0 ]]; then
    fail "canary: rule 004 does not flag $fixture under core/src/main"
  fi
  for dir in "${outside[@]}"; do
    if grep -qxF "$dir/$name" <<<"$flagged"; then
      fail "canary: rule 004 flags $dir/$name, outside its files glob"
    fi
  done
done
if ((fixtures < 2)); then
  fail "canary: lint/fixtures/004-core-allowlist needs Allowed.java and at least one bad fixture"
fi

# 4. No suppression comments: a rule is fixed or changed through a gate-change PR, not silenced.
if [[ -z "$(suppressions lint/fixtures/005-suppression.java)" ]]; then
  fail "canary: lint/fixtures/005-suppression.java is not flagged"
fi
mapfile -t java_files < <(source_files '*.java')
if ((${#java_files[@]} == 0)); then
  fail "no Java files found; refusing to pass an empty scan"
else
  found=$(suppressions "${java_files[@]}")
  if [[ -n "$found" ]]; then
    printf '%s\n' "$found" >&2
    fail "ast-grep-ignore comments are not allowed; fix the code or change the rule (gate-change)"
  fi
fi

# 5. The source tree: every tracked Java file, passed explicitly.
if ((${#java_files[@]})); then
  ast-grep scan "${java_files[@]}" || status=1
fi

# 6. SQL has no ast-grep grammar here: the same ST_Overlaps ban as rule 003, by regex.
sql_ban='st_overlaps'
if ! grep -qi "$sql_ban" lint/fixtures/003-st-overlaps.sql; then
  fail "SQL canary lint/fixtures/003-st-overlaps.sql is not flagged"
fi
mapfile -t sql_files < <(source_files '*.sql')
if ((${#sql_files[@]})) && grep -Hni "$sql_ban" "${sql_files[@]}"; then
  fail "003-no-st-overlaps - use ST_Intersects(a, b) AND NOT ST_Touches(a, b)"
fi

# 7. Every pom inherits the gates: the root pom's parent is build/gates/pom.xml and every module's
# parent is the root pom. gate-guard lets dependency lines (groupId, artifactId, version) through
# without the label, so a swapped <parent> is caught here.
pom_parent() {
  local text block g a r
  text=$(sed -E 's/<!--[^<>]*-->//g' "$1")
  if grep -q '<!--' <<<"$text"; then
    echo "unsupported multi-line or nested XML comment"
    return
  fi
  if [[ $(grep -o '<parent>' <<<"$text" | wc -l) -ne 1 ]]; then
    echo "not exactly one <parent>"
    return
  fi
  block=$(sed -n '/<parent>/,/<\/parent>/p' <<<"$text" | tr -d '[:space:]')
  g=$(sed -nE 's#.*<groupId>([^<]*)</groupId>.*#\1#p' <<<"$block")
  a=$(sed -nE 's#.*<artifactId>([^<]*)</artifactId>.*#\1#p' <<<"$block")
  r=$(sed -nE 's#.*<relativePath>([^<]*)</relativePath>.*#\1#p' <<<"$block")
  echo "$g:$a:$r"
}
root_parent="be.kristofs.parcels:parcel-service-gates:build/gates/pom.xml"
module_parent="be.kristofs.parcels:parcel-service-parent:"
if [[ "$(pom_parent lint/fixtures/006-pom-parent.xml)" == "$module_parent" ]]; then
  fail "canary: lint/fixtures/006-pom-parent.xml is not flagged"
fi
got=$(pom_parent pom.xml)
[[ "$got" == "$root_parent" ]] || fail "pom.xml: parent must be $root_parent, found '$got'"
mapfile -t module_poms < <(source_files '*pom.xml' | grep -Ev '^(pom\.xml|build/.*)$' || true)
for pom in "${module_poms[@]}"; do
  got=$(pom_parent "$pom")
  [[ "$got" == "$module_parent" ]] || fail "$pom: parent must be $module_parent, found '$got'"
done

# 8. Pinned parcel-editor fixtures: hashes and committed tree match the release.
lint/fixtures-pin.sh || status=1

exit "$status"
