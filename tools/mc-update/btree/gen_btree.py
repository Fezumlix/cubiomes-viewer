"""Generate a cubiomes tables/btreeXX.h from a Climate.RTree pre-order dump (DumpTree.java).

usage: gen_btree.py <tree-dump.txt> <biomes.h> <prefix> <order> <description> <out.h>
"""
import re, sys

dump, biomes_h, prefix, order, desc, out = sys.argv[1:7]
order = int(order)


def biome_ids(path):
    body = re.search(r'enum BiomeID\s*\{(.*?)\n\};', open(path).read(), re.S).group(1)
    body = re.sub(r'//[^\n]*', '', body)
    ids, cur = {}, -1
    for item in body.split(','):
        item = item.strip()
        if not item:
            continue
        if '=' in item:
            name, val = [x.strip() for x in item.split('=', 1)]
            cur = 0
            for sign, tok in re.findall(r'([+-]?)\s*(\w+)', val):
                v = int(tok, 0) if re.fullmatch(r'(0x[0-9a-fA-F]+|\d+)', tok) else ids[tok]
                cur += -v if sign == '-' else v
        else:
            name = item
            cur += 1
        ids[name] = cur
    return ids


ids = biome_ids(biomes_h)

# parse dump into a tree
lines = open(dump).read().split('\n')
pos = 0


def parse():
    global pos
    t = lines[pos].split()
    pos += 1
    kind, depth = t[0], int(t[1])
    if kind == 'L':
        name = t[2].split(':', 1)[1]
        rng = [int(x) for x in t[3:]]
        return {'leaf': True, 'biome': ids[name], 'p': [(rng[2*i], rng[2*i+1]) for i in range(7)]}
    n = int(t[2])
    rng = [int(x) for x in t[3:]]
    node = {'leaf': False, 'p': [(rng[2*i], rng[2*i+1]) for i in range(7)], 'ch': []}
    for _ in range(n):
        node['ch'].append(parse())
    return node


root = parse()

# offsets must be zero for the 6-parameter encoding to be exact
def check(n):
    assert n['p'][6] == (0, 0), 'non-zero offset not supported by cubiomes table format'
    for c in n.get('ch', []):
        check(c)
check(root)

def height(n):
    return 0 if n['leaf'] else 1 + max(height(c) for c in n['ch'])

H = height(root)
# steps[d] = size of a complete order-ary subtree rooted at depth d+1
steps = []
for d in range(H):
    rem = H - d - 1  # height of child subtree
    steps.append(sum(order ** k for k in range(rem + 1)))
steps.append(0)

allp = set()
def collect(n):
    for p in n['p'][:6]:
        allp.add(p)
    for c in n.get('ch', []):
        collect(c)
collect(root)
params = sorted(allp)
pidx = {p: i for i, p in enumerate(params)}
assert len(params) <= 256

# compact pre-order layout
slots = {}
def place(n, idx):
    slots[idx] = n
    n['idx'] = idx
    nxt = idx + 1
    for c in n.get('ch', []):
        nxt = place(c, nxt)
    return nxt
length = place(root, 0)
assert length < 0xFF00

# verify that cubiomes' traversal rule (get_resulting_node in biomenoise.c) finds every child:
#   step = steps[depth]; depth++ while idx+step >= len; children at first, first+step, ...
def verify(n, depth):
    if n['leaf']:
        return
    idx = n['idx']
    assert steps[depth] != 0
    d = depth
    while True:
        step = steps[d]
        d += 1
        if idx + step < length:
            break
    inner = idx + 1
    for c in n['ch']:
        assert inner == c['idx'], 'traversal mismatch at node %d' % idx
        inner += step
    # get_resulting_node() visits up to `order` children: a node with fewer
    # children in the middle of the array makes it look at unrelated slots too
    # (harmless for the result, but worth knowing about)
    if len(n['ch']) < order and inner < length:
        partial.append(idx)
    for c in n['ch']:
        verify(c, d)
partial = []
verify(root, 0)
if partial:
    print('note: %d partly filled inner nodes before the end of the array' % len(partial))

nodes = []
for i in range(length):
    n = slots[i]
    v = 0
    for k in range(6):
        # cubiomes never evaluates the root's own distance; it stores the (0,0) range there
        p = (0, 0) if i == 0 else n['p'][k]
        v |= pidx[p] << (8 * k)
    if n['leaf']:
        v |= (0xFF00 | n['biome']) << 48
    else:
        v |= (i + 1) << 48
    nodes.append(v)

o = []
o.append('#include <inttypes.h>\n')
o.append('enum { %s_order = %d };\n' % (prefix, order))
o.append('static const uint32_t %s_steps[] = { %s };\n' % (prefix, ', '.join(str(s) for s in steps)))
o.append('static const int32_t %s_param[][2] =\n{' % prefix)
for i in range(0, len(params), 4):
    chunk = params[i:i+4]
    s = ','.join('{%6d,%6d}' % p for p in chunk)
    if len(chunk) == 4:
        o.append('    %s, // %02X-%02X' % (s, i, i + 3))
    else:
        o.append('    %s,' % s)
o.append('};\n')
o.append('static const uint64_t %s_nodes[] =\n{' % prefix)
o.append('    // Binary encoded biome parameter search tree for %s.' % desc)
o.append('''    //
    //   +-------------- If the top byte equals 0xFF, the node is a leaf and the
    //   |               second byte is the biome id, otherwise the two bytes
    //   |               are a short index to the first child node.
    //   |
    //   | +------------ Biome parameter index for 5 (weirdness)
    //   | | +---------- Biome parameter index for 4 (depth)
    //   | | | +-------- Biome parameter index for 3 (erosion)
    //   | | | | +------ Biome parameter index for 2 (continentalness)
    //   | | | | | +---- Biome parameter index for 1 (humidity)
    //   | | | | | | +-- Biome parameter index for 0 (temperature)
    //   | | | | | | |
    //   v v v v v v v''')
o.append('    0x%016X,' % nodes[0])
for i in range(1, len(nodes), 4):
    o.append('    ' + ','.join('0x%016X' % v for v in nodes[i:i+4]) + ',')
o.append('};\n\n')
open(out, 'w', newline='\n').write('\n'.join(o))
print('order', order, 'height', H, 'steps', steps, 'params', len(params), 'nodes', length)
