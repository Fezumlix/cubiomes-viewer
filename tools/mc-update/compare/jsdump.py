"""Dump the 26.x JSON offset spline in the same pre-order format as cb splinedump,
and report the dedup'd node counts."""
import json, struct, sys

d = sys.argv[1]
TYP = {'minecraft:overworld/continents': 0, 'minecraft:overworld/erosion': 1,
       'minecraft:overworld/ridges_folded': 2, 'minecraft:overworld/ridges': 3}


def bits(x):
    return struct.unpack('<I', struct.pack('<f', x))[0]


def ff(x):
    return struct.unpack('<f', struct.pack('<f', x))[0]


def find(n):
    if isinstance(n, dict):
        if n.get('type') == 'minecraft:spline':
            return n['spline']
        for v in n.values():
            r = find(v)
            if r is not None:
                return r
    if isinstance(n, list):
        for v in n:
            r = find(v)
            if r is not None:
                return r


sp = find(json.load(open(d + '/worldgen/density_function/overworld/offset.json')))
out = []
uniq_m, uniq_f = set(), set()


def key(s):
    if isinstance(s, (int, float)):
        return ('F', bits(ff(s)))
    return ('M', TYP[s['coordinate']], tuple((bits(ff(p['location'])), bits(ff(p['derivative'])), key(p['value'])) for p in s['points']))


def walk(s):
    if isinstance(s, (int, float)):
        out.append('F %08x %.9g' % (bits(ff(s)), ff(s)))
        uniq_f.add(bits(ff(s)))
        return
    uniq_m.add(key(s))
    out.append('M %d %d' % (TYP[s['coordinate']], len(s['points'])))
    for p in s['points']:
        out.append('P %08x %08x %.9g %.9g' % (bits(ff(p['location'])), bits(ff(p['derivative'])), ff(p['location']), ff(p['derivative'])))
        walk(p['value'])


walk(sp)
open(sys.argv[2], 'w').write('\n'.join(out) + '\n')
print('unique multipoint', len(uniq_m), 'unique fix values', len(uniq_f))
