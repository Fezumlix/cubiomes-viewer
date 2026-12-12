#ifndef GPUFILTER_H
#define GPUFILTER_H

#include "search.h"

#include <QMutex>
#include <QString>

#include <memory>
#include <vector>

/* GPU pre-filter for a top-level "Biome samples" condition (MC 26.3+).
 *
 * The OpenCL kernel evaluates the condition for a whole block of seeds with
 * results identical to testCondAt(). Since the condition is part of the
 * top-level AND of the search, a seed it rejects cannot match, and the search
 * only needs to run the full condition tree for the seeds it passes.
 *
 * filter() may be called from several search threads; calls are serialized.
 */
class GpuBiomeFilter
{
public:
    ~GpuBiomeFilter();

    /// Creates a filter for the search, or returns null (with the reason in
    /// *info) if the search or the system is not suitable. On success *info
    /// describes the device.
    static std::shared_ptr<GpuBiomeFilter> create(
        int mc, int large, const ConditionTree& tree, QString *info);

    /// Evaluates the condition for seeds [seed0, seed0+n); pass[i] is set to 1
    /// if seed0+i satisfies it. Returns false on a GPU error (the caller should
    /// then test the seeds on the CPU).
    bool filter(uint64_t seed0, uint32_t n, uint8_t *pass);

    QString deviceName() const { return devname; }

private:
    GpuBiomeFilter() = default;
    bool init(int mc, const Condition& cond, QString *err);

    QMutex mutex;
    QString devname;
    struct Impl;
    Impl *d = nullptr;
};

#endif // GPUFILTER_H
