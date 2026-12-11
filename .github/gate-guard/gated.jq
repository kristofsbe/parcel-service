# Input: the array from GET /repos/{owner}/{repo}/pulls/{n}/files (all pages merged).
# Output: one line per gated change, "<path>: <why>". No output: the PR touches no gate.
# Both the new and the previous name of a renamed file are checked.

# Files that implement or configure a gate (see docs/decisions.md, ADR-006).
def gated_path:
  test("^(\\.github|lint|proof|build|\\.mvn)/")
  or test("^(sgconfig\\.yml|mise\\.toml|mvnw|mvnw\\.cmd|core/pom\\.xml)$")
  or test("^app/src/test/java/be/kristofs/parcels/architecture/")
  or test("(^|/)archfixture/")
  or test("(^|/)\\.[^/]*ignore$")
  or test("(^|/)\\.?gitleaks[^/]*$")
  or test("(^|/)[^/]*thresholds[^/]*$");

def pom: test("(^|/)pom\\.xml$");

# A line a dependency change may add or remove in an ungated pom.xml: dependency entries and
# *.version / *.image properties (not *-plugin.version, which would override a build plugin).
def dependency_line:
  test("^$")
  or test("^<!--[^<>]*-->$")
  or test("^</?(dependency|exclusions|exclusion|properties)>$")
  or test("^<(groupId|artifactId|version|scope|type|classifier|optional)>[^<>]*</\\1>$")
  or (test("^<([A-Za-z0-9_.-]+\\.(version|image))>[^<>]*</\\1>$")
      and (test("-plugin\\.version>") | not));

def changed_lines:
  (.patch // "") | split("\n")[] | select(test("^[+-]")) | .[1:] | gsub("^\\s+|\\s+$"; "");

.[]
| . as $f
| [.filename, (.previous_filename // empty)] as $paths
| ([$paths[] | select(gated_path)] | unique) as $gated
| if ($gated | length) > 0 then
    $gated[]
    | "\(.): gated path"
      + (if $f.previous_filename then " (renamed \($f.previous_filename) -> \($f.filename))" else "" end)
  elif any($paths[]; pom) then
    if ($f.status != "modified" and $f.status != "changed") then
      "\($f.filename): pom.xml \($f.status)"
    elif ($f.patch // null) == null then
      "\($f.filename): pom.xml diff not in the API response; failing closed"
    else
      [$f | changed_lines | select(dependency_line | not)] as $other
      | if ($other | length) > 0 then
          "\($f.filename): pom.xml change beyond dependencies: \($other[0:3] | join(" | "))"
        else empty end
    end
  else empty end
