"""Compare structure positions/viability: oracle structures_r20.txt vs cubiomes cb structures."""
import glob, os, re, subprocess, sys, collections

O, CB = sys.argv[1], os.path.abspath(sys.argv[2])
MC = sys.argv[3] if len(sys.argv) > 3 else None
env = dict(os.environ)
if os.environ.get('MCU_RUNTIME_PATH'):  # e.g. C:\\msys64\\ucrt64\\bin for MinGW builds
    env['PATH'] = os.environ['MCU_RUNTIME_PATH'] + os.pathsep + env['PATH']
if MC:
    env['CB_MC'] = MC
MAP = {
    ('overworld', 'abandoned_camp'): 'abandoned_camp', ('overworld', 'ancient_cities'): 'ancient_city',
    ('overworld', 'desert_pyramids'): 'desert_pyramid', ('overworld', 'igloos'): 'igloo',
    ('overworld', 'jungle_temples'): 'jungle_pyramid', ('overworld', 'ocean_monuments'): 'monument',
    ('overworld', 'ocean_ruins'): 'ocean_ruin', ('overworld', 'pillager_outposts'): 'pillager_outpost',
    ('overworld', 'ruined_portals'): 'ruined_portal', ('nether', 'ruined_portals'): 'ruined_portal_nether',
    ('overworld', 'shipwrecks'): 'shipwreck', ('overworld', 'swamp_huts'): 'swamp_hut',
    ('overworld', 'trail_ruins'): 'trail_ruins', ('overworld', 'trial_chambers'): 'trial_chambers',
    ('overworld', 'villages'): 'village', ('overworld', 'woodland_mansions'): 'mansion',
}
pos_bad = collections.Counter()
conf = collections.defaultdict(collections.Counter)
examples = collections.defaultdict(list)
for f in sorted(glob.glob(os.path.join(O, 'seed_*', 'structures_r20.txt'))):
    seed = re.search(r'seed_(-?\d+)', f).group(1)
    ref = {}
    for l in open(f):
        if l.startswith('#') or '|' not in l:
            continue
        left, right = l.split('|', 1)
        dim, sset, rx, rz = left.split()
        sset = sset.split(':')[1]
        name = MAP.get((dim, sset))
        if not name:
            continue
        t = right.split()
        cx, cz = int(t[0]), int(t[1])
        m = re.search(r'valid=(\d)', right)
        if not m:
            continue
        valid = int(m.group(1))
        ref[(name, int(rx), int(rz))] = (cx, cz, valid)
    out = subprocess.run([CB, 'structures', seed, '20'], capture_output=True, text=True, env=env).stdout
    for l in out.split('\n'):
        if not l:
            continue
        name, rx, rz, cx, cz, v = l.split()
        k = (name, int(rx), int(rz))
        if k not in ref:
            continue
        rcx, rcz, rv = ref[k]
        if (rcx, rcz) != (int(cx), int(cz)):
            pos_bad[name] += 1
            continue
        conf[name][(rv, int(v))] += 1
        if rv != int(v) and len(examples[name]) < 2:
            examples[name].append((seed, k, 'game', rv, 'cubiomes', int(v)))
print('position mismatches:', dict(pos_bad) or 'none')
print('%-22s %8s %8s %8s %8s  agree' % ('structure', 'both1', 'both0', 'game1/cb0', 'game0/cb1'))
for name in sorted(conf):
    c = conf[name]
    n = sum(c.values())
    print('%-22s %8d %8d %8d %8d  %.4f' % (name, c[(1, 1)], c[(0, 0)], c[(1, 0)], c[(0, 1)], (c[(1, 1)] + c[(0, 0)]) / n))
    for e in examples[name]:
        print('     ', e)
