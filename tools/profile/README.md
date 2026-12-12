# Profiling a seed search

## Which condition costs what: `--profile`

```sh
cubiomes-viewer --profile                                   # the session currently open in the viewer
cubiomes-viewer --profile --session=my.session              # a saved session
cubiomes-viewer --profile-time=60 --session=my.session      # run for 60 s (default 30 s)
cubiomes-viewer --profile-seeds=100000 --session=my.session # or a fixed number of seeds
```

The profiler runs the search's own code on one thread over consecutive seeds,
starting at the session's current progress. For each condition it reports:

- how often the condition was evaluated;
- how many of those seeds passed;
- the time per evaluation;
- the condition's share of the total time.

It also reports seeds per second and the time per match. For a plain list of
conditions it suggests the fastest order, assuming the conditions are
independent: it sorts by `cost / (1 - pass rate)`, so cheap and selective
conditions run first. It shows the estimated speed-up. Conditions are
evaluated in the order of the condition list, not by their numbers.

Multiply the single-thread numbers by the number of search threads for the
real search speed.

## Inside a biome query: `noisebench.c`

`noisebench` splits the cost of one 1.18+ biome query into these parts:

- the climate noise, broken down by parameter;
- the biome lookup in the parameter tree;
- applying a new seed.

```sh
gcc -O3 -fwrapv -ffp-contract=off -I../../cubiomes noisebench.c ../../cubiomes/libcubiomes.a -lm -o noisebench
./noisebench 26.4 2000000
```

## Example

`spawn-biomes-example.session` holds a typical search for spawn-area biomes.
`mksession.py` regenerates it for another version:

- biome samples: windswept savanna on at least 10% of (−200,−200)–(200,200)
- 1:64 bamboo jungle within 1000 blocks
- 1:16 cherry grove within 250 blocks
- 1:16 pale garden within 500 blocks

Results on one core of the development machine (26.4):

| Condition | Pass rate | Per call | Share |
|---|---|---|---|
| Biome samples | 0.69 % | 109 µs | 88 % |
| 1:64 bamboo jungle | 54 % | 1.1 ms | 6 % |
| 1:16 cherry grove | 0.11 % | 1.9 ms | 6 % |
| 1:16 pale garden | – | – | – |

That's about 8,100 seeds/s per thread. One biome query costs 2.56 µs: 47%
climate noise, 52% biome tree lookup. Applying a new seed costs 15 µs. For
1.21.4 the same query costs 3.91 µs, 72% of it climate noise.
