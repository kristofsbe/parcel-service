#!/usr/bin/env bash
# Tests the gate-guard decision (gated.jq + check.sh) against sample pulls/{n}/files responses in
# cases.json, plus the label and file-count rules. Runs in verify; the workflow itself only runs
# from the base branch, so a change to this logic takes effect after merge.
set -euo pipefail
cd "$(dirname "$0")"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
failures=0
count=$(jq 'length' cases.json)

for ((i = 0; i < count; i++)); do
  name=$(jq -r ".[$i].name" cases.json)
  expect=$(jq -r ".[$i].expect" cases.json)
  jq ".[$i].files" cases.json >"$work/files.json"
  n=$(jq 'length' "$work/files.json")
  rc=0
  ./check.sh "$work/files.json" "$n" '[]' >"$work/out" 2>&1 || rc=$?
  got=clean
  ((rc == 0)) || got=gated
  if [[ "$got" != "$expect" ]]; then
    echo "gate-guard test: FAIL '$name': expected $expect, got $got" >&2
    sed 's/^/    | /' "$work/out" >&2
    failures=$((failures + 1))
  fi
  # A gated change passes with the label.
  if [[ "$expect" == gated ]] && ! ./check.sh "$work/files.json" "$n" '["gate-change"]' >/dev/null 2>&1; then
    echo "gate-guard test: FAIL '$name': not allowed with the gate-change label" >&2
    failures=$((failures + 1))
  fi
done

# Fewer files listed than the PR reports: fail closed, even for clean files.
jq '.[0].files' cases.json >"$work/files.json"
if ./check.sh "$work/files.json" 3001 '["gate-change"]' >/dev/null 2>&1; then
  echo "gate-guard test: FAIL truncated file list was accepted" >&2
  failures=$((failures + 1))
fi

if ((failures > 0)); then
  echo "gate-guard test: $failures failure(s)" >&2
  exit 1
fi
echo "gate-guard test: $count cases passed"
