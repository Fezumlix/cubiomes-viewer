# Adding a new Minecraft version

This folder has the tools used to port cubiomes / cubiomes-viewer from 1.21.4 to
26.4, and the steps to do it again for the next release. The game itself is
the reference throughout: its data files, its data generator reports, and,
from 26.1 on, its unobfuscated code run as a black box. No game code is copied
into the repository.

| Path | What it is |
|---|---|
| `mcupdate.py` | `fetch`, `diff`, `rtree-order`, `btree`, `limits`, `classpath` (Python standard library only) |
| `btree/` | `DumpTree.java` builds the game's own biome `Climate.RTree`; `gen_btree.py` writes it as a cubiomes `tables/btreeXX.h` |
| `oracle/` | Reference harness: asks the real game for biomes, climate, structures, strongholds and spawn (`run.py`) |
| `compare/` | `cb.c` (the same queries answered by cubiomes) and scripts that compare the two |
| `regress/` | Fingerprint of every existing version, to prove a change leaves older versions alone |
| `build.sh` | Builds `cb` and `regress` against `../../cubiomes` |

Downloads and generated files go to `work/`, and builds go to `build/`. Both are git-ignored.

## Prerequisites

- **Python 3** (standard library only).
- **A JDK matching the game.** `fetch` prints the required major version, which was 25 for 26.x. Point `MCU_JAVA` at its `java` if it isn't on `PATH`.
- **gcc.** On Windows, MSYS2 UCRT64 works. Run the bash scripts from Git Bash with `PATH="/c/msys64/ucrt64/bin:$PATH"`, and set `MCU_RUNTIME_PATH=C:\msys64\ucrt64\bin` for the compare scripts.

## Workflow

### 1. Find out what changed

```sh
python mcupdate.py --refresh fetch 26.4 26.5      # previous release and the new one
python mcupdate.py diff 26.4 26.5
```

`diff` normalises away format-only changes, such as the 26.3 JSON rewrite and
nested biome tags. It reports:

- **Biomes:** new and removed biomes, and changes to the overworld and nether
  biome-parameter tables (entries added, removed, or switched to another biome).
- **Structures:**
  - new and removed structures and structure sets;
  - changes to placement (salt, spacing, separation, spread, frequency, exclusion zones);
  - changes to the resolved `has_structure/*` and `stronghold_biased_to` biome tags;
  - changes to the fields cubiomes depends on: type, biomes, step, start height,
    size, heightmap and ruined-portal setups.
- **Noise and terrain:**
  - octave or amplitude changes in noises;
  - overworld density functions whose numbers changed. Some entries here are
    only dropped default fields, so inspect the JSON before concluding anything.

**Diff release by release, not just endpoints.** If several releases came out
since the last supported one, fetch them all and diff consecutive pairs. Each
release with a real worldgen change gets its own `MC_*` enum value. The others
become `str2mc` aliases.

### 2. Is the game still computed the same way?

The data diff can't see code changes. Two code changes from 26.3 would have
been invisible to it:

- the noise engine switched from double to float;
- the biome `RTree` switched from 6 to 19 children per node.

Check the tree's children count with:

```sh
python mcupdate.py rtree-order 26.5
```

Then rely on the harness (step 5), which compares climate values directly. If
`climategrid` shows mismatches, the arithmetic changed. Use `javap -c` on the
classes named in "Known pitfalls" below.

### 3. Edit cubiomes (`../../cubiomes`, fork `Fezumlix/cubiomes`)

- **Version enum:** in `biomes.h`, append `MC_x_y` before `MC_NEWEST` and move `MC_NEWEST`.
  - Never renumber existing values: the viewer stores the raw number in its settings.
  - Keep aliases (`MC_1_21_WD = MC_1_21_4`) when renaming.
- **Version names:** in `util.c`, add the label to `mc2str()` and add every
  release name to `str2mc()`.
  - Labels must be **8 characters or fewer** (session files are read with `%8[^\n]`).
  - Keep old labels readable so existing session files still load.
- **Biome tree:** run `python mcupdate.py btree <version> btreeXY <order> "<description>"`.
  - It writes `tables/btreeXY.h`.
  - Include it in `biomenoise.c` and select it in `climateToBiome()`.
  - For obfuscated pre-26 versions, pass `--tool-version <some 26.x>`: the tree
    algorithm only depends on the children count.
  - The generator reproduces the shipped 1.21.4 table byte for byte.
- **New biomes:**
  - Add an ID to `enum BiomeID`, the next free number. **The maximum is 191**:
    biome masks are two 64-bit words, ids 0–63 and 128–191.
  - Free as of 26.4: **176, 190, 191**. Anything beyond that needs wider masks
    in cubiomes and a condition-format upgrade in the viewer.
  - Also add:
    - an existence gate in `biomeExists()` (`biomes.c`);
    - a category in `getCategory()`;
    - a name in `biome2str()` and a colour in `initBiomeColors()` (`util.c`);
    - a climate-limit row (`mcupdate.py limits`; see the pitfalls about cave biomes).
- **Structures and tags:**
  - New structures go in `enum StructureType` (before `FEATURE_NUM`), `getStructureConfig()`, `getStructurePos()`,
    `isViableFeatureBiome()`, `isViableStructurePos()`, `struct2str()`, and
    `getVariant()` for jigsaw structures.
  - `isViableFeatureBiome()` calls `exit(1)` on unknown types, so give every new type a case there.
  - In `StructureConfig`, `chunkRange` is `spacing - separation`, not `separation`.
  - Mirror every tag change that `diff` reports in `isViableFeatureBiome()` and `isStrongholdBiome()`.
  - `isStrongholdBiome()` includes biomes by default, so a biome **missing**
    from `stronghold_biased_to` needs an explicit `return 0`.
- **Anything else** gated on version: search `finders.c` for `mc >=` / `mc <=` near the code you touch.

### 4. Edit the viewer (`../../src`)

- **Version list:**
  - Set `MC_DEFAULT` in `src/config.h`.
  - Remove any version that is now a real release from the experimental
    filter in `setMCList()` (`src/mainwindow.cpp`).
- **Biome names:** add them to `getBiomeDisplay()` (`src/util.cpp`).
- **Cave biomes:** add them to the "do not generate above Y" mask in `src/conditiondialog.cpp`.
- **New structure: map option.**
  - Insert a `D_*` value in `src/config.h`, next to its neighbour; options are stored by name.
  - It has to fall inside the positional ranges `D_DESERT..D_STRONGHOLD`
    and `D_DESERT..<D_SPAWN`.
  - Add it to `mapopt2display`, `mapopt2str`, `str2mapopt` and `mapopt2stype` in `config.cpp`.
- **New structure: toolbar, icon and search filter.**
  - Add `addMapAction()` in `mainwindow.cpp`.
  - Add `rc/icons/<name>.png` and `<name>_d.png` (20x20), and register them in `rc/icons.qrc`.
  - **Append** an `F_*` value before `FILTER_MAX` in `src/search.h`. Filter ids are saved in session files, so never insert or reorder.
  - Add its `FilterInfo` with the right `mcmin`, and a `case` in the structure switch in `src/search.cpp`.
- **Translations:** run `lupdate` on the `.pro` to add new strings, unfinished, to `rc/lang/*.ts`.
- **Release:** bump `src/aboutdialog.h`, and add a `<release>` entry to `etc/*.metainfo.xml` and `README.md`.

### 5. Verify against the game

```sh
PATH="/c/msys64/ucrt64/bin:$PATH" bash build.sh                 # build/cb, build/regress
python oracle/run.py 26.5 suite work/suite-26.5                  # game's answers, 5 seeds
python compare/cmpclimate.py 26.5 build/cb 1 200 1000 -2000 100 100 3   # expect all 0
python compare/cmpbiomes.py  work/suite-26.5 build/cb            # biome grids
python compare/tiecheck.py   work/suite-26.5 build/cb work/gen/26.5/out/reports/biome_parameters/minecraft/overworld.json
python compare/cmpstruct.py  work/suite-26.5 build/cb            # positions + viability
bash regress/run.sh <cubiomes commit before your change>         # older versions unchanged
```

The harness needs a readable jar (26.1+). If the game's API changed, fix the
compile errors in `oracle/src/Oracle.java`.

**What the 26.4 port achieved:**

| Check | Result |
|---|---|
| Climate (`cmpclimate`) | 0 mismatches in all 6 parameters |
| Biome grids | Remaining differences all exact or near ties (`tiecheck`) |
| Structure positions | 0 mismatches |
| Biome-only structure checks | Same agreement as before the port |
| Abandoned camps | 99.95% |
| Spawn chunk | Equals the harness's `noiseSpawnFinder` chunk |
| Older versions (`regress`) | Identical, apart from deliberate fixes |

Remaining biome-grid differences are exact (or near) ties broken by the
game's order-dependent RTree cache (MC-241546). That affects every 1.18+ version
and can't be reproduced without the same lookup order.

## Known pitfalls (learned in the 26.4 port)

- **Single-precision climate (26.3+).**
  - Noise layers are summed in float, interleaved (A, B per octave), with
    `(float)` amplitudes and float Perlin interpolation (`sampleDoublePerlinF`).
  - The offset spline is built and evaluated in float (`getSplineF`, `f32`
    construction), and depth is `grad + (-0.50375f + spline)`.
  - Build with **`-ffp-contract=off`**: FMA fusion on ARM, including Apple
    Silicon, breaks bit exactness. `-ffast-math` (the makefile's `native`
    target) breaks it too.
  - Classes to `javap` when this changes again: `NormalNoise`, `NoiseStack`,
    `PerlinNoise`, `CubicSpline$Multipoint`, `Mth.lerp`.
- **RTree children per node.** 26.3+ passes 19 explicitly in
  `Climate$ParameterList`. cubiomes' table format stores the order, so only the
  table changes.
- **Biome tags are nested.** Always resolve `#tag` references before
  comparing (`diff` does). Example: `stronghold_biased_to` gained `cherry_grove`
  in 1.21.9, and cubiomes had applied it since 1.20.
- **Climate limits** (`g_biome_para_range_*` in `finders.c`) only prune
  searches, so they may be too wide but never too narrow.
  - Biomes that only lose area keep their old row.
  - Surface biomes: the `limits` command's parameter-box union is exact.
  - Cave biomes win via the depth parameter beyond their boxes, so bound them
    by depth only (`1000..9500`) unless measured otherwise.
- **Ruined portals:** air-pocket probability 0 or 1 means *no* random draw
  (`RuinedPortalStructure.sample`). The 26.3 data change removed a draw.
- **Jigsaw biome checks** happen at the start piece's centre at surface
  height. Template sizes come from the `.nbt` files referenced by the start
  pool. Abandoned camps: 10 tents, `tent_3`/`tent_8` are 6x8, the rest 8x8.
- **Spawn:** the exact block needs real terrain. cubiomes reports the chunk
  of the game's climate search (`NoiseSpawnFinder`).
