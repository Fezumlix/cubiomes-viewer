#!/usr/bin/env python3
"""Run the reference harness ("oracle") against the real, unobfuscated game code of a
fetched Minecraft version (26.1 or newer). The harness only calls the game's classes
at runtime; no game code is copied.

usage:
  run.py <version> <mode> <args...>      single query, output to stdout
  run.py <version> suite <outdir>        standard test suite (5 seeds) into <outdir>/seed_<S>/

modes (see src/Oracle.java):
  biomes <seed> <scale 1|4> <blockY> <x0> <z0> <w> <h> <step> [normal|large|amplified|nether|end]
  climate <seed> <x> <y> <z> [preset]
  climategrid <seed> <blockY> <qx0> <qz0> <w> <h> <step> [preset]
  structures <seed> <regionRadius> [overworld|nether|end|all]
  strongholds <seed>
  spawn <seed> [preset]

Uses the same MCU_WORK / MCU_JAVA settings as ../mcupdate.py. If a new version changes
the game's internal API, adapt src/Oracle.java (compile errors will point at it).
"""
import glob, os, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, '..'))
import mcupdate  # noqa: E402

SEEDS = ['0', '1', '42', '-4172144997902289642', '123456789']


def suite_lines(seed):
    d = 'seed_%s' % seed
    return [
        f'{d}/biomes_s4_y63_256.txt biomes {seed} 4 63 -128 -128 256 256 1 normal',
        f'{d}/biomes_s4_ym40_256.txt biomes {seed} 4 -40 -128 -128 256 256 1 normal',
        f'{d}/biomes_s4_y63_far_pm50000.txt biomes {seed} 4 63 -12500 -12500 33 33 781 normal',
        f'{d}/biomes_s4_y63_far_corner_p50000.txt biomes {seed} 4 63 12436 12436 32 32 2 normal',
        f'{d}/biomes_s4_y63_far_corner_m50000.txt biomes {seed} 4 63 -12564 -12564 32 32 2 normal',
        f'{d}/biomes_s1_y63_64.txt biomes {seed} 1 63 -32 -32 64 64 1 normal',
        f'{d}/biomes_nether_s4_y64_64.txt biomes {seed} 4 64 -32 -32 64 64 1 nether',
        f'{d}/structures_r20.txt structures {seed} 20 all',
        f'{d}/strongholds.json strongholds {seed}',
        f'{d}/spawn.json spawn {seed} normal',
    ]


def main():
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    version, rest = sys.argv[1], sys.argv[2:]

    class A:  # minimal stand-in for mcupdate's argparse namespace
        work = os.path.abspath(os.environ.get('MCU_WORK', os.path.join(HERE, '..', 'work')))
        java = None
        refresh = False

    cp = mcupdate.classpath(A, version)
    cls = os.path.join(A.work, 'oracle-classes', version)
    srcs = sorted(glob.glob(os.path.join(HERE, 'src', '*.java')))
    if not os.path.exists(cls) or max(os.path.getmtime(s) for s in srcs) > os.path.getmtime(cls):
        os.makedirs(cls, exist_ok=True)
        subprocess.run([mcupdate.javatool(A, 'javac'), '-nowarn', '-encoding', 'UTF-8', '-cp', cp,
                        '-d', cls] + srcs, check=True)
        os.utime(cls)
    java = [mcupdate.java_exe(A), '-Xmx4g', '-cp', cls + mcupdate.CP_SEP + cp, 'Oracle']

    if rest[0] == 'suite':
        out = os.path.abspath(rest[1])
        os.makedirs(out, exist_ok=True)
        batch = os.path.join(out, 'batch.txt')
        with open(batch, 'w') as f:
            for s in SEEDS:
                f.write('\n'.join(suite_lines(s)) + '\n')
        sys.exit(subprocess.run(java + ['batch', batch], cwd=out).returncode)
    # log4j writes its logs/ folder to the working directory: keep it in the work dir
    os.makedirs(os.path.join(A.work, 'oracle-run'), exist_ok=True)
    sys.exit(subprocess.run(java + rest, cwd=os.path.join(A.work, 'oracle-run')).returncode)


if __name__ == '__main__':
    main()
