#!/usr/bin/env bash
# Mutation gate (docs/decisions.md, ADR-013). Reads PIT's mutations.xml and fails when
#   - a critical mutant from the thresholds file was not killed (survived, no coverage, timed out,
#     error), or was not generated at all (a refactor must not drop it silently), or
#   - the kill ratio (detected / generated) is below the floor.
# A critical entry names class, method and mutator, plus an anchor: a fixed string that occurs on
# exactly one line of the class's source file. The anchor gives the line, so reformatting elsewhere
# in the file does not break the entry. Every matching mutant on that line must be KILLED.
#
# Usage: check.sh [thresholds.json] [mutations.xml] [source root]
set -euo pipefail
cd "$(dirname "$0")/../.."

thresholds=${1:-build/mutation/mutation-thresholds.json}
report=${2:-core/target/pit-reports/mutations.xml}
src_root=${3:-core/src/main/java}

fail() {
  echo "mutation: $*" >&2
  status=1
}
status=0

[[ -f "$thresholds" ]] || {
  echo "mutation: no thresholds file $thresholds" >&2
  exit 1
}
[[ -s "$report" ]] || {
  echo "mutation: no PIT report $report (run the mutation profile first)" >&2
  exit 1
}

# One JSON object per <mutation> element. PIT writes one element per line; anything that does not
# parse into the expected fields makes the whole check fail instead of being skipped.
mutations=$(
  awk '
    function field(tag,    re, s) {
      re = "<" tag ">[^<]*</" tag ">"
      if (!match($0, re)) { return "\001" }
      s = substr($0, RSTART + length(tag) + 2, RLENGTH - 2 * length(tag) - 5)
      return s
    }
    function attr(name,    re) {
      re = name "=.[A-Za-z_]+."
      if (!match($0, re)) { return "\001" }
      return substr($0, RSTART + length(name) + 2, RLENGTH - length(name) - 3)
    }
    /<mutation[ >]/ {
      printf "%s\t%s\t%s\t%s\t%s\t%s\t%s\n", attr("status"), attr("detected"), field("mutatedClass"),
        field("mutatedMethod"), field("lineNumber"), field("mutator"), field("description")
    }
  ' "$report" |
    jq -R -s -c '
      split("\n") | map(select(length > 0) | split("\t")) | map({
        status: .[0], detected: .[1], class: .[2], method: (.[3] | gsub("&lt;"; "<") | gsub("&gt;"; ">")),
        line: (.[4] | tonumber? // null), mutator: (.[5] | split(".") | last), description: .[6]
      })'
)

total=$(jq 'length' <<<"$mutations")
broken=$(jq '[.[] | select(.line == null or (to_entries | any(.value == "\u0001")))] | length' <<<"$mutations")
if ((total == 0)); then
  echo "mutation: $report holds no mutations" >&2
  exit 1
fi
if ((broken > 0)); then
  fail "$broken mutation record(s) in $report could not be read"
fi

# Critical mutants.
count=$(jq '.critical | length' "$thresholds")
if ((count == 0)); then
  fail "$thresholds lists no critical mutants"
fi
killed_critical=0
for ((i = 0; i < count; i++)); do
  entry=$(jq -c ".critical[$i]" "$thresholds")
  id=$(jq -r '.id' <<<"$entry")
  class=$(jq -r '.class' <<<"$entry")
  method=$(jq -r '.method' <<<"$entry")
  mutator=$(jq -r '.mutator' <<<"$entry")
  anchor=$(jq -r '.anchor' <<<"$entry")
  file="$src_root/${class//.//}.java"
  if [[ ! -f "$file" ]]; then
    fail "critical $id: source $file not found"
    continue
  fi
  lines=$(grep -nF -- "$anchor" "$file" | cut -d: -f1 || true)
  if [[ -z "$lines" ]]; then
    fail "critical $id: anchor '$anchor' not in $file"
    continue
  fi
  if [[ $(wc -l <<<"$lines") -ne 1 ]]; then
    fail "critical $id: anchor '$anchor' is on more than one line of $file ($(paste -sd, <<<"$lines"))"
    continue
  fi
  matches=$(jq -c --arg c "$class" --arg m "$method" --arg mu "$mutator" --argjson l "$lines" \
    '[.[] | select(.class == $c and .method == $m and .mutator == $mu and .line == $l)]' <<<"$mutations")
  n=$(jq 'length' <<<"$matches")
  if ((n == 0)); then
    fail "critical $id: no $mutator mutant in $class.$method at line $lines (not generated)"
    continue
  fi
  alive=$(jq -r '.[] | select(.status != "KILLED") | "\(.status): \(.description)"' <<<"$matches")
  if [[ -n "$alive" ]]; then
    while IFS= read -r a; do
      fail "critical $id: $class.$method line $lines $a"
    done <<<"$alive"
    continue
  fi
  killed_critical=$((killed_critical + 1))
done

# Kill ratio, in whole percent: detected * 100 >= floor * total.
floor=$(jq -e '.killRatioFloorPercent | numbers' "$thresholds") || {
  echo "mutation: $thresholds has no numeric killRatioFloorPercent" >&2
  exit 1
}
detected=$(jq '[.[] | select(.detected == "true")] | length' <<<"$mutations")
survived=$(jq '[.[] | select(.status == "SURVIVED")] | length' <<<"$mutations")
no_coverage=$(jq '[.[] | select(.status == "NO_COVERAGE")] | length' <<<"$mutations")
ratio=$(awk -v d="$detected" -v t="$total" 'BEGIN { printf "%.2f", 100 * d / t }')
if ((detected * 100 < floor * total)); then
  fail "kill ratio $ratio% ($detected/$total) is below the floor $floor%"
fi

echo "mutation: generated $total, detected $detected ($ratio%, floor $floor%), survived $survived, no coverage $no_coverage; critical $killed_critical/$count killed"
exit "$status"
