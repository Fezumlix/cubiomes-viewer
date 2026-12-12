#!/bin/bash
# Regression check: compares the output of every existing version between a reference
# cubiomes commit and the current cubiomes working tree.
#   regress/run.sh <base-ref> [max-mc]
# <base-ref>: commit/branch of the cubiomes submodule to compare against (e.g. the
#             commit before your changes). [max-mc]: highest MCVersion enum value to
#             check (default: all versions known to the base build).
# Prints nothing but "OK" when every fingerprint line is identical; otherwise lists the
# differing (version, aspect) lines. Expect differences only where you intended them.
set -e
HERE="$(cd "$(dirname "$0")/.." && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
BASE="$1"; MAX="$2"
[ -n "$BASE" ] || { echo "usage: $0 <base-ref> [max-mc]"; exit 2; }
B="$HERE/build/regress"
rm -rf "$B/base-src" && mkdir -p "$B/base-src"
git -C "$REPO/cubiomes" archive "$BASE" | tar -x -C "$B/base-src"
bash "$HERE/build.sh" "$B/base-src" "$B/base" >/dev/null
bash "$HERE/build.sh" "$REPO/cubiomes" "$B/new" >/dev/null
"$B/base/regress" $MAX > "$B/base.txt" 2>/dev/null
"$B/new/regress" $MAX > "$B/new.txt" 2>/dev/null
if cmp -s "$B/base.txt" "$B/new.txt"; then
    echo "OK: $(wc -l < "$B/base.txt") fingerprint lines identical"
else
    echo "differences (count, side, version, aspect):"
    diff "$B/base.txt" "$B/new.txt" | grep '^[<>]' | awk '{print $1, $2, $4}' | sort | uniq -c
    exit 1
fi
