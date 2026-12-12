#include "profiler.h"

#include "searchthread.h"
#include "cubiomes/util.h"

#include <QFile>
#include <QTextStream>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <vector>

static void out(const QString& s)
{
    QByteArray b = s.toUtf8();
    fwrite(b.constData(), 1, b.size(), stdout);
    fflush(stdout);
}

static QString fmtTime(double sec)
{
    if (sec < 1e-3) return QString::asprintf("%.1f µs", sec * 1e6);
    if (sec < 1)    return QString::asprintf("%.2f ms", sec * 1e3);
    if (sec < 120)  return QString::asprintf("%.1f s", sec);
    if (sec < 7200) return QString::asprintf("%.1f min", sec / 60);
    if (sec < 2 * 86400) return QString::asprintf("%.1f h", sec / 3600);
    return QString::asprintf("%.1f days", sec / 86400);
}

// expected cost per seed of AND-ed independent conditions evaluated in order
static double expectedCost(const std::vector<int>& order, const std::vector<double>& cost,
                           const std::vector<double>& pass)
{
    double reach = 1, e = 0;
    for (int i : order)
    {
        e += reach * cost[i];
        reach *= pass[i];
    }
    return e;
}

int runProfiler(QString sessionpath, uint64_t maxseeds, double maxseconds)
{
    QFile file(sessionpath);
    if (!file.open(QFile::ReadOnly))
    {
        out(QString("Could not open session file: %1\n").arg(sessionpath));
        return 1;
    }
    QTextStream stream(&file);
    Session session;
    if (!session.load(nullptr, stream, true) || session.cv.empty())
    {
        out("The session file could not be loaded or defines no conditions.\n");
        return 1;
    }

    ConditionTree tree;
    QString err = tree.set(session.cv, session.wi.mc);
    SearchThreadEnv env;
    if (err.isEmpty())
        err = env.init(session.wi.mc, session.wi.large, tree);
    if (!err.isEmpty())
    {
        out("Failed to set up the search: " + err + "\n");
        return 1;
    }
    std::atomic_bool stop(false);
    env.stop = &stop;

    const size_t ncond = env.condtree.condvec.size();
    std::vector<CondProfile> prof[3];
    for (auto& v : prof)
        v.assign(ncond, CondProfile{0, 0, 0});
    env.prof = prof;

    out(QString("Profiling session \"%1\"\n").arg(sessionpath));
    out(QString("MC %1%2, %3 conditions, single thread, starting at seed %4\n")
        .arg(mc2str(session.wi.mc)).arg(session.wi.large ? " (large biomes)" : "")
        .arg(session.cv.size()).arg((qlonglong) session.sc.startseed));
    if (maxseeds)
        out(QString("Testing %1 seeds...\n").arg(maxseeds));
    else
        out(QString("Testing seeds for %1 seconds...\n").arg(maxseconds));

    // the profiler tests consecutive 64-bit seeds, like an incremental search
    Pos origin = {0, 0};
    uint64_t seed = session.sc.startseed;
    uint64_t n = 0, matches = 0;
    auto t0 = std::chrono::steady_clock::now();
    double elapsed = 0;
    for (;;)
    {
        env.setSeed(seed);
        if (testTreeAt(origin, &env, PASS_FULL_64, nullptr) == COND_OK)
            matches++;
        seed++;
        n++;
        if ((n & 15) == 0 || maxseeds)
        {
            elapsed = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
            if (maxseeds ? n >= maxseeds : elapsed >= maxseconds)
                break;
        }
    }
    elapsed = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();

    double tcond = 0;
    for (auto& v : prof)
        for (auto& p : v)
            tcond += p.ns * 1e-9;

    out(QString("\nSeeds tested: %1 in %2 (%3 seeds/s on one thread), matches: %4\n")
        .arg(n).arg(fmtTime(elapsed)).arg(n / elapsed, 0, 'f', 1).arg(matches));
    if (matches)
        out(QString("Time per match: %1 on one thread\n").arg(fmtTime(elapsed / matches)));
    out(QString("Time outside of conditions (seed loop, setup): %1 %\n\n")
        .arg(100 * (elapsed - tcond) / elapsed, 0, 'f', 1));

    // per-condition table (time of the fast 48-bit pre-check is listed separately)
    out("  Condition                                                        "
        "  calls   passed     per call   total share\n");
    for (size_t id = 1; id < ncond; id++)
    {
        const Condition& c = env.condtree.condvec[id];
        if (c.type == 0)
            continue;
        const CondProfile& p = prof[PASS_FULL_64][id];
        const CondProfile& f = prof[PASS_FAST_48][id];
        QString name = c.summary(false).simplified();
        if (name.size() > 64) name = name.left(61) + "...";
        double t = (p.ns + f.ns) * 1e-9;
        out(QString("  %1 %2 %3 %4 %5 %\n")
            .arg(name, -64)
            .arg(p.calls, 7)
            .arg(p.calls ? QString::asprintf("%6.2f %%", 100.0 * p.passed / p.calls) : QString("      -"), 8)
            .arg(p.calls ? fmtTime(p.ns * 1e-9 / p.calls) : QString("-"), 12)
            .arg(100 * t / elapsed, 9, 'f', 1));
    }

    // suggested order: only for a plain AND list of independent root conditions
    const std::vector<char>& root = env.condtree.references[0];
    bool flat = root.size() > 1;
    for (int id : root)
        if (!env.condtree.references[id].empty() || env.condtree.condvec[id].type == F_LUA)
            flat = false;
    if (!flat)
    {
        out("\n(No order suggestion: the conditions are nested or use scripts.)\n");
        return 0;
    }

    std::vector<double> cost(ncond, 0), pass(ncond, 1);
    for (int id : root)
    {
        const CondProfile& p = prof[PASS_FULL_64][id];
        if (p.calls == 0)
        {
            out("\n(No order suggestion: some conditions were never reached - test more seeds.)\n");
            return 0;
        }
        cost[id] = p.ns * 1e-9 / p.calls;
        pass[id] = (double) p.passed / p.calls;
    }
    std::vector<int> cur(root.begin(), root.end());
    std::vector<int> best = cur;
    // classic result for AND chains: ascending cost / (1 - pass rate)
    std::stable_sort(best.begin(), best.end(), [&](int a, int b) {
        double ka = pass[a] >= 1 ? 1e300 : cost[a] / (1 - pass[a]);
        double kb = pass[b] >= 1 ? 1e300 : cost[b] / (1 - pass[b]);
        return ka < kb;
    });
    double ec = expectedCost(cur, cost, pass);
    double eb = expectedCost(best, cost, pass);
    if (best == cur || eb >= ec * 0.97)
    {
        out("\nThe current condition order is already (close to) optimal.\n");
        return 0;
    }
    out("\nSuggested order (cheap and selective conditions first):\n");
    for (int id : best)
        out(QString("  [%1] %2\n").arg(id, 2, 10, QChar('0'))
            .arg(env.condtree.condvec[id].summary(false).simplified()));
    out(QString("Estimated speed-up: %1x (%2 -> %3 per seed). Reorder the conditions in the\n"
                "condition list (their position, not their numbers, decides the order).\n")
        .arg(ec / eb, 0, 'f', 2).arg(fmtTime(ec)).arg(fmtTime(eb)));
    return 0;
}
