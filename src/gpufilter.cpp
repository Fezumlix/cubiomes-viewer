#include "gpufilter.h"

#include "clapi.h"

#include "cubiomes/biomenoise.h"
#include "cubiomes/generator.h"
#include "cubiomes/finders.h"
#include "cubiomes/tables/btree263.h"
#include "cubiomes/tables/btree264.h"

#include <QFile>
#include <QLibrary>
#include <QMutexLocker>

#include <cmath>
#include <cstdarg>
#include <cstring>

extern "C" {
double inverf(double x);
void wilson(double n, double p, double z, double *lo, double *hi);
}

// ---------------------------------------------------------------- OpenCL loader

template <class T>
static bool resolve(QLibrary& lib, T& fn, const char *name)
{
    fn = reinterpret_cast<T>(lib.resolve(name));
    return fn != nullptr;
}

const ClApi *ClApi::get()
{
    static ClApi api;
    static int state = 0; // 0: untried, 1: loaded, -1: unavailable
    static QMutex mutex;
    QMutexLocker locker(&mutex);
    if (state)
        return state > 0 ? &api : nullptr;
    state = -1;

    static QLibrary lib;
#if defined(Q_OS_MACOS)
    lib.setFileName("/System/Library/Frameworks/OpenCL.framework/OpenCL");
#else
    lib.setFileName("OpenCL");
#endif
    if (!lib.load())
    {
#if !defined(_WIN32) && !defined(Q_OS_MACOS)
        lib.setFileNameAndVersion("OpenCL", 1);
        if (!lib.load())
#endif
        return nullptr;
    }
#define RESOLVE(f) \
    if (!resolve(lib, api.f, "cl" #f)) return nullptr;
    RESOLVE(GetPlatformIDs)
    RESOLVE(GetPlatformInfo)
    RESOLVE(GetDeviceIDs)
    RESOLVE(GetDeviceInfo)
    RESOLVE(CreateContext)
    RESOLVE(CreateCommandQueue)
    RESOLVE(CreateProgramWithSource)
    RESOLVE(BuildProgram)
    RESOLVE(GetProgramBuildInfo)
    RESOLVE(CreateKernel)
    RESOLVE(CreateBuffer)
    RESOLVE(SetKernelArg)
    RESOLVE(EnqueueNDRangeKernel)
    RESOLVE(EnqueueReadBuffer)
    RESOLVE(ReleaseMemObject)
    RESOLVE(ReleaseKernel)
    RESOLVE(ReleaseProgram)
    RESOLVE(ReleaseCommandQueue)
    RESOLVE(ReleaseContext)
#undef RESOLVE
    state = 1;
    return &api;
}

// ---------------------------------------------------------------- kernel constants

enum { WG_SIZE = 64, MAX_CHUNK = 1 << 16, TREE_MAX_CHILDREN = 32 };

// per climate parameter (cubiomes order: temperature, humidity, continentalness,
// erosion, shift, weirdness) for normal-size worlds, as in init_climate_seed()
static const uint64_t PARAM_MD5[6][2] = {
    {0x5c7e6b29735f0d7f, 0xf7d86f1bbc734988}, // minecraft:temperature
    {0x81bb4d22e8dc168e, 0xf1c8b4bea16303cd}, // minecraft:vegetation
    {0x83886c9d0ae3a662, 0xafa638a61b42e8ad}, // minecraft:continentalness
    {0xd02491e6058f6fd8, 0x4792512c94c17a80}, // minecraft:erosion
    {0x080518cf6af25384, 0x3f3dfb40a54febd5}, // minecraft:offset
    {0xefc8ef4d36102b34, 0x1beeeb324a0f24ea}, // minecraft:ridge
};
static const double PARAM_AMPS[6][9] = {
    {1.5, 0, 1, 0, 0, 0}, {1, 1, 0, 0, 0, 0}, {1, 1, 2, 2, 2, 1, 1, 1, 1},
    {1, 1, 0, 1, 1}, {1, 1, 1, 0}, {1, 2, 1, 0, 0, 0},
};
static const int PARAM_OMIN[6] = {-10, -8, -9, -9, -3, -7};
static const int PARAM_LEN[6] = {6, 6, 9, 5, 4, 6};
// md5 of "octave_-12" .. "octave_0", as in xOctaveInit()
static const uint64_t OCTAVE_MD5[13][2] = {
    {0xb198de63a8012672, 0x7b84cad43ef7b5a8}, {0x0fd787bfbc403ec3, 0x74a4a31ca21b48b8},
    {0x36d326eed40efeb2, 0x5be9ce18223c636a}, {0x082fe255f8be6631, 0x4e96119e22dedc81},
    {0x0ef68ec68504005e, 0x48b6bf93a2789640}, {0xf11268128982754f, 0x257a1d670430b0aa},
    {0xe51c98ce7d1de664, 0x5f9478a733040c45}, {0x6d7b49e7e429850a, 0x2e3063c622a24777},
    {0xbd90d5377ba1b762, 0xc07317d419a7548d}, {0x53d39c6752dac858, 0xbcd1c5a80ab65b3e},
    {0xb4a24d7a84e7677b, 0x023ff9668e89b5c4}, {0xdffa22b534c5f608, 0xb9b67517d3665ca9},
    {0xd50708086cef4d7c, 0x6e1651ecc7f43309},
};

static void appendf(QByteArray& b, const char *fmt, ...)
{
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    b.append(buf);
}

// Flattened biome tree, laid out like cubiomes' FlatTree (same traversal).
struct GpuTree
{
    std::vector<uint8_t> isleaf, nch, leafbiome;
    std::vector<uint32_t> first;
    std::vector<uint16_t> child;
    std::vector<int16_t> box; // [slot][6][lo,hi]
    int height = 0;
};

static bool tree_visit(const BiomeTree *bt, int idx, int depth, std::vector<int8_t>& seen,
                       GpuTree& t, std::vector<std::vector<uint16_t>>& ch, int level)
{
    if (idx < 0 || (uint32_t) idx >= bt->len || level > 30)
        return false;
    if (seen[idx] >= 0)
        return seen[idx] == depth;
    seen[idx] = (int8_t) depth;
    if (level + 1 > t.height)
        t.height = level + 1;
    if (bt->steps[depth] == 0)
    {
        t.isleaf[idx] = 1;
        return true;
    }
    uint32_t step;
    do { step = bt->steps[depth]; depth++; } while (idx + step >= bt->len);
    uint16_t inner = bt->nodes[idx] >> 48;
    for (uint32_t i = 0; i < bt->order; i++)
    {
        if (ch[idx].size() >= TREE_MAX_CHILDREN)
            return false;
        ch[idx].push_back(inner);
        if (!tree_visit(bt, inner, depth, seen, t, ch, level + 1))
            return false;
        inner += step;
        if (inner >= bt->len)
            break;
    }
    t.nch[idx] = (uint8_t) ch[idx].size();
    return true;
}

static bool build_tree(int mc, GpuTree& t)
{
    static const BiomeTree t263 = { btree263_steps, &btree263_param[0][0], btree263_nodes,
        btree263_order, sizeof(btree263_nodes) / sizeof(uint64_t) };
    static const BiomeTree t264 = { btree264_steps, &btree264_param[0][0], btree264_nodes,
        btree264_order, sizeof(btree264_nodes) / sizeof(uint64_t) };
    const BiomeTree *bt = mc >= MC_26_4 ? &t264 : &t263;
    uint32_t len = bt->len;
    std::vector<int8_t> seen(len, -1);
    std::vector<std::vector<uint16_t>> ch(len);
    t.isleaf.assign(len, 0);
    t.nch.assign(len, 0);
    t.leafbiome.assign(len, 0);
    t.first.assign(len, 0);
    if (!tree_visit(bt, 0, 0, seen, t, ch, 0))
        return false;
    uint32_t total = 0;
    for (uint32_t i = 0; i < len; i++)
    {
        t.first[i] = total;
        total += t.nch[i];
        t.leafbiome[i] = (bt->nodes[i] >> 48) & 0xFF;
    }
    t.child.assign(total + 1, 0);
    t.box.assign(12 * (total + 1), 0);
    for (uint32_t i = 0; i < len; i++)
    {
        for (uint32_t k = 0; k < t.nch[i]; k++)
        {
            uint32_t c = ch[i][k], o = t.first[i] + k;
            t.child[o] = (uint16_t) c;
            for (int dm = 0; dm < 6; dm++)
            {
                uint32_t p = (bt->nodes[c] >> 8*dm) & 0xFF;
                int32_t lo = bt->param[2*p], hi = bt->param[2*p + 1];
                if (lo < -32768 || hi > 32767)
                    return false;
                t.box[12*o + 2*dm + 0] = (int16_t) lo;
                t.box[12*o + 2*dm + 1] = (int16_t) hi;
            }
        }
    }
    return true;
}

// spline nodes in pre-order, deduplicated by pointer
static int spline_id(std::vector<const Spline*>& nodes, const Spline *s, int depth, int *maxdepth)
{
    for (size_t i = 0; i < nodes.size(); i++)
        if (nodes[i] == s) return (int) i;
    int id = (int) nodes.size();
    nodes.push_back(s);
    if (depth > *maxdepth)
        *maxdepth = depth;
    if (s->len > 1)
        for (int i = 0; i < s->len; i++)
            spline_id(nodes, s->val[i], depth + 1, maxdepth);
    return id;
}

// generated constants that precede the kernel source
static bool gen_constants(int mc, const Condition& c, const GpuTree& tree,
                          QByteArray& b, int *noct, QString *err)
{
    Generator g;
    setupGenerator(&g, mc, 0);
    applySeed(&g, DIM_OVERWORLD, 0); // octave amplitudes and lacunarities are seed-independent

    int base = 0, nidx = 0;
    int pbase[6], pnoct[6], md5idx[64];
    double lac[64];
    float amp[64];
    for (int p = 0; p < 6; p++)
    {
        const DoublePerlinNoise *dp = &g.bn.climate[p];
        int n = 0;
        for (int i = 0; i < PARAM_LEN[p]; i++)
        {
            if (PARAM_AMPS[p][i] == 0) continue;
            if (n >= dp->octA.octcnt || nidx + n >= 64) { *err = "unexpected noise layout"; return false; }
            md5idx[nidx + n] = 12 + PARAM_OMIN[p] + i;
            lac[nidx + n] = dp->octA.octaves[n].lacunarity;
            amp[nidx + n] = (float)(dp->amplitude * dp->octA.octaves[n].amplitude);
            n++;
        }
        if (n != dp->octA.octcnt) { *err = "unexpected noise layout"; return false; }
        pbase[p] = base;
        pnoct[p] = n;
        base += 2 * n;
        nidx += n;
    }
    *noct = base;

    // area and statistics exactly as testCondAt() / monteCarloBiomes()
    int x1, z1, x2, z2;
    int64_t rmaxsq = 0;
    if (c.rmax > 0)
    {
        int r = c.rmax - 1;
        x1 = -r; z1 = -r; x2 = r; z2 = r;
        rmaxsq = (int)((int64_t) r * r + 1);
    }
    else
    {
        x1 = c.x1; z1 = c.z1; x2 = c.x2; z2 = c.z2;
    }
    int rx1 = x1 >> 2, rz1 = z1 >> 2, rx2 = x2 >> 2, rz2 = z2 >> 2;
    int w = rx2 - rx1 + 1, h = rz2 - rz1 + 1;
    if (w <= 0 || h <= 0) { *err = "empty area"; return false; }
    double coverage = c.converage, confidence = c.confidence;
    double zscore = sqrt(2.0) * inverf(confidence);
    size_t n = (size_t) w * h;
    double wn = zscore * sqrt(n);
    if (n < 4 * wn) { *err = "area too small (the CPU samples it without repetition)"; return false; }
    double wlo, whi;
    wilson(wn, coverage, zscore, &wlo, &whi);

    appendf(b, "#define WG_SIZE %d\n#define NOCT %d\n#define TREE_MAX_DEPTH %d\n",
        WG_SIZE, base, tree.height + 1);
    appendf(b, "#define NP_TEMP %d\n#define NP_HUMID %d\n#define NP_CONT %d\n#define NP_EROS %d\n"
               "#define NP_SHIFT %d\n#define NP_WEIRD %d\n",
        NP_TEMPERATURE, NP_HUMIDITY, NP_CONTINENTALNESS, NP_EROSION, NP_SHIFT, NP_WEIRDNESS);
    appendf(b, "#define CONST_ZSCORE %a\n#define CONST_WLO %a\n#define CONST_WHI %a\n"
               "#define CONST_COVERAGE %a\n", zscore, wlo, whi, coverage);
    appendf(b, "#define RX0 %d\n#define RY0 %d\n#define RZ0 %d\n#define RX_W %d\n#define RY_H 1\n"
               "#define RZ_D %d\n#define RMAXSQ %lldL\n", rx1, c.y >> 2, rz1, w, h, (long long) rmaxsq);
    appendf(b, "#define BIOME_FIND 0x%llxUL\n#define BIOME_FIND_M 0x%llxUL\n",
        (unsigned long long) c.biomeToFind, (unsigned long long) c.biomeToFindM);

    {   // java.util.Random jump-ahead: s_j = A_j * s + C_j (mod 2^48), j = 1..3*WG_SIZE
        const uint64_t M = (1ULL << 48) - 1, LA = 0x5deece66dULL, LC = 0xb;
        uint64_t A = 1, C = 0;
        std::vector<uint64_t> cs;
        b.append("__constant ulong JUMP_A[] = {");
        for (int j = 0; j < 3 * WG_SIZE; j++)
        {
            A = (A * LA) & M;
            C = (C * LA + LC) & M;
            appendf(b, "0x%llxUL,", (unsigned long long) A);
            cs.push_back(C);
        }
        b.append("};\n__constant ulong JUMP_C[] = {");
        for (uint64_t v : cs)
            appendf(b, "0x%llxUL,", (unsigned long long) v);
        b.append("};\n");
    }
    b.append("__constant ulong PARAM_MD5[6][2] = {");
    for (int p = 0; p < 6; p++)
        appendf(b, "{0x%llxUL,0x%llxUL},", (unsigned long long) PARAM_MD5[p][0],
            (unsigned long long) PARAM_MD5[p][1]);
    b.append("};\n__constant ulong OCTAVE_MD5[13][2] = {");
    for (int i = 0; i < 13; i++)
        appendf(b, "{0x%llxUL,0x%llxUL},", (unsigned long long) OCTAVE_MD5[i][0],
            (unsigned long long) OCTAVE_MD5[i][1]);
    b.append("};\n__constant int PARAM_BASE[6] = {");
    for (int p = 0; p < 6; p++) appendf(b, "%d,", pbase[p]);
    b.append("};\n__constant int PARAM_NOCT[6] = {");
    for (int p = 0; p < 6; p++) appendf(b, "%d,", pnoct[p]);
    b.append("};\n__constant int OCT_MD5IDX[] = {");
    for (int i = 0; i < nidx; i++) appendf(b, "%d,", md5idx[i]);
    b.append("};\n__constant double OCT_LAC[] = {");
    for (int i = 0; i < nidx; i++) appendf(b, "%a,", lac[i]);
    b.append("};\n__constant float OCT_AMP[] = {");
    for (int i = 0; i < nidx; i++) appendf(b, "%af,", (double) amp[i]);
    b.append("};\n");

    // the offset spline as built by cubiomes for this version
    std::vector<const Spline*> spl;
    int maxdepth = 0;
    spline_id(spl, g.bn.sp, 0, &maxdepth);
    if (maxdepth > 6) { *err = "unexpected spline depth"; return false; }
    int ns = (int) spl.size();
    appendf(b, "__constant int SPL_LEN[%d] = {", ns);
    for (const Spline *s : spl) appendf(b, "%d,", s->len);
    appendf(b, "};\n__constant int SPL_TYP[%d] = {", ns);
    for (const Spline *s : spl) appendf(b, "%d,", s->len > 1 ? s->typ : 0);
    appendf(b, "};\n__constant float SPL_LOC[%d][12] = {", ns);
    for (const Spline *s : spl)
    {
        b.append("{");
        if (s->len == 1)
            appendf(b, "%af", (double) ((const FixSpline*) s)->val);
        else
            for (int k = 0; k < s->len; k++) appendf(b, "%af,", (double) s->loc[k]);
        b.append("},");
    }
    appendf(b, "};\n__constant float SPL_DER[%d][12] = {", ns);
    for (const Spline *s : spl)
    {
        b.append("{");
        if (s->len == 1) b.append("0");
        else for (int k = 0; k < s->len; k++) appendf(b, "%af,", (double) s->der[k]);
        b.append("},");
    }
    appendf(b, "};\n__constant int SPL_CH[%d][12] = {", ns);
    for (const Spline *s : spl)
    {
        b.append("{");
        if (s->len == 1) b.append("0");
        else for (int k = 0; k < s->len; k++) appendf(b, "%d,", spline_id(spl, s->val[k], 0, &maxdepth));
        b.append("},");
    }
    b.append("};\n");
    return true;
}

// ---------------------------------------------------------------- filter

struct GpuBiomeFilter::Impl
{
    const ClApi *cl = nullptr;
    cl_context ctx = nullptr;
    cl_command_queue queue = nullptr;
    cl_program prog = nullptr;
    cl_kernel kern = nullptr;
    cl_mem bufs[7] = {};  // isleaf, nch, first, child, box, leafbiome, result
    size_t groups = 0;
};

GpuBiomeFilter::~GpuBiomeFilter()
{
    if (!d)
        return;
    const ClApi *cl = d->cl;
    for (cl_mem m : d->bufs)
        if (m) cl->ReleaseMemObject(m);
    if (d->kern) cl->ReleaseKernel(d->kern);
    if (d->prog) cl->ReleaseProgram(d->prog);
    if (d->queue) cl->ReleaseCommandQueue(d->queue);
    if (d->ctx) cl->ReleaseContext(d->ctx);
    delete d;
}

std::shared_ptr<GpuBiomeFilter> GpuBiomeFilter::create(
    int mc, int large, const ConditionTree& tree, QString *info)
{
    if (mc < MC_26_3) { *info = "the GPU filter supports 26.3 and newer"; return nullptr; }
    if (large) { *info = "the GPU filter does not support large biomes"; return nullptr; }
    if (tree.references.empty()) { *info = "no conditions"; return nullptr; }

    // a top-level "Biome samples" condition (part of the AND of the search)
    const Condition *cond = nullptr;
    for (char id : tree.references[0])
    {
        const Condition& c = tree.condvec[(int) id];
        if (c.type == F_BIOME_SAMPLE && c.confidence > 0 && c.confidence < 1 &&
            c.converage > 0 && c.converage <= 1)
        {
            cond = &c;
            break;
        }
    }
    if (!cond) { *info = "no top-level \"Biome samples\" condition"; return nullptr; }
    if (!ClApi::get()) { *info = "OpenCL is not available"; return nullptr; }

    std::shared_ptr<GpuBiomeFilter> f(new GpuBiomeFilter());
    QString err;
    if (!f->init(mc, *cond, &err))
    {
        *info = err;
        return nullptr;
    }
    *info = QString("GPU: %1 (condition %2)").arg(f->devname).arg(cond->save);
    return f;
}

bool GpuBiomeFilter::init(int mc, const Condition& cond, QString *err)
{
    d = new Impl();
    const ClApi *cl = d->cl = ClApi::get();

    // the GPU with the most compute units that supports double precision
    cl_platform_id plats[16];
    cl_uint np = 0;
    if (cl->GetPlatformIDs(16, plats, &np) != CL_SUCCESS || np == 0)
        { *err = "no OpenCL platform"; return false; }
    cl_device_id dev = nullptr;
    cl_uint bestcu = 0;
    for (cl_uint i = 0; i < np && i < 16; i++)
    {
        cl_device_id devs[16];
        cl_uint nd = 0;
        if (cl->GetDeviceIDs(plats[i], CL_DEVICE_TYPE_GPU, 16, devs, &nd) != CL_SUCCESS)
            continue;
        for (cl_uint j = 0; j < nd && j < 16; j++)
        {
            char ext[8192] = {0};
            cl_uint cu = 0;
            cl_ulong lmem = 0;
            cl->GetDeviceInfo(devs[j], CL_DEVICE_EXTENSIONS, sizeof(ext) - 1, ext, nullptr);
            cl->GetDeviceInfo(devs[j], CL_DEVICE_MAX_COMPUTE_UNITS, sizeof(cu), &cu, nullptr);
            cl->GetDeviceInfo(devs[j], CL_DEVICE_LOCAL_MEM_SIZE, sizeof(lmem), &lmem, nullptr);
            if (!strstr(ext, "cl_khr_fp64") || lmem < 32 * 1024)
                continue;
            if (cu > bestcu)
            {
                bestcu = cu;
                dev = devs[j];
            }
        }
    }
    if (!dev) { *err = "no OpenCL GPU with double precision support"; return false; }
    char name[256] = {0};
    cl->GetDeviceInfo(dev, CL_DEVICE_NAME, sizeof(name) - 1, name, nullptr);
    devname = QString::fromUtf8(name).trimmed();

    GpuTree tree;
    if (!build_tree(mc, tree)) { *err = "unsupported biome tree"; return false; }
    QByteArray src;
    int noct = 0;
    if (!gen_constants(mc, cond, tree, src, &noct, err))
        return false;
    QFile kf(":/gpu/biomefilter.cl");
    if (!kf.open(QFile::ReadOnly)) { *err = "kernel source missing"; return false; }
    src.append(kf.readAll());

    cl_int e;
    d->ctx = cl->CreateContext(nullptr, 1, &dev, nullptr, nullptr, &e);
    if (e != CL_SUCCESS) { *err = QString("clCreateContext failed (%1)").arg(e); return false; }
    d->queue = cl->CreateCommandQueue(d->ctx, dev, 0, &e);
    if (e != CL_SUCCESS) { *err = QString("clCreateCommandQueue failed (%1)").arg(e); return false; }
    const char *srcp = src.constData();
    size_t srclen = (size_t) src.size();
    d->prog = cl->CreateProgramWithSource(d->ctx, 1, &srcp, &srclen, &e);
    if (e != CL_SUCCESS) { *err = QString("clCreateProgramWithSource failed (%1)").arg(e); return false; }
    // no -cl-mad-enable / -cl-fast-relaxed-math: the results must be IEEE exact
    e = cl->BuildProgram(d->prog, 1, &dev, "-cl-std=CL1.2", nullptr, nullptr);
    if (e != CL_SUCCESS)
    {
        char log[4096] = {0};
        cl->GetProgramBuildInfo(d->prog, dev, CL_PROGRAM_BUILD_LOG, sizeof(log) - 1, log, nullptr);
        *err = QString("kernel build failed: %1").arg(QString::fromUtf8(log).left(500));
        return false;
    }
    d->kern = cl->CreateKernel(d->prog, "biome_filter", &e);
    if (e != CL_SUCCESS) { *err = QString("clCreateKernel failed (%1)").arg(e); return false; }

    struct { const void *p; size_t n; } in[6] = {
        { tree.isleaf.data(), tree.isleaf.size() },
        { tree.nch.data(), tree.nch.size() },
        { tree.first.data(), tree.first.size() * 4 },
        { tree.child.data(), tree.child.size() * 2 },
        { tree.box.data(), tree.box.size() * 2 },
        { tree.leafbiome.data(), tree.leafbiome.size() },
    };
    for (int i = 0; i < 6; i++)
    {
        d->bufs[i] = cl->CreateBuffer(d->ctx, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR,
            in[i].n, (void*) in[i].p, &e);
        if (e != CL_SUCCESS) { *err = QString("clCreateBuffer failed (%1)").arg(e); return false; }
    }
    d->bufs[6] = cl->CreateBuffer(d->ctx, CL_MEM_WRITE_ONLY, MAX_CHUNK, nullptr, &e);
    if (e != CL_SUCCESS) { *err = QString("clCreateBuffer failed (%1)").arg(e); return false; }
    for (int i = 0; i < 6; i++)
        cl->SetKernelArg(d->kern, 2 + i, sizeof(cl_mem), &d->bufs[i]);
    cl->SetKernelArg(d->kern, 8, sizeof(cl_mem), &d->bufs[6]);
    d->groups = (size_t) bestcu * 16;
    return true;
}

bool GpuBiomeFilter::filter(uint64_t seed0, uint32_t n, uint8_t *pass)
{
    QMutexLocker locker(&mutex);
    const ClApi *cl = d->cl;
    for (uint32_t off = 0; off < n; off += MAX_CHUNK)
    {
        cl_ulong s0 = seed0 + off;
        cl_uint cnt = n - off < (uint32_t) MAX_CHUNK ? n - off : (cl_uint) MAX_CHUNK;
        size_t local = WG_SIZE;
        size_t groups = d->groups < cnt ? d->groups : cnt;
        size_t global = groups * WG_SIZE;
        if (cl->SetKernelArg(d->kern, 0, sizeof(s0), &s0) != CL_SUCCESS ||
            cl->SetKernelArg(d->kern, 1, sizeof(cnt), &cnt) != CL_SUCCESS ||
            cl->EnqueueNDRangeKernel(d->queue, d->kern, 1, nullptr, &global, &local,
                0, nullptr, nullptr) != CL_SUCCESS ||
            cl->EnqueueReadBuffer(d->queue, d->bufs[6], CL_TRUE, 0, cnt, pass + off,
                0, nullptr, nullptr) != CL_SUCCESS)
        {
            return false;
        }
    }
    return true;
}
