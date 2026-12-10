#!/usr/bin/env bash
# Corrections ledger gate. Fails when a rule has no failing fixture, a fixture is not
# flagged, or the source tree breaks a rule.
set -euo pipefail
cd "$(dirname "$0")/.."

status=0

# 1. Every ast-grep rule has a test file with at least one invalid (must-flag) case.
for rule in lint/rules/*.yml; do
  id=$(sed -n 's/^id: *//p' "$rule")
  test_file="lint/rule-tests/${id}-test.yml"
  if [[ ! -f "$test_file" ]]; then
    echo "lint: $rule has no $test_file" >&2
    status=1
    continue
  fi
  invalid=$(awk '/^invalid:/ {f = 1; next} /^[a-z]/ {f = 0} f && /^  - / {n++} END {print n + 0}' "$test_file")
  if [[ "$invalid" -lt 1 ]]; then
    echo "lint: $test_file has no invalid case" >&2
    status=1
  fi
done

# 2. The fixtures: invalid cases must be flagged, valid cases must pass.
ast-grep test --skip-snapshot-tests || status=1

# 3. The source tree.
ast-grep scan || status=1

# 4. SQL has no ast-grep grammar here: the same ST_Overlaps ban as rule 003, by regex.
sql_ban='st_overlaps'
if ! grep -qi "$sql_ban" lint/fixtures/003-st-overlaps.sql; then
  echo "lint: SQL canary lint/fixtures/003-st-overlaps.sql is not flagged" >&2
  status=1
fi
mapfile -t sql_files < <(git ls-files --cached --others --exclude-standard -- '*.sql' ':!:lint/fixtures/*')
if ((${#sql_files[@]})) && grep -Hni "$sql_ban" "${sql_files[@]}"; then
  echo "lint: 003-no-st-overlaps - use ST_Intersects(a, b) AND NOT ST_Touches(a, b)" >&2
  status=1
fi

exit "$status"
