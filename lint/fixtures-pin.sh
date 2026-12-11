#!/usr/bin/env bash
# Pinned parcel-editor fixture releases (no network): the committed release files match the
# hashes in lint/fixtures-pin.sha256, agree with the release's own SHA256SUMS, and the committed
# fixtures/ tree is exactly the content of the release tarball.
set -euo pipefail
cd "$(dirname "$0")/.."

pins=lint/fixtures-pin.sha256
status=0

sha256sum --quiet --strict -c "$pins" || status=1

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

for dir in fixtures/parcel-editor/v*/; do
  dir=${dir%/}
  if ! grep -q "  $dir/parcel-fixtures-" "$pins"; then
    echo "fixtures: $dir has no pinned tarball in $pins" >&2
    status=1
    continue
  fi
  (cd "$dir" && sha256sum --quiet --strict --ignore-missing -c SHA256SUMS) || status=1
  out="$tmp/$(basename "$dir")"
  mkdir -p "$out"
  tar -xzf "$dir"/parcel-fixtures-*.tar.gz -C "$out"
  if ! diff -r "$out/fixtures" "$dir/fixtures"; then
    echo "fixtures: $dir/fixtures differs from its release tarball" >&2
    status=1
  fi
done

exit "$status"
