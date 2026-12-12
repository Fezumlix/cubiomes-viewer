// Breaks down the cost of a 1.18+ biome query into its parts.
//   noisebench [mc-label] [points]      e.g. noisebench 26.4 2000000
// Build:  gcc -O3 -fwrapv -ffp-contract=off -I../../cubiomes noisebench.c ../../cubiomes/libcubiomes.a -lm
#include "generator.h"
#include "util.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

static double now(void)
{
    struct timespec ts;
    timespec_get(&ts, TIME_UTC);
    return ts.tv_sec + ts.tv_nsec * 1e-9;
}

static uint32_t h32(uint32_t x)
{
    x ^= x >> 15; x *= 0x2c1b3c6dU; x ^= x >> 12; x *= 0x297a2d39U; x ^= x >> 15;
    return x;
}

int main(int argc, char **argv)
{
    int mc = argc > 1 ? str2mc(argv[1]) : MC_NEWEST;
    int n = argc > 2 ? atoi(argv[2]) : 1000000;
    if (mc == MC_UNDEF || mc < MC_1_18) { fprintf(stderr, "needs a 1.18+ version\n"); return 1; }

    Generator g;
    setupGenerator(&g, mc, 0);
    int *xs = malloc(n * sizeof(int)), *zs = malloc(n * sizeof(int));
    for (int i = 0; i < n; i++)
    {   // scattered quart positions within +-1000 blocks of spawn
        xs[i] = (int)(h32(2*i) % 500) - 250;
        zs[i] = (int)(h32(2*i+1) % 500) - 250;
    }
    volatile int64_t sink = 0;
    int64_t np[6];
    double t;

    // seeds change every 64 points, like a search that samples a few dozen points per seed
    t = now();
    for (int i = 0; i < n; i++)
    {
        if ((i & 63) == 0) applySeed(&g, DIM_OVERWORLD, h32(i) * 0x9E3779B97F4A7C15ULL);
        sink += sampleBiomeNoise(&g.bn, np, xs[i], 64, zs[i], NULL, 0);
    }
    double full = (now() - t) / n;

    t = now();
    for (int i = 0; i < n; i++)
    {
        if ((i & 63) == 0) applySeed(&g, DIM_OVERWORLD, h32(i) * 0x9E3779B97F4A7C15ULL);
        sampleBiomeNoise(&g.bn, np, xs[i], 64, zs[i], NULL, SAMPLE_NO_BIOME);
        sink += np[0];
    }
    double climate = (now() - t) / n;

    t = now();
    for (int i = 0; i < n / 64; i++)
        applySeed(&g, DIM_OVERWORLD, h32(i) * 0x9E3779B97F4A7C15ULL + 1);
    double seeding = (now() - t) / (n / 64);

    // per-parameter noise cost (the shift noise is sampled twice per point)
    const char *names[] = { "temperature", "humidity", "continentalness", "erosion", "shift (x2)", "weirdness" };
    double per[6];
    applySeed(&g, DIM_OVERWORLD, 12345);
    for (int p = 0; p < 6; p++)
    {
        t = now();
        for (int i = 0; i < n; i++)
        {
            if (mc >= MC_26_3)
                sink += (int64_t)(1e4 * sampleDoublePerlinF(&g.bn.climate[p], xs[i], 0, zs[i]));
            else
                sink += (int64_t)(1e4 * sampleDoublePerlin(&g.bn.climate[p], xs[i], 0, zs[i]));
        }
        per[p] = (now() - t) / n * (p == 4 ? 2 : 1);
    }

    printf("MC %s, %d points\n", mc2str(mc), n);
    printf("  full biome query      %7.1f ns\n", full * 1e9);
    printf("    climate noise       %7.1f ns  (%4.1f %%)\n", climate * 1e9, 100 * climate / full);
    printf("    biome tree lookup   %7.1f ns  (%4.1f %%)\n", (full - climate) * 1e9, 100 * (full - climate) / full);
    double psum = 0;
    for (int p = 0; p < 6; p++) psum += per[p];
    for (int p = 0; p < 6; p++)
        printf("      %-16s  %7.1f ns  (%4.1f %% of noise, %d octaves)\n", names[p], per[p] * 1e9,
               100 * per[p] / psum, g.bn.climate[p].octA.octcnt * 2);
    printf("  applying a new seed   %7.1f us\n", seeding * 1e6);
    return (int) (sink & 0);
}
