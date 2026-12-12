"""Compare oracle biome grids (overworld, normal preset) with cubiomes (cb.exe)."""
import glob, os, re, subprocess, sys, collections

O, CB = sys.argv[1], os.path.abspath(sys.argv[2])
env = dict(os.environ)
if os.environ.get('MCU_RUNTIME_PATH'):  # e.g. C:\\msys64\\ucrt64\\bin for MinGW builds
    env['PATH'] = os.environ['MCU_RUNTIME_PATH'] + os.pathsep + env['PATH']
total = bad = 0
for f in sorted(glob.glob(os.path.join(O, 'seed_*', 'biomes_s*.txt'))):
    lines = open(f).read().split('\n')
    hdr = lines[0]
    if 'preset=normal' not in hdr or 'dim=overworld' not in hdr:
        continue
    p = dict(re.findall(r'(\w+)=(-?\w+)', hdr))
    seed, scale, y = p['seed'], int(p['scale']), int(p['y'])
    x0, z0, w, h, step = (int(p[k]) for k in ('x0', 'z0', 'w', 'h', 'step'))
    cy = y >> 2 if scale == 4 else y
    ref = {}
    for l in lines[1:]:
        if not l or l.startswith('#'):
            continue
        t = l.split()
        ref[(int(t[0]), int(t[1]))] = (t[2].split(':', 1)[1], ' '.join(t[3:]))
    out = subprocess.run([CB, 'biomes', seed, str(scale), str(cy), str(x0), str(z0), str(w), str(h), str(step)],
                         capture_output=True, text=True, env=env).stdout
    mism = []
    for l in out.split('\n'):
        if not l:
            continue
        x, z, b = l.split()
        k = (int(x), int(z))
        if k not in ref:
            continue
        total += 1
        if ref[k][0] != b:
            mism.append((k, ref[k], b))
    bad += len(mism)
    c = collections.Counter((r[0], b) for _, r, b in mism)
    print('%-60s n=%-6d mismatches=%-5d %s' % (os.path.relpath(f, O), len(ref), len(mism), dict(c.most_common(4))))
    for m in mism[:3]:
        print('     ', m)
print('TOTAL', total, 'mismatches', bad)
