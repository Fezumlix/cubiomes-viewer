"""Brute-force nearest biome for quantized climate values.
usage: nn.py <overworld report> t h c e d w
"""
import json, sys

d = json.load(open(sys.argv[1]))
np_ = [int(v) for v in sys.argv[2:8]]
keys = ('temperature', 'humidity', 'continentalness', 'erosion', 'depth', 'weirdness')


def q(x):
    # Climate.quantizeCoord: (long)(x * 10000f)
    import struct
    xf = struct.unpack('<f', struct.pack('<f', x))[0]
    return int(struct.unpack('<f', struct.pack('<f', xf * 10000.0))[0])


res = []
for idx, e in enumerate(d['biomes']):
    p = e['parameters']
    dist = 0
    for i, k in enumerate(keys):
        v = p[k]
        a, b = (v, v) if not isinstance(v, list) else v
        lo, hi = q(a), q(b)
        dd = np_[i] - hi if np_[i] > hi else lo - np_[i] if np_[i] < lo else 0
        dist += dd * dd
    off = q(p['offset'])
    dist += off * off
    res.append((dist, idx, e['biome']))
res.sort()
for r in res[:5]:
    print(r)
