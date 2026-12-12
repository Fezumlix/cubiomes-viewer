// GPU filter for the "Biome samples" condition (MC 26.3+, single-precision
// climate). One work-group of WG_SIZE work-items evaluates one seed at a time.
// Every step mirrors cubiomes, so the result is identical to the CPU:
//   setBiomeSeed      -> seeding of the 46 Perlin octaves (local memory)
//   sampleBiomeNoiseF -> biome_at()       (float noise, float spline, biome tree)
//   monteCarloBiomes  -> the sampling loop (java.util.Random positions, Wilson score)
//
// The host (src/gpufilter.cpp) prepends the generated constants: the octave
// layout, spline, LCG jump tables and the condition (area, biomes, statistics).

#pragma OPENCL EXTENSION cl_khr_fp64 : enable
#pragma OPENCL FP_CONTRACT OFF

// ---------------------------------------------------------------- random
typedef struct { ulong lo, hi; } Xoro;

inline ulong rotl64(ulong x, int b) { return (x << b) | (x >> (64 - b)); }

inline ulong xNextLong(Xoro *xr)
{
    ulong l = xr->lo, h = xr->hi;
    ulong n = rotl64(l + h, 17) + l;
    h ^= l;
    xr->lo = rotl64(l, 49) ^ h ^ (h << 21);
    xr->hi = rotl64(h, 28);
    return n;
}

inline double xNextDouble(Xoro *xr)
{
    return (double)(xNextLong(xr) >> (64 - 53)) * 1.1102230246251565E-16;
}

inline int xNextInt(Xoro *xr, uint n)
{   // (low 32 bits of the next long) * n as a 64-bit product: lo/hi words
    uint l = (uint) xNextLong(xr);
    uint lo = l * n, hi = mul_hi(l, n);
    if (lo < n)
    {
        while (lo < (~n + 1) % n)
        {
            l = (uint) xNextLong(xr);
            lo = l * n;
            hi = mul_hi(l, n);
        }
    }
    return (int) hi;
}

inline void xSetSeed(Xoro *xr, ulong value)
{
    const ulong XL = 0x9e3779b97f4a7c15UL, XH = 0x6a09e667f3bcc909UL;
    const ulong A = 0xbf58476d1ce4e5b9UL, B = 0x94d049bb133111ebUL;
    ulong l = value ^ XH;
    ulong h = l + XL;
    l = (l ^ (l >> 30)) * A;
    h = (h ^ (h >> 30)) * A;
    l = (l ^ (l >> 27)) * B;
    h = (h ^ (h >> 27)) * B;
    xr->lo = l ^ (l >> 31);
    xr->hi = h ^ (h >> 31);
}

// java.util.Random
inline int jnext31(ulong *s)
{
    *s = (*s * 0x5deece66dUL + 0xbUL) & ((1UL << 48) - 1);
    return (int)((long)*s >> 17);
}

// value of nextInt(n) for the given 31 random bits; flags a rejected draw
inline int jbound(int bits, int n, int *rej)
{
    int m = n - 1;
    if ((m & n) == 0)
        return (int)((long)((ulong)n * (ulong)bits) >> 31);
    int val = bits % n;
    if ((int)((uint)bits - (uint)val + (uint)m) < 0)
        *rej = 1;
    return val;
}

inline int jnextInt(ulong *s, int n)
{
    int m = n - 1;
    if ((m & n) == 0)
    {
        ulong x = (ulong)n * (ulong)jnext31(s);
        return (int)((long)x >> 31);
    }
    int bits, val;
    do
    {
        bits = jnext31(s);
        val = bits % n;
    }
    while ((int)((uint)bits - (uint)val + (uint)m) < 0);
    return val;
}

// ---------------------------------------------------------------- octaves
typedef struct { double a, b, c; } OctPos;
// lattice data for a zero coordinate: y = 0 (from b) or z = 0 (from c)
typedef struct { float fy, fz; uchar hy, hz; } OctConst;

void perlin_init(__local OctPos *pos, __local uchar *perm, __local OctConst *oc, Xoro *xr)
{
    pos->a = xNextDouble(xr) * 256.0;
    pos->b = xNextDouble(xr) * 256.0;
    pos->c = xNextDouble(xr) * 256.0;
    {   // identical to evaluating y*lac + b (resp. z*lac + c) for a zero coordinate
        double d2 = 0.0 + pos->b, i2 = floor(d2);
        double d3 = 0.0 + pos->c, i3 = floor(d3);
        oc->fy = (float)(d2 - i2); oc->hy = (uchar)(int)i2;
        oc->fz = (float)(d3 - i3); oc->hz = (uchar)(int)i3;
    }
    int i;
    for (i = 0; i < 256; i++)
        perm[i] = (uchar) i;
    for (i = 0; i < 256; i++)
    {
        int j = xNextInt(xr, 256 - i) + i;
        uchar t = perm[i];
        perm[i] = perm[j];
        perm[j] = t;
    }
}

// ---------------------------------------------------------------- noise
inline float grad_dot(int h, float x, float y, float z)
{   // equals the Perlin gradient table up to the sign of an exact zero
    float u = h < 8 ? x : y;
    float v = h < 4 ? y : (h == 12 || h == 14 ? x : z);
    return ((h & 1) ? -u : u) + ((h & 2) ? -v : v);
}

// zmode: 0 = general, 1 = y is zero, 2 = z is zero (lattice data precomputed)
inline float perlin_layer(__local const OctPos *op, __local const uchar *d,
                          __local const OctConst *oc, int zmode,
                          double x, double y, double z)
{
    double d1 = x + op->a, i1 = floor(d1);
    float x0 = (float)(d1 - i1);
    uchar h1 = (uchar)(int)i1, h2, h3;
    float y0, z0;
    if (zmode == 1) { y0 = oc->fy; h2 = oc->hy; }
    else { double d2 = y + op->b, i2 = floor(d2); y0 = (float)(d2 - i2); h2 = (uchar)(int)i2; }
    if (zmode == 2) { z0 = oc->fz; h3 = oc->hz; }
    else { double d3 = z + op->c, i3 = floor(d3); z0 = (float)(d3 - i3); h3 = (uchar)(int)i3; }

    uchar a  = d[h1],               b  = d[(uchar)(h1 + 1)];
    uchar aa = d[(uchar)(a + h2)],  ab = d[(uchar)(a + h2 + 1)];
    uchar ba = d[(uchar)(b + h2)],  bb = d[(uchar)(b + h2 + 1)];

    float x1 = x0 - 1.0f, y1 = y0 - 1.0f, z1 = z0 - 1.0f;
    float d000 = grad_dot(d[(uchar)(aa + h3)]     & 15, x0, y0, z0);
    float d100 = grad_dot(d[(uchar)(ba + h3)]     & 15, x1, y0, z0);
    float d010 = grad_dot(d[(uchar)(ab + h3)]     & 15, x0, y1, z0);
    float d110 = grad_dot(d[(uchar)(bb + h3)]     & 15, x1, y1, z0);
    float d001 = grad_dot(d[(uchar)(aa + h3 + 1)] & 15, x0, y0, z1);
    float d101 = grad_dot(d[(uchar)(ba + h3 + 1)] & 15, x1, y0, z1);
    float d011 = grad_dot(d[(uchar)(ab + h3 + 1)] & 15, x0, y1, z1);
    float d111 = grad_dot(d[(uchar)(bb + h3 + 1)] & 15, x1, y1, z1);

    float sx = x0 * x0 * x0 * (x0 * (x0 * 6.0f - 15.0f) + 10.0f);
    float sy = y0 * y0 * y0 * (y0 * (y0 * 6.0f - 15.0f) + 10.0f);
    float sz = z0 * z0 * z0 * (z0 * (z0 * 6.0f - 15.0f) + 10.0f);
    float l00 = d000 + sx * (d100 - d000);
    float l10 = d010 + sx * (d110 - d010);
    float l01 = d001 + sx * (d101 - d001);
    float l11 = d011 + sx * (d111 - d011);
    float m0 = l00 + sy * (l10 - l00);
    float m1 = l01 + sy * (l11 - l01);
    return m0 + sz * (m1 - m0);
}

float double_perlin(int p, __local const OctPos *pos, __local const uchar *perm,
                    __local const OctConst *ocs, int zmode, double x, double y, double z)
{
    const double f = 337.0 / 331.0;
    float v = 0;
    int j;
    for (j = 0; j < PARAM_NOCT[p]; j++)
    {
        int oa = PARAM_BASE[p] + j;
        int ob = PARAM_BASE[p] + PARAM_NOCT[p] + j;
        double la = OCT_LAC[PARAM_BASE[p] / 2 + j];
        double lb = la * f;
        float amp = OCT_AMP[PARAM_BASE[p] / 2 + j];
        v += amp * perlin_layer(pos + oa, perm + 256 * oa, ocs + oa, zmode, x * la, y * la, z * la);
        v += amp * perlin_layer(pos + ob, perm + 256 * ob, ocs + ob, zmode, x * lb, y * lb, z * lb);
    }
    return v;
}

// ---------------------------------------------------------------- spline
// SPL_LEN[n] == 1: constant SPL_LOC[n][0]; otherwise a multipoint spline over
// coordinate SPL_TYP[n] with children SPL_CH[n][i]. The recursion of
// getSplineF() is unrolled into one function per nesting level.
#define SPLINE_LEVEL(NAME, NEXT)                                               \
float NAME(int n, const float *vals)                                          \
{                                                                             \
    if (SPL_LEN[n] == 1) return SPL_LOC[n][0];                                \
    float f = vals[SPL_TYP[n]];                                               \
    int last = SPL_LEN[n] - 1;                                                \
    if (f <= SPL_LOC[n][0]) {                                                 \
        float v = NEXT(SPL_CH[n][0], vals);                                   \
        return SPL_DER[n][0] == 0 ? v : v + SPL_DER[n][0] * (f - SPL_LOC[n][0]); \
    }                                                                         \
    if (f >= SPL_LOC[n][last]) {                                              \
        float v = NEXT(SPL_CH[n][last], vals);                                \
        return SPL_DER[n][last] == 0 ? v                                      \
            : v + SPL_DER[n][last] * (f - SPL_LOC[n][last]);                  \
    }                                                                         \
    int i = 1;                                                                \
    while (i < last && !(f < SPL_LOC[n][i])) i++;                             \
    float g = SPL_LOC[n][i-1], h = SPL_LOC[n][i];                             \
    float a = NEXT(SPL_CH[n][i-1], vals), b = NEXT(SPL_CH[n][i], vals);       \
    float dh = h - g, db = b - a;                                             \
    float k = (f - g) / dh;                                                   \
    float p = SPL_DER[n][i-1] * dh - db;                                      \
    float q = -SPL_DER[n][i] * dh + db;                                       \
    float l1 = a + k * (b - a);                                               \
    float l2 = p + k * (q - p);                                               \
    return l1 + k * (1.0f - k) * l2;                                          \
}

float spline_leaf(int n, const float *vals) { (void) vals; return SPL_LOC[n][0]; }
SPLINE_LEVEL(spline5, spline_leaf)
SPLINE_LEVEL(spline4, spline5)
SPLINE_LEVEL(spline3, spline4)
SPLINE_LEVEL(spline2, spline3)
SPLINE_LEVEL(spline1, spline2)
SPLINE_LEVEL(spline0, spline1)

// ---------------------------------------------------------------- biome tree
// box[12*o + 2*d + {0,1}] = parameter range of child slot o in dimension d
inline ulong box_dist(const int v[6], __global const short *box, uint o)
{
    __global const short *b = box + 12 * o;
    ulong s = 0;
    for (int d = 0; d < 6; d++)
    {
        int m = max(max(v[d] - (int)b[2*d+1], (int)b[2*d] - v[d]), 0);
        s += (ulong)((uint)m * (uint)m);
    }
    return s;
}

inline ulong box_dist_l(const long v[6], __global const short *box, uint o)
{
    __global const short *b = box + 12 * o;
    ulong s = 0;
    for (int d = 0; d < 6; d++)
    {
        long m = max(max(v[d] - (long)b[2*d+1], (long)b[2*d] - v[d]), 0L);
        s += (ulong)(m * m);
    }
    return s;
}

// Iterative form of cubiomes' get_resulting_node(): same visiting order and
// comparisons (child distances are pure, so computing them on visit is equal).
int tree_search(const long vl[6], __global const uchar *isleaf, __global const uchar *nch,
                __global const uint *first, __global const ushort *child,
                __global const short *box)
{
    int v[6];
    int small = 1;
    for (int d = 0; d < 6; d++)
    {   // 32-bit distances are exact while |v| <= 30000 (ranges are within int16)
        if (vl[d] < -30000 || vl[d] > 30000) small = 0;
        v[d] = (int) vl[d];
    }
    ulong ds = (ulong)-1;
    int leaf = 0;
    int sidx[TREE_MAX_DEPTH], sk[TREE_MAX_DEPTH], sp = 1;
    sidx[0] = 0; sk[0] = 0;
    while (sp > 0)
    {
        int fi = sp - 1;
        int idx = sidx[fi];
        int k = sk[fi];
        if (k >= nch[idx]) { sp--; continue; }
        sk[fi] = k + 1;
        uint o = first[idx] + k;
        ulong dk = small ? box_dist(v, box, o) : box_dist_l(vl, box, o);
        if (dk < ds)
        {
            int c = child[o];
            if (isleaf[c]) { ds = dk; leaf = c; }
            else { sidx[sp] = c; sk[sp] = 0; sp++; }
        }
    }
    return leaf;
}

// ---------------------------------------------------------------- biome query
int biome_at(int x, int y, int z, __local const OctPos *pos, __local const uchar *perm,
    __local const OctConst *ocs,
    __global const uchar *isleaf, __global const uchar *nch, __global const uint *first,
    __global const ushort *child, __global const short *box, __global const uchar *leafbiome)
{
    double px = x, pz = z;
    px += double_perlin(NP_SHIFT, pos, perm, ocs, 1, x, 0, z) * 4.0f;
    pz += double_perlin(NP_SHIFT, pos, perm, ocs, 2, z, x, 0) * 4.0f;
    float c = double_perlin(NP_CONT, pos, perm, ocs, 1, px, 0, pz);
    float e = double_perlin(NP_EROS, pos, perm, ocs, 1, px, 0, pz);
    float w = double_perlin(NP_WEIRD, pos, perm, ocs, 1, px, 0, pz);
    float vals[4] = { c, e, -3.0f * (fabs(fabs(w) - 0.6666667f) - 0.33333334f), w };
    float off = -0.50375f + spline0(0, vals);
    float grad = (float)(1.0 - (y * 4) / 128.0);
    float dep = grad + off;
    float t = double_perlin(NP_TEMP, pos, perm, ocs, 1, px, 0, pz);
    float h = double_perlin(NP_HUMID, pos, perm, ocs, 1, px, 0, pz);
    long v[6] = {
        (long)(10000.0f * t), (long)(10000.0f * h), (long)(10000.0f * c),
        (long)(10000.0f * e), (long)(10000.0f * dep), (long)(10000.0f * w),
    };
    return leafbiome[tree_search(v, isleaf, nch, first, child, box)];
}

// same test as f_biome_sampler() in src/search.cpp
inline int biome_included(int id)
{
    if (id < 128)
        return (int)((BIOME_FIND >> (id & 63)) & 1);
    return (int)((BIOME_FIND_M >> ((id - 128) & 63)) & 1);
}

// ---------------------------------------------------------------- condition
void wilson(double n, double p, double z, double *lo, double *hi)
{
    double s = z * z / n;
    double t = 1 / (1 + s);
    double w = t * (p + 0.5 * s);
    double d = t * z * sqrt((p * (1 - p) + 0.25 * s) / n) + (double) FLT_EPSILON;
    *lo = w - d;
    *hi = w + d;
}

__kernel __attribute__((reqd_work_group_size(WG_SIZE, 1, 1)))
void biome_filter(
    ulong seed0, uint nseeds,
    __global const uchar *isleaf, __global const uchar *nch, __global const uint *first,
    __global const ushort *child, __global const short *box, __global const uchar *leafbiome,
    __global uchar *result)
{
    __local OctPos pos[NOCT];
    __local uchar perm[NOCT * 256];
    __local OctConst ocs[NOCT];
    __local int px[WG_SIZE], py[WG_SIZE], pz[WG_SIZE], pid[WG_SIZE];
    __local int dec[WG_SIZE], hits[WG_SIZE], used[WG_SIZE];
    __local int rej;
    __local ulong rngnext;

    const uint lid = get_local_id(0);
    const uint grp = get_group_id(0), ngrp = get_num_groups(0);

    for (uint si = grp; si < nseeds; si += ngrp)
    {
        ulong seed = seed0 + si;

        // seeding: each work-item initializes some of the octaves
        Xoro xr;
        xSetSeed(&xr, seed);
        ulong xlo = xNextLong(&xr), xhi = xNextLong(&xr);
        for (int o = lid; o < NOCT; o += WG_SIZE)
        {
            int p = 0;
            while (p < 5 && o >= PARAM_BASE[p + 1]) p++;
            int rel = o - PARAM_BASE[p];
            int ab = rel >= PARAM_NOCT[p];
            int j = ab ? rel - PARAM_NOCT[p] : rel;
            Xoro pxr;
            pxr.lo = xlo ^ PARAM_MD5[p][0];
            pxr.hi = xhi ^ PARAM_MD5[p][1];
            ulong olo = xNextLong(&pxr), ohi = xNextLong(&pxr);
            if (ab) { olo = xNextLong(&pxr); ohi = xNextLong(&pxr); }
            int mi = OCT_MD5IDX[PARAM_BASE[p] / 2 + j];
            Xoro ox;
            ox.lo = olo ^ OCTAVE_MD5[mi][0];
            ox.hi = ohi ^ OCTAVE_MD5[mi][1];
            perlin_init(pos + o, perm + 256 * o, ocs + o, &ox);
        }
        barrier(CLK_LOCAL_MEM_FENCE);

        // Monte Carlo sampling in batches of WG_SIZE points (monteCarloBiomes)
        ulong rng = (seed ^ 0x5deece66dUL) & ((1UL << 48) - 1);
        double mb = 0, xb = 0;     // samples / successes before this batch
        uint i = 0;                // index of the first sample of this batch
        int ret = 1, fin = 0;
        const uint nall = (uint)RX_W * RY_H * RZ_D;
        while (!fin)
        {
            // sample positions: work-item k draws sample i+k via LCG jump-ahead
            // (each sample takes exactly 3 steps unless a draw is rejected)
            if (lid == 0) rej = 0;
            barrier(CLK_LOCAL_MEM_FENCE);
            {
                int k = lid, r = 0;
                ulong s1 = (JUMP_A[3*k+0] * rng + JUMP_C[3*k+0]) & ((1UL << 48) - 1);
                ulong s2 = (JUMP_A[3*k+1] * rng + JUMP_C[3*k+1]) & ((1UL << 48) - 1);
                ulong s3 = (JUMP_A[3*k+2] * rng + JUMP_C[3*k+2]) & ((1UL << 48) - 1);
                px[k] = jbound((int)((long)s1 >> 17), RX_W, &r);
                py[k] = jbound((int)((long)s2 >> 17), RY_H, &r);
                pz[k] = jbound((int)((long)s3 >> 17), RZ_D, &r);
                if (r && i + k < nall) rej = 1;
            }
            barrier(CLK_LOCAL_MEM_FENCE);
            if (rej)
            {   // rare: redraw this batch sequentially
                if (lid == 0)
                {
                    ulong r2 = rng;
                    for (int k = 0; k < WG_SIZE; k++)
                    {
                        px[k] = jnextInt(&r2, RX_W);
                        py[k] = jnextInt(&r2, RY_H);
                        pz[k] = jnextInt(&r2, RZ_D);
                    }
                    rngnext = r2;
                }
                barrier(CLK_LOCAL_MEM_FENCE);
                rng = rngnext;
            }
            else
            {
                rng = (JUMP_A[3*WG_SIZE-1] * rng + JUMP_C[3*WG_SIZE-1]) & ((1UL << 48) - 1);
            }

            // evaluate the sample: -1 outside the radius, else 1/0 for included/not
            {
                int k = lid, st = 0;
                if (i + k < nall)
                {
                    int x = RX0 + px[k], z = RZ0 + pz[k];
                    long dx = (long)x * 4, dz = (long)z * 4;
                    if (RMAXSQ && dx*dx + dz*dz >= RMAXSQ)
                        st = -1;
                    else
                        st = biome_included(biome_at(x, RY0 + py[k], z, pos, perm, ocs,
                                isleaf, nch, first, child, box, leafbiome));
                }
                pid[k] = st;
            }
            barrier(CLK_LOCAL_MEM_FENCE);

            // statistics after sample i+k, for all k in parallel
            {
                int k = lid;
                int xk = 0, mk = 0;
                for (int q = 0; q <= k; q++)
                {
                    xk += pid[q] == 1;
                    mk += pid[q] >= 0;
                }
                int d = 0;
                if (i + k >= nall)
                    d = 5;                  // past the end of the area
                else if (pid[k] >= 0)
                {
                    const double zscore = CONST_ZSCORE, wlo = CONST_WLO, whi = CONST_WHI;
                    const double coverage = CONST_COVERAGE;
                    double m = mb + (double) mk;
                    double x = xb + (double) xk;
                    double per_m = 1.0 / m;
                    double l, hh;
                    wilson(m, x * per_m, zscore, &l, &hh);
                    if (l - per_m > coverage) d = 1;
                    else if (hh + per_m < coverage) d = 2;
                    else if (hh - l < whi - wlo) d = (x * per_m > coverage) ? 3 : 4;
                }
                dec[k] = d;
                hits[k] = xk;
                used[k] = mk;
            }
            barrier(CLK_LOCAL_MEM_FENCE);
            // the first decision in sample order ends the test (as on the CPU)
            int kf = -1;
            for (int k = 0; k < WG_SIZE; k++)
                if (dec[k] != 0) { kf = k; break; }
            if (kf >= 0)
            {
                int d = dec[kf];
                if (d != 5)
                    ret = (d == 1 || d == 3) ? 1 : 0;
                fin = 1;                    // area exhausted: ret stays 1
            }
            else
            {
                mb += used[WG_SIZE - 1];
                xb += hits[WG_SIZE - 1];
                i += WG_SIZE;
            }
            barrier(CLK_LOCAL_MEM_FENCE);
        }
        if (lid == 0)
            result[si] = (uchar) ret;
        barrier(CLK_LOCAL_MEM_FENCE);
    }
}
