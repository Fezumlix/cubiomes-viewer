#ifndef PROFILER_H
#define PROFILER_H

#include <QString>
#include <cstdint>

/* Runs the conditions of a saved session on a single thread for a fixed
 * number of seeds (or seconds) and prints where the search time goes:
 * per condition the number of evaluations, pass rate, time per evaluation
 * and share of the total time, followed by a suggested condition order.
 * Returns the process exit code.
 */
int runProfiler(QString sessionpath, uint64_t maxseeds, double maxseconds);

#endif // PROFILER_H
