// cubiomes counterpart of the reference harness (oracle/run.py), for direct comparison.
// Version: MC_NEWEST, or set CB_MC to a version string (e.g. CB_MC=26.3).
//   cb biomes <seed> <scale(1|4)> <y> <x0> <z0> <w> <h> <step>   -> "x z biome"
//   cb strongholds <seed> [n]                                    -> "x z" (block coords)
//   cb spawn <seed>                                              -> "x z"
//   cb structures <seed> <r>                                     -> "name rx rz chunkX chunkZ viable"
//   cb climategrid <seed> <blockY> <qx0> <qz0> <w> <h> <step>     -> "qx qz t h c e d w" (quantized)
//   cb splinedump <seed>                                         -> offset spline, pre-order
//   cb climate <seed> <x> <y> <z>                                -> quantized climate (scale 4 quart coords)
#include "generator.h"
#include "finders.h"
#include "util.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <inttypes.h>
#include <math.h>
float getSpline(const Spline *sp, const float *vals);

void dumpSpline(const Spline *sp, int depth)
{   // pre-order: "F <bits>" or "M <typ> <n>" followed by "P <locbits> <derbits>" + child
    if (sp->len == 1)
    {
        union { float f; uint32_t u; } v = { ((const FixSpline*)sp)->val };
        printf("F %08x %.9g\n", v.u, v.f);
        return;
    }
    printf("M %d %d\n", sp->typ, sp->len);
    for (int i = 0; i < sp->len; i++)
    {
        union { float f; uint32_t u; } l = { sp->loc[i] }, d = { sp->der[i] };
        printf("P %08x %08x %.9g %.9g\n", l.u, d.u, l.f, d.f);
        dumpSpline(sp->val[i], depth + 1);
    }
}

int main(int argc, char **argv)
{
    int mc = MC_NEWEST;
    const char *env = getenv("CB_MC");
    if (env) mc = str2mc(env);
    if (argc < 3) { fprintf(stderr, "usage\n"); return 1; }
    uint64_t seed = (uint64_t) strtoll(argv[2], NULL, 10);
    Generator g;
    setupGenerator(&g, mc, 0);
    applySeed(&g, DIM_OVERWORLD, seed);

    if (!strcmp(argv[1], "biomes"))
    {
        int scale = atoi(argv[3]), y = atoi(argv[4]);
        int x0 = atoi(argv[5]), z0 = atoi(argv[6]);
        int w = atoi(argv[7]), h = atoi(argv[8]), step = atoi(argv[9]);
        for (int j = 0; j < h; j++)
            for (int i = 0; i < w; i++)
            {
                int x = x0 + i * step, z = z0 + j * step;
                int id = getBiomeAt(&g, scale, x, y, z);
                printf("%d %d %s\n", x, z, biome2str(mc, id));
            }
    }
    else if (!strcmp(argv[1], "strongholds"))
    {
        int n = argc > 3 ? atoi(argv[3]) : 128;
        StrongholdIter sh;
        initFirstStronghold(&sh, mc, seed);
        for (int i = 0; i < n; i++)
        {
            if (nextStronghold(&sh, &g) <= 0 && i + 1 < n)
            {
                printf("%d %d\n", sh.pos.x, sh.pos.z);
                break;
            }
            printf("%d %d\n", sh.pos.x, sh.pos.z);
        }
    }
    else if (!strcmp(argv[1], "spawn"))
    {
        Pos p = getSpawn(&g);
        printf("%d %d\n", p.x, p.z);
    }
    else if (!strcmp(argv[1], "structures"))
    {
        int r = atoi(argv[3]);
        for (int st = 0; st < FEATURE_NUM; st++)
        {
            StructureConfig sc;
            if (!getStructureConfig(st, mc, &sc)) continue;
            if (sc.regionSize <= 1) continue; // per-chunk features
            if (st == Feature) continue;
            applySeed(&g, sc.dim, seed);
            for (int rx = -r; rx <= r; rx++)
                for (int rz = -r; rz <= r; rz++)
                {
                    Pos p;
                    if (!getStructurePos(st, mc, seed, rx, rz, &p)) continue;
                    int v = isViableStructurePos(st, &g, p.x, p.z, 0);
                    printf("%s %d %d %d %d %d\n", struct2str(st), rx, rz, p.x >> 4, p.z >> 4, v != 0);
                }
        }
    }
    else if (!strcmp(argv[1], "climategrid"))
    {   // <seed> <blockY> <qx0> <qz0> <w> <h> <step>
        int y = atoi(argv[3]) >> 2;
        int x0 = atoi(argv[4]), z0 = atoi(argv[5]);
        int w = atoi(argv[6]), h = atoi(argv[7]), step = atoi(argv[8]);
        for (int j = 0; j < h; j++)
            for (int i = 0; i < w; i++)
            {
                int qx = x0 + i * step, qz = z0 + j * step;
                int64_t np[6];
                sampleBiomeNoise(&g.bn, np, qx, y, qz, NULL, SAMPLE_NO_BIOME);
                printf("%d %d %" PRId64 " %" PRId64 " %" PRId64 " %" PRId64 " %" PRId64 " %" PRId64 "\n",
                    qx, qz, np[0], np[1], np[2], np[3], np[4], np[5]);
            }
    }
    else if (!strcmp(argv[1], "splinedump"))
    {
        void dumpSpline(const Spline *sp, int depth);
        dumpSpline(g.bn.sp, 0);
    }
    else if (!strcmp(argv[1], "climate"))
    {
        int x = atoi(argv[3]), y = atoi(argv[4]), z = atoi(argv[5]);
        int64_t np[6];
        int id = sampleBiomeNoise(&g.bn, np, x, y, z, 0, 0);
        printf("T %" PRId64 " H %" PRId64 " C %" PRId64 " E %" PRId64 " D %" PRId64 " W %" PRId64 " -> %s\n",
            np[0], np[1], np[2], np[3], np[4], np[5], biome2str(mc, id));
    }
    return 0;
}
