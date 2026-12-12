"""Evaluate the 26.x offset spline from JSON with float32 semantics.
usage: jspline.py <data-dir> c e w
"""
import json, struct, sys


def f(x):
    return struct.unpack('<f', struct.pack('<f', x))[0]


d = sys.argv[1]
c, e, w = (f(float(v)) for v in sys.argv[2:5])
# ridges_folded: -3 * (|(|w| - 0.6666667)| - 0.33333334)  (float ops)
pv = f(-3.0 * f(abs(f(abs(w) - f(0.6666667))) - f(0.33333334)))
coords = {'minecraft:overworld/continents': c, 'minecraft:overworld/erosion': e,
          'minecraft:overworld/ridges_folded': pv, 'minecraft:overworld/ridges': w}


def lerp(t, a, b):
    return f(a + f(t * f(b - a)))


def ev(sp):
    if isinstance(sp, (int, float)):
        return f(sp)
    coord = sp['coordinate']
    x = coords[coord] if isinstance(coord, str) else None
    if x is None:
        raise SystemExit('unknown coordinate %r' % (coord,))
    pts = sp['points']
    locs = [f(p['location']) for p in pts]
    ders = [f(p['derivative']) for p in pts]
    n = len(pts)
    if x <= locs[0]:
        v = ev(pts[0]['value'])
        return v if ders[0] == 0 else f(v + f(ders[0] * f(x - locs[0])))
    if x >= locs[-1]:
        v = ev(pts[-1]['value'])
        return v if ders[-1] == 0 else f(v + f(ders[-1] * f(x - locs[-1])))
    i = 1
    while i < n - 1 and not (x < locs[i]):
        i += 1
    j = i - 1
    g, h = locs[j], locs[i]
    a, b = ev(pts[j]['value']), ev(pts[i]['value'])
    dh = f(h - g)
    db = f(b - a)
    k = f(f(x - g) / dh)
    p = f(f(ders[j] * dh) - db)
    q = f(f(f(-ders[i]) * dh) + db)
    return f(lerp(k, a, b) + f(f(k * f(1.0 - k)) * lerp(k, p, q)))


def find_spline(node):
    if isinstance(node, dict):
        if node.get('type') == 'minecraft:spline':
            return node['spline']
        for v in node.values():
            r = find_spline(v)
            if r is not None:
                return r
    if isinstance(node, list):
        for v in node:
            r = find_spline(v)
            if r is not None:
                return r
    return None


js = json.load(open(d + '/worldgen/density_function/overworld/offset.json'))
sp = find_spline(js)
s = ev(sp)
print('pv=%.9g spline=%.9g (0x%08x) off=%.9g' % (pv, s, struct.unpack('<I', struct.pack('<f', s))[0], f(f(-0.50375) + s)))
