// Regression fingerprint for cubiomes: prints one hash line per (version, seed, aspect).
// Run against the baseline library and the modified one, then diff the outputs.
#include "generator.h"
#include "finders.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static uint32_t h32(uint32_t x)
{
    x ^= x >> 15; x *= 0x2c1b3c6dU;
    x ^= x >> 12; x *= 0x297a2d39U;
    x ^= x >> 15;
    return x;
}
#define MIX(h, v) ((h) = h32((h) ^ h32((uint32_t)(v))))

static uint32_t biomeHash(Generator *g, int dim, uint64_t seed, int scale, int x, int z, int y, int w, int hgt)
{
    applySeed(g, dim, seed);
    Range r = {scale, x, z, w, hgt, y, 1};
    int *ids = allocCache(g, r);
    uint32_t h = 0;
    if (genBiomes(g, ids, r) != 0)
        h = 0xdeadbeef;
    else
        for (int i = 0; i < w*hgt; i++)
            MIX(h, ids[i] + (i << 12));
    free(ids);
    return h;
}

int main(int argc, char **argv)
{
    int mcmax = argc > 1 ? atoi(argv[1]) : MC_NEWEST;
    const uint64_t seeds[] = { 0, 1, 42, (uint64_t)-4172144997902289642LL, 123456789 };
    const int nseeds = sizeof(seeds) / sizeof(seeds[0]);

    for (int mc = MC_B1_7; mc <= mcmax; mc++)
    {
        for (int si = 0; si < nseeds; si++)
        {
            uint64_t seed = seeds[si];
            Generator g;
            setupGenerator(&g, mc, 0);
            uint32_t h;

            // biomes: overworld at scales 4 and 16 near origin and far away, plus 1:1 patch
            h = 0;
            MIX(h, biomeHash(&g, DIM_OVERWORLD, seed, 4, -64, -64, 16, 128, 128));
            MIX(h, biomeHash(&g, DIM_OVERWORLD, seed, 4, 12000, -9000, -10, 64, 64));
            MIX(h, biomeHash(&g, DIM_OVERWORLD, seed, 16, -200, -200, 4, 64, 64));
            MIX(h, biomeHash(&g, DIM_OVERWORLD, seed, 1, 333, -777, 70, 32, 32));
            printf("mc=%d seed=%d biomes_ow %08x\n", mc, si, h);
            if (mc >= MC_1_16_1)
            {
                h = 0;
                MIX(h, biomeHash(&g, DIM_NETHER, seed, 4, -64, -64, 16, 64, 64));
                MIX(h, biomeHash(&g, DIM_END, seed, 16, -64, -64, 0, 64, 64));
                printf("mc=%d seed=%d biomes_ne %08x\n", mc, si, h);
            }

            // structures
            for (int st = 0; st < FEATURE_NUM; st++)
            {
                StructureConfig sc;
                if (!getStructureConfig(st, mc, &sc))
                    continue;
                if (st == End_Gateway || st == End_Island)
                    continue;
                int dim = sc.dim;
                applySeed(&g, dim, seed);
                h = 0;
                for (int rx = -3; rx <= 3; rx++)
                    for (int rz = -3; rz <= 3; rz++)
                    {
                        Pos p;
                        if (!getStructurePos(st, mc, seed, rx, rz, &p))
                            continue;
                        int v = isViableStructurePos(st, &g, p.x, p.z, 0);
                        MIX(h, p.x); MIX(h, p.z); MIX(h, v);
                    }
                printf("mc=%d seed=%d struct%02d %08x\n", mc, si, st, h);
            }

            // strongholds and spawn
            applySeed(&g, DIM_OVERWORLD, seed);
            StrongholdIter sh;
            initFirstStronghold(&sh, mc, seed);
            h = 0;
            for (int i = 0; i < 12; i++)
            {
                if (nextStronghold(&sh, &g) <= 0 && i > 0)
                    break;
                MIX(h, sh.pos.x); MIX(h, sh.pos.z);
            }
            printf("mc=%d seed=%d strongholds %08x\n", mc, si, h);
            Pos sp = getSpawn(&g);
            printf("mc=%d seed=%d spawn %d %d\n", mc, si, sp.x, sp.z);
            fflush(stdout);
        }
    }
    return 0;
}
