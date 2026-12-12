"""Write a cubiomes-viewer session file with biome conditions (Condition POD, 320 bytes).
usage: mksession.py <out.session> <mc-label>
Writes the example spawn-biome search (biome samples + 3 x overworld at scale).
"""
import struct, sys

F_BIOME, F_BIOME_SAMPLE = 7, 66
VER_CURRENT = 4
IDS = {'windswept_savanna': 163, 'bamboo_jungle': 168, 'cherry_grove': 185, 'pale_garden': 186}


def cond(save, ctype, x1, z1, x2, z2, biomes, step=0, coverage=0.0, confidence=0.0, y=256):
    find = findm = 0
    for b in biomes:
        i = IDS[b]
        if i < 128:
            find |= 1 << i
        else:
            findm |= 1 << (i - 128)
    b = bytearray(320)
    struct.pack_into('<hH4iii', b, 0, ctype, 0, x1, z1, x2, z2, save, 0)
    struct.pack_into('<QQ', b, 96, find, findm)
    struct.pack_into('<HH', b, 124, step, VER_CURRENT)
    struct.pack_into('<iiIi', b, 180, 0, y, 0, 0)          # count, y, flags, rmax
    struct.pack_into('<ffff', b, 304, 0.0, 0.0, coverage, confidence)
    return b.hex()


conds = [
    cond(1, F_BIOME_SAMPLE, -200, -200, 200, 200, ['windswept_savanna'], coverage=0.10, confidence=0.95),
    cond(2, F_BIOME, -1000, -1000, 1000, 1000, ['bamboo_jungle'], step=64),
    cond(3, F_BIOME, -250, -250, 250, 250, ['cherry_grove'], step=16),
    cond(4, F_BIOME, -500, -500, 500, 500, ['pale_garden'], step=16),
]
with open(sys.argv[1], 'w', newline='\n') as f:
    f.write('#Version:  4.2.0\n#MC:       %s\n#Large:    0\n#Search:   0\n#Progress: 0\n#Threads:  1\n#ResStop:  0\n' % sys.argv[2])
    for c in conds:
        f.write('#Cond: %s\n' % c)
print('wrote', sys.argv[1])
