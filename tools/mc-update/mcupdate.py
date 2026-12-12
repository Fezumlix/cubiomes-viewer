#!/usr/bin/env python3
"""Helper for porting cubiomes / cubiomes-viewer to new Minecraft Java versions.

Standard library only. All downloaded and generated files go to a work
directory (default: tools/mc-update/work, which is git-ignored).

Commands (see README.md for the full workflow):
  fetch <version>...                 download + verify server jars, extract worldgen
                                     data, run the game's data generator (--reports)
  diff <old> <new>                   semantic worldgen diff between two fetched versions
  rtree-order <version>              children per node of the biome RTree (6 or 19 so far)
  classpath <version>                print the java classpath of a fetched version
  btree <version> <prefix> <order> <description>
                                     generate cubiomes/tables/<prefix>.h from the game's RTree
  limits <version> <biome>...        parameter-box union rows for g_biome_para_range_*

Environment / options:
  MCU_WORK   work directory          (or --work)
  MCU_JAVA   java executable to use  (or --java); must satisfy the version's Java requirement
"""
import argparse, hashlib, io, json, os, re, shutil, struct, subprocess, sys, urllib.request, zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, '..', '..'))
MANIFEST = 'https://piston-meta.mojang.com/mc/game/version_manifest_v2.json'
CP_SEP = ';' if os.name == 'nt' or sys.platform == 'cygwin' else ':'


# ----------------------------------------------------------------------------- utilities

def get(url):
    req = urllib.request.Request(url, headers={'User-Agent': 'cubiomes-mc-update'})
    with urllib.request.urlopen(req, timeout=300) as r:
        return r.read()


def work(args, *parts):
    return os.path.join(args.work, *parts)


def version_json(args, v):
    p = work(args, 'manifest.json')
    if not os.path.exists(p) or args.refresh:
        os.makedirs(args.work, exist_ok=True)
        open(p, 'wb').write(get(MANIFEST))
    man = json.load(open(p))
    ent = [e for e in man['versions'] if e['id'] == v]
    if not ent:
        sys.exit('unknown version %s (try --refresh); latest: %s' % (v, man['latest']))
    vp = work(args, 'versions', v + '.json')
    if not os.path.exists(vp):
        os.makedirs(os.path.dirname(vp), exist_ok=True)
        open(vp, 'wb').write(get(ent[0]['url']))
    return json.load(open(vp))


def java_exe(args):
    return args.java or os.environ.get('MCU_JAVA') or shutil.which('java') or sys.exit('no java found (set MCU_JAVA)')


def javatool(args, name):
    j = java_exe(args)
    cand = os.path.join(os.path.dirname(j), name + ('.exe' if j.lower().endswith('.exe') else ''))
    return cand if os.path.exists(cand) else (shutil.which(name) or sys.exit('no %s next to %s' % (name, j)))


def inner_jar(args, v):
    """The real game jar inside the bundler server.jar."""
    with zipfile.ZipFile(work(args, 'jar', v, 'server.jar')) as z:
        n = [x for x in z.namelist() if x.startswith('META-INF/versions/') and x.endswith('.jar')][0]
        return z.read(n)


def classpath(args, v):
    g = work(args, 'gen', v)
    jars = []
    for d, _, fs in os.walk(os.path.join(g, 'versions')):
        jars += [os.path.join(d, f) for f in fs if f.endswith('.jar')]
    for d, _, fs in os.walk(os.path.join(g, 'libraries')):
        jars += sorted(os.path.join(d, f) for f in fs if f.endswith('.jar'))
    if not jars:
        sys.exit('version %s has no extracted classpath, run: fetch %s' % (v, v))
    return CP_SEP.join(jars)


# ----------------------------------------------------------------------------- fetch

def cmd_fetch(args):
    for v in args.versions:
        vj = version_json(args, v)
        srv = vj['downloads']['server']
        jp = work(args, 'jar', v, 'server.jar')
        os.makedirs(os.path.dirname(jp), exist_ok=True)
        if not (os.path.exists(jp) and hashlib.sha1(open(jp, 'rb').read()).hexdigest() == srv['sha1']):
            data = get(srv['url'])
            if hashlib.sha1(data).hexdigest() != srv['sha1']:
                sys.exit('sha1 mismatch for %s' % v)
            open(jp, 'wb').write(data)
        print('%s: server.jar ok, requires Java %s' % (v, vj['javaVersion']['majorVersion']))

        # worldgen data from the inner jar
        dd = work(args, 'data', v)
        iz = zipfile.ZipFile(io.BytesIO(inner_jar(args, v)))
        n = 0
        for name in iz.namelist():
            if not name.startswith('data/minecraft/') or name.endswith('/') or '..' in name:
                continue
            rel = name[len('data/minecraft/'):]
            if rel.startswith(('worldgen/', 'tags/worldgen/', 'dimension')):
                out = os.path.join(dd, rel)
                os.makedirs(os.path.dirname(out), exist_ok=True)
                open(out, 'wb').write(iz.read(name))
                n += 1
        print('%s: extracted %d worldgen data files' % (v, n))

        # reports (biome_parameters etc.); also unpacks the real classpath into gen/<v>
        g = work(args, 'gen', v)
        if not os.path.exists(os.path.join(g, 'out', 'reports', 'biome_parameters')):
            os.makedirs(g, exist_ok=True)
            r = subprocess.run([java_exe(args), '-DbundlerMainClass=net.minecraft.data.Main', '-jar',
                                os.path.abspath(jp), '--reports', '--output', os.path.join(g, 'out')],
                               cwd=g, capture_output=True, text=True)
            if r.returncode != 0:
                print(r.stdout[-2000:], r.stderr[-2000:])
                sys.exit('data generator failed for %s (Java %s needed)' % (v, vj['javaVersion']['majorVersion']))
        print('%s: reports in %s' % (v, os.path.join(g, 'out', 'reports')))


# ----------------------------------------------------------------------------- diff

def _files(root):
    s = set()
    for d, _, fs in os.walk(root):
        for f in fs:
            s.add(os.path.relpath(os.path.join(d, f), root).replace('\\', '/'))
    return s


def _leaves(x, out):
    if isinstance(x, dict):
        for k in x:
            _leaves(x[k], out)
    elif isinstance(x, list):
        for v in x:
            _leaves(v, out)
    elif isinstance(x, (int, float)) and not isinstance(x, bool):
        out.append(float(x))
    return out


def _f32(x):
    return struct.unpack('<f', struct.pack('<f', x))[0]


def _resolve_tag(root, tag, seen=None):
    seen = seen or set()
    p = os.path.join(root, 'tags', 'worldgen', 'biome', tag + '.json')
    if not os.path.exists(p):
        return set()
    out = set()
    for v in json.load(open(p))['values']:
        v = v['id'] if isinstance(v, dict) else v
        if v.startswith('#'):
            t = v[1:].split(':', 1)[1]
            if t not in seen:
                seen.add(t)
                out |= _resolve_tag(root, t, seen)
        else:
            out.add(v.split(':', 1)[1])
    return out


def _noise_params(j):
    # 1.21: firstOctave/amplitudes; 26.3+: base_octave/octave_count/amplitude_modifiers(/base_amplitude)
    if 'firstOctave' in j:
        return j['firstOctave'], list(j['amplitudes'])
    cnt = j.get('octave_count', len(j.get('amplitude_modifiers', [1.0])))
    return j['base_octave'], list(j.get('amplitude_modifiers', [1.0] * cnt))


def _biome_params(args, v, dim='overworld'):
    p = work(args, 'gen', v, 'out', 'reports', 'biome_parameters', 'minecraft', dim + '.json')
    d = json.load(open(p))
    rows = d.get('biomes', d.get('values'))
    keys = ('temperature', 'humidity', 'continentalness', 'erosion', 'weirdness', 'depth')
    out = []
    for e in rows:
        pp = e['parameters']
        key = tuple(tuple(pp[k]) if isinstance(pp[k], list) else (pp[k], pp[k]) for k in keys)
        out.append(((key, pp['offset']), e['biome'].split(':')[1]))
    return out


def cmd_diff(args):
    A, B = work(args, 'data', args.old), work(args, 'data', args.new)
    fa, fb = _files(A), _files(B)
    noisy = ('worldgen/template_pool/', 'worldgen/processor_list/', 'worldgen/configured_feature/',
             'worldgen/placed_feature/', 'worldgen/feature/', 'worldgen/block_state_provider/',
             'worldgen/carver/', 'worldgen/configured_carver/', 'datapacks/')

    def names(fs, pre):
        return sorted(f[len(pre):-len('.json')] for f in fs if f.startswith(pre)) or 'none'

    print('== new biomes:', names(fb - fa, 'worldgen/biome/'))
    print('== removed biomes:', names(fa - fb, 'worldgen/biome/'))
    print('== new structures:', names(fb - fa, 'worldgen/structure/'))
    print('== removed structures:', names(fa - fb, 'worldgen/structure/'))
    print('== new/removed other worldgen files:')
    for f in sorted((fb - fa) | (fa - fb)):
        if not f.startswith(noisy) and not f.startswith(('worldgen/biome/', 'worldgen/structure/',
                                                          'tags/worldgen/structure/')):
            print('   %s %s' % ('+' if f in fb else '-', f))

    # biome parameter table (needs reports)
    try:
        pa, pb = _biome_params(args, args.old), _biome_params(args, args.new)
        da, db = dict(pa), dict(pb)
        changed = {}
        for k in da:
            if k in db and da[k] != db[k]:
                changed[(da[k], db[k])] = changed.get((da[k], db[k]), 0) + 1
        added = [b for k, b in pb if k not in da]
        removed = [b for k, b in pa if k not in db]
        order_same = [k for k, _ in pa if k in db] == [k for k, _ in pb if k in da]
        print('== overworld biome_parameters: %d -> %d entries, order of shared entries %s'
              % (len(pa), len(pb), 'unchanged' if order_same else 'CHANGED'))
        for (x, y), n in sorted(changed.items()):
            print('   %s -> %s in %d entries' % (x, y, n))
        if added:
            print('   added entries:', {b: added.count(b) for b in set(added)})
        if removed:
            print('   removed entries:', {b: removed.count(b) for b in set(removed)})
        na, nb = _biome_params(args, args.old, 'nether'), _biome_params(args, args.new, 'nether')
        print('== nether biome_parameters:', 'identical' if na == nb else 'CHANGED')
    except FileNotFoundError:
        print('== biome_parameters: reports missing, run fetch first')

    # structure sets
    print('== structure sets:')
    for f in sorted(x for x in fa | fb if x.startswith('worldgen/structure_set/')):
        if f not in fa or f not in fb:
            j = json.load(open(os.path.join(B if f in fb else A, f)))
            print('   %s %s placement=%s' % ('+' if f in fb else '-', f[23:-5], json.dumps(j['placement'])))
            continue
        a, b = json.load(open(os.path.join(A, f))), json.load(open(os.path.join(B, f)))
        if a['placement'] != b['placement']:
            print('   ~ %s placement %s -> %s' % (f[23:-5], json.dumps(a['placement']), json.dumps(b['placement'])))
        sa = [s['structure'] for s in a['structures']]
        sb = [s['structure'] for s in b['structures']]
        if sa != sb:
            print('   ~ %s structures %s -> %s' % (f[23:-5], sa, sb))

    # biome tags that cubiomes mirrors in code
    print('== structure/stronghold biome tags (resolved):')
    tags = sorted({f[len('tags/worldgen/biome/'):-5] for f in fa | fb
                   if f.startswith('tags/worldgen/biome/has_structure/') or f.endswith('stronghold_biased_to.json')})
    for t in tags:
        ta, tb = _resolve_tag(A, t), _resolve_tag(B, t)
        if ta != tb:
            print('   %s: +%s -%s' % (t, sorted(tb - ta), sorted(ta - tb)))

    # structure definitions (values that matter for placement / biome checks)
    print('== structures (changed placement-relevant fields):')
    for f in sorted(fa & fb):
        if not f.startswith('worldgen/structure/'):
            continue
        a, b = json.load(open(os.path.join(A, f))), json.load(open(os.path.join(B, f)))
        for k in ('type', 'biomes', 'step', 'terrain_adaptation', 'start_height', 'size',
                  'max_distance_from_center', 'project_start_to_heightmap', 'setups'):
            if a.get(k) != b.get(k):
                print('   %s.%s: %s -> %s' % (f[19:-5], k, json.dumps(a.get(k))[:120], json.dumps(b.get(k))[:120]))

    # noises: octaves/amplitudes, ignoring the 26.3 format rewrite
    print('== noises (octave/amplitude changes):')
    for f in sorted(fa & fb):
        if f.startswith('worldgen/noise/'):
            a = _noise_params(json.load(open(os.path.join(A, f))))
            b = _noise_params(json.load(open(os.path.join(B, f))))
            if a != b:
                print('   %s: %s -> %s' % (f[15:], a, b))

    # density functions: ordered numeric leaves (format renames do not show up here,
    # but dropped default fields do - inspect those manually)
    print('== overworld density functions with changed numeric leaves:')
    for f in sorted(fa & fb):
        if f.startswith('worldgen/density_function/overworld') or f.startswith('worldgen/noise_settings/overworld'):
            la = _leaves(json.load(open(os.path.join(A, f))), [])
            lb = _leaves(json.load(open(os.path.join(B, f))), [])
            if [_f32(x) for x in la] != [_f32(x) for x in lb]:
                print('   %s (%d -> %d leaves)' % (f, len(la), len(lb)))


# ----------------------------------------------------------------------------- rtree order / btree / limits

def cmd_rtree_order(args):
    jar = work(args, 'order', args.version + '.jar')
    os.makedirs(os.path.dirname(jar), exist_ok=True)
    open(jar, 'wb').write(inner_jar(args, args.version))
    names = zipfile.ZipFile(jar).namelist()
    cls = 'net.minecraft.world.level.biome.Climate$ParameterList'
    if cls.replace('.', '/') + '.class' not in names:
        sys.exit('%s is obfuscated; releases before 26.3 use 6 children per node' % args.version)
    out = subprocess.run([javatool(args, 'javap'), '-c', '-p', '-cp', jar, cls], capture_output=True, text=True).stdout
    m = re.search(r'public net\.minecraft\.world\.level\.biome\.Climate\$ParameterList\(java\.util\.List<[^)]*\);\s*Code:(.*?)\n\n', out, re.S)
    push = re.search(r'bipush\s+(\d+)', m.group(1)) if m else None
    if push:
        print('%s: Climate.ParameterList uses RTree.create(list, %s)' % (args.version, push.group(1)))
    else:
        print('%s: no explicit children count -> RTree.create(list) default; check RTree.create with javap' % args.version)


def _ensure_dumptree(args, cp):
    cls_dir = work(args, 'classes')
    if not os.path.exists(os.path.join(cls_dir, 'DumpTree.class')):
        os.makedirs(cls_dir, exist_ok=True)
        subprocess.run([javatool(args, 'javac'), '-cp', cp, '-d', cls_dir,
                        os.path.join(HERE, 'btree', 'DumpTree.java')], check=True)
    return cls_dir


def cmd_btree(args):
    # The tree is always built with the RTree code of --tool-version (a readable 26.x jar);
    # the algorithm only depends on the children count, verified to reproduce btree21wd.h.
    tool_v = args.tool_version or args.version
    cp = classpath(args, tool_v)
    cls_dir = _ensure_dumptree(args, cp)
    report = work(args, 'gen', args.version, 'out', 'reports', 'biome_parameters', 'minecraft', 'overworld.json')
    dump = work(args, 'tree-%s-o%s.txt' % (args.version, args.order))
    subprocess.run([java_exe(args), '-cp', cls_dir + CP_SEP + cp, 'DumpTree', report, dump, str(args.order)], check=True)
    out = args.out or os.path.join(REPO, 'cubiomes', 'tables', args.prefix + '.h')
    subprocess.run([sys.executable, os.path.join(HERE, 'btree', 'gen_btree.py'), dump,
                    os.path.join(REPO, 'cubiomes', 'biomes.h'), args.prefix, str(args.order),
                    args.description, out], check=True)
    print('wrote', out)


def cmd_limits(args):
    rows = json.load(open(work(args, 'gen', args.version, 'out', 'reports', 'biome_parameters',
                               'minecraft', 'overworld.json')))
    rows = rows.get('biomes', rows.get('values'))
    keys = ('temperature', 'humidity', 'continentalness', 'erosion', 'depth', 'weirdness')

    def q(f):
        return int(round(f * 10000))

    for b in args.biomes:
        lo, hi, n = [10 ** 9] * 6, [-10 ** 9] * 6, 0
        for e in rows:
            if e['biome'] != 'minecraft:' + b:
                continue
            n += 1
            for i, k in enumerate(keys):
                v = e['parameters'][k]
                a, c = (v, v) if not isinstance(v, list) else v
                lo[i], hi[i] = min(lo[i], q(a)), max(hi[i], q(c))
        if not n:
            print('// %s: no entries' % b)
            continue
        cells = []
        for i in range(6):
            a = 'IMIN' if lo[i] <= -10000 or (i == 4 and lo[i] == 0 and hi[i] >= 10000) else str(lo[i])
            c = 'IMAX' if hi[i] >= 10000 else str(hi[i])
            cells.append('%5s,%5s' % (a, c))
        print('{%-24s, %s}, // %d entries (cave biomes: widen manually, see README)' % (b, ', '.join(cells), n))


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--work', default=os.environ.get('MCU_WORK', os.path.join(HERE, 'work')))
    ap.add_argument('--java', default=None)
    ap.add_argument('--refresh', action='store_true', help='re-download the version manifest')
    sp = ap.add_subparsers(dest='cmd', required=True)
    p = sp.add_parser('fetch'); p.add_argument('versions', nargs='+'); p.set_defaults(f=cmd_fetch)
    p = sp.add_parser('diff'); p.add_argument('old'); p.add_argument('new'); p.set_defaults(f=cmd_diff)
    p = sp.add_parser('rtree-order'); p.add_argument('version'); p.set_defaults(f=cmd_rtree_order)
    p = sp.add_parser('classpath'); p.add_argument('version')
    p.set_defaults(f=lambda a: print(classpath(a, a.version)))
    p = sp.add_parser('btree'); p.add_argument('version'); p.add_argument('prefix'); p.add_argument('order', type=int)
    p.add_argument('description'); p.add_argument('--tool-version', help='readable jar to run DumpTree with')
    p.add_argument('--out'); p.set_defaults(f=cmd_btree)
    p = sp.add_parser('limits'); p.add_argument('version'); p.add_argument('biomes', nargs='+'); p.set_defaults(f=cmd_limits)
    args = ap.parse_args()
    args.work = os.path.abspath(args.work)
    args.f(args)


if __name__ == '__main__':
    main()
