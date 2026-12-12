"""For every scale-4 biome mismatch vs the oracle, check whether oracle and cubiomes
biomes are tied (equal climate distance) according to the 26.4 parameter list."""
import glob, json, os, re, struct, subprocess, sys, collections

O, CB, REPORT = sys.argv[1], os.path.abspath(sys.argv[2]), sys.argv[3]
env = dict(os.environ)
if os.environ.get('MCU_RUNTIME_PATH'):  # e.g. C:\\msys64\\ucrt64\\bin for MinGW builds
    env['PATH'] = os.environ['MCU_RUNTIME_PATH'] + os.pathsep + env['PATH']
keys = ('temperature', 'humidity', 'continentalness', 'erosion', 'depth', 'weirdness')


def q(x):
    xf = struct.unpack('<f', struct.pack('<f', x))[0]
    return int(struct.unpack('<f', struct.pack('<f', xf * 10000.0))[0])


entries = []
for e in json.load(open(REPORT))['biomes']:
    p = e['parameters']
    rng = []
    for k in keys:
        v = p[k]
        a, b = (v, v) if not isinstance(v, list) else v
        rng.append((q(a), q(b)))
    entries.append((rng, q(p['offset']), e['biome'].split(':')[1]))


def best_dist(np_, biome):
    best = None
    for rng, off, b in entries:
        if b != biome:
            continue
        dist = off * off
        for i in range(6):
            lo, hi = rng[i]
            v = np_[i]
            dd = v - hi if v > hi else lo - v if v < lo else 0
            dist += dd * dd
        best = dist if best is None or dist < best else best
    return best


stats = collections.Counter()
for f in sorted(glob.glob(os.path.join(O, 'seed_*', 'biomes_s4_*.txt'))):
    lines = open(f).read().split('\n')
    hdr = lines[0]
    if 'preset=normal' not in hdr or 'dim=overworld' not in hdr:
        continue
    p = dict(re.findall(r'(\w+)=(-?\w+)', hdr))
    seed, y = p['seed'], int(p['y'])
    x0, z0, w, h, step = (int(p[k]) for k in ('x0', 'z0', 'w', 'h', 'step'))
    ref = {}
    for l in lines[1:]:
        if l and not l.startswith('#'):
            t = l.split()
            ref[(int(t[0]), int(t[1]))] = t[2].split(':', 1)[1]
    out = subprocess.run([CB, 'biomes', seed, '4', str(y >> 2), str(x0), str(z0), str(w), str(h), str(step)],
                         capture_output=True, text=True, env=env).stdout
    for l in out.split('\n'):
        if not l:
            continue
        x, z, b = l.split()
        k = (int(x), int(z))
        if k not in ref or ref[k] == b:
            continue
        cg = subprocess.run([CB, 'climategrid', seed, str(y), x, z, '1', '1', '1'],
                            capture_output=True, text=True, env=env).stdout.split()
        np_ = [int(v) for v in cg[2:8]]
        da, db = best_dist(np_, ref[k]), best_dist(np_, b)
        stats['tie' if da == db else 'NOT-TIE'] += 1
        if da != db and stats['NOT-TIE'] <= 5:
            print('not tie', f, k, ref[k], da, b, db)
print(dict(stats))
