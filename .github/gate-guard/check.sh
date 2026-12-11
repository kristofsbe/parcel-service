#!/usr/bin/env bash
# gate-guard decision: check.sh <files.json> <changed-files> <labels.json>
#   files.json     the array from GET /repos/{owner}/{repo}/pulls/{n}/files, all pages merged
#   changed-files  pull_request.changed_files from the event (fail closed if fewer are listed)
#   labels.json    JSON array of label names on the PR
# Exits 0 when no gate changed or the gate-change label is present, 1 otherwise.
set -euo pipefail
files_json=$1
expected=$2
labels=$3

listed=$(jq 'length' "$files_json")
if ((listed < expected)); then
  echo "::error::listed $listed of $expected changed files (API limit); failing closed"
  exit 1
fi

hits=$(jq -r -f "$(dirname "$0")/gated.jq" "$files_json")
if [[ -z "$hits" ]]; then
  echo "No gated paths changed."
  exit 0
fi
echo "Gated changes:"
printf '%s\n' "$hits" | sed 's/^/  /'
if jq -e 'index("gate-change") != null' <<<"$labels" >/dev/null; then
  echo "Label gate-change present: allowed, needs orchestrator review."
  exit 0
fi
echo "::error::this PR changes gates; add the gate-change label with a reason in the PR body"
exit 1
