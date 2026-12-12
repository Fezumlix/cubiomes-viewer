"""Compare quantized climate (oracle climategrid vs cubiomes cb climategrid) per parameter.
usage: cmpclimate.py <version> <cb.exe> <seed> <blockY> <qx0> <qz0> <w> <h> <step>
"""
import os, subprocess, sys

version, cb = sys.argv[1], os.path.abspath(sys.argv[2])
args = sys.argv[3:]
env = dict(os.environ)
if os.environ.get('MCU_RUNTIME_PATH'):  # e.g. C:\\msys64\\ucrt64\\bin for MinGW builds
    env['PATH'] = os.environ['MCU_RUNTIME_PATH'] + os.pathsep + env['PATH']
run_py = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'oracle', 'run.py')
ref_out = subprocess.run([sys.executable, run_py, version, 'climategrid'] + args + ['normal'],
                         capture_output=True, text=True).stdout
cb_out = subprocess.run([cb, 'climategrid'] + args, capture_output=True, text=True, env=env).stdout


def parse(s):
    d = {}
    for l in s.split('\n'):
        if not l or l.startswith('#'):
            continue
        t = l.split()
        if len(t) != 8:
            continue
        d[(int(t[0]), int(t[1]))] = [int(v) for v in t[2:]]
    return d


r, c = parse(ref_out), parse(cb_out)
names = ['temp', 'humid', 'cont', 'eros', 'depth', 'weird']
mism = [0] * 6
ex = [[] for _ in range(6)]
n = 0
for k in r:
    if k not in c:
        continue
    n += 1
    for i in range(6):
        if r[k][i] != c[k][i]:
            mism[i] += 1
            if len(ex[i]) < 3:
                ex[i].append((k, r[k][i], c[k][i]))
print('points', n, ' '.join('%s=%d' % (names[i], mism[i]) for i in range(6)))
for i in range(6):
    if ex[i]:
        print('  ', names[i], ex[i])
