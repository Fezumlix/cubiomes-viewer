#!/bin/bash
# Builds the comparison tool (cb) and the regression fingerprint (regress) against a
# cubiomes source tree.
#   build.sh [cubiomes-src] [outdir]     defaults: <repo>/cubiomes, tools/mc-update/build
# Needs gcc (on Windows: MSYS2 UCRT64, run from its shell or with /ucrt64/bin on PATH).
set -e
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="${1:-$HERE/../../cubiomes}"
OUT="${2:-$HERE/build}"
CC="${CC:-gcc}"
# same flags that matter for bit exactness as the cubiomes makefile
CFLAGS="-O2 -fwrapv -ffp-contract=off"
mkdir -p "$OUT/obj"
for f in noise biomes layers biomenoise generator finders util quadbase; do
    $CC $CFLAGS -c "$SRC/$f.c" -o "$OUT/obj/$f.o"
done
$CC $CFLAGS -I"$SRC" "$HERE/compare/cb.c"      "$OUT"/obj/*.o -lm -o "$OUT/cb"
$CC $CFLAGS -I"$SRC" "$HERE/regress/regress.c" "$OUT"/obj/*.o -lm -o "$OUT/regress"
echo "built $OUT/cb and $OUT/regress from $SRC"
