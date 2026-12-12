import java.io.*;
import java.lang.reflect.Method;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;

import net.minecraft.SharedConstants;
import net.minecraft.commands.Commands;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.level.levelgen.structure.*;
import net.minecraft.world.level.levelgen.structure.placement.*;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.storage.LevelStorageSource;

/**
 * Ground-truth worldgen oracle for Minecraft Java 26.4. Only calls the game's own classes at runtime.
 *
 * Modes (also usable inside a batch file, one command per line, prefixed by an output file path):
 *   biomes <seed> <scale 1|4> <y> <x0> <z0> <w> <h> <step> [normal|large|amplified|nether|end]
 *   climate <seed> <x> <y> <z> [normal|large|amplified]
 *   structures <seed> <regionRadius> [overworld|nether|end|all]
 *   strongholds <seed>
 *   spawn <seed> [normal|large|amplified]
 *   batch <file>     lines: "<outfile> <mode> <args...>"
 */
public class Oracle {
    static HolderLookup.Provider REG;
    static ResourceManager RES;
    static StructureTemplateManager TEMPLATES;
    static final Map<String, WorldDimensions_> DIMS = new HashMap<>();

    record WorldDimensions_(Map<ResourceKey<LevelStem>, LevelStem> map) {}

    // ------------------------------------------------------------------ setup
    static void init() throws Exception {
        if (REG != null) return;
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        PackRepository repo = ServerPacksSource.createVanillaTrustedRepository();
        repo.reload();
        WorldLoader.PackConfig pc = new WorldLoader.PackConfig(repo, WorldDataConfiguration.DEFAULT, false, true);
        WorldLoader.InitConfig ic = new WorldLoader.InitConfig(pc, Commands.CommandSelection.DEDICATED, PermissionSet.ALL_PERMISSIONS);
        ExecutorService ex = Executors.newFixedThreadPool(4);
        Object[] cap = new Object[2];
        CompletableFuture<Object> f = WorldLoader.load(ic,
                ctx -> new WorldLoader.DataLoadOutput<Object>(null, ctx.datapackDimensions()),
                (rm, rsr, layered, d) -> { cap[0] = layered.compositeAccess(); cap[1] = rm; return null; },
                ex, ex);
        f.get();
        ex.shutdown();
        REG = (HolderLookup.Provider) cap[0];
        RES = (ResourceManager) cap[1];
        Path lv = Paths.get("levels");
        Files.createDirectories(lv);
        LevelStorageSource src = LevelStorageSource.createDefault(lv);
        var access = src.createAccess("oracle_tmp");
        TEMPLATES = new StructureTemplateManager(RES, access, DataFixers.getDataFixer(), REG.lookupOrThrow(Registries.BLOCK));
    }

    static ResourceKey<WorldPreset> presetKey(String p) {
        switch (p) {
            case "large": return WorldPresets.LARGE_BIOMES;
            case "amplified": return WorldPresets.AMPLIFIED;
            default: return WorldPresets.NORMAL;
        }
    }

    /** Dimension generator exactly as created by the world preset (the code path used on world creation). */
    static ChunkGenerator generator(String preset, ResourceKey<LevelStem> stem) {
        WorldPreset wp = REG.lookupOrThrow(Registries.WORLD_PRESET).getOrThrow(presetKey(preset)).value();
        LevelStem ls = wp.createWorldDimensions().get(stem).orElseThrow();
        var dt = ls.type().value();
        HEIGHTS.put(ls.generator(), LevelHeightAccessor.create(dt.minY(), dt.height()));
        return ls.generator();
    }

    /** Level height as the ServerLevel provides it (from the DimensionType; nether/end = 0..256 while their noise settings use 128). */
    static final Map<ChunkGenerator, LevelHeightAccessor> HEIGHTS = new IdentityHashMap<>();

    static LevelHeightAccessor heightOf(ChunkGenerator g) {
        LevelHeightAccessor dimH = HEIGHTS.get(g);
        if (dimH != null) return dimH;
        if (g instanceof NoiseBasedChunkGenerator n) {
            NoiseSettings ns = n.generatorSettings().value().noiseSettings();
            return LevelHeightAccessor.create(ns.minY(), ns.height());
        }
        return LevelHeightAccessor.create(0, 256);
    }

    static RandomState randomState(ChunkGenerator g, long seed) {
        return RandomState.createForGenerator(REG.lookupOrThrow(Registries.NOISE), seed, g, heightOf(g));
    }

    static String name(Holder<?> h) {
        return h.unwrapKey().map(k -> k.identifier().toString()).orElse("<direct>");
    }

    static String presetDim(String a, String[] stemOut) {
        // returns preset name, sets stem
        switch (a) {
            case "nether": stemOut[0] = "nether"; return "normal";
            case "end": stemOut[0] = "end"; return "normal";
            default: stemOut[0] = "overworld"; return a;
        }
    }

    static ResourceKey<LevelStem> stemKey(String s) {
        return switch (s) { case "nether" -> LevelStem.NETHER; case "end" -> LevelStem.END; default -> LevelStem.OVERWORLD; };
    }

    // ------------------------------------------------------------------ biomes
    static void biomes(PrintStream out, String[] a) {
        long seed = Long.parseLong(a[1]);
        int scale = Integer.parseInt(a[2]);
        int y = Integer.parseInt(a[3]);
        int x0 = Integer.parseInt(a[4]), z0 = Integer.parseInt(a[5]);
        int w = Integer.parseInt(a[6]), h = Integer.parseInt(a[7]), step = Integer.parseInt(a[8]);
        String[] stem = new String[1];
        String preset = presetDim(a.length > 9 ? a[9] : "normal", stem);
        ChunkGenerator g = generator(preset, stemKey(stem[0]));
        RandomState rs = randomState(g, seed);
        Det det = new Det(g.getBiomeSource(), rs);
        out.println("# oracle mc26.4 biomes seed=" + seed + " preset=" + preset + " dim=" + stem[0] + " scale=" + scale
                + " y=" + y + " x0=" + x0 + " z0=" + z0 + " w=" + w + " h=" + h + " step=" + step);
        out.println("# Lookup: Climate.Sampler.sample(qx,qy,qz) -> ParameterList.findValue (the game's RTree search) with the RTree's ThreadLocal"
                + " lastResult hint CLEARED before every lookup, so results are order-independent. The game keeps that hint per thread, so when"
                + " several ParameterPoints have EXACTLY equal minimal fitness the in-game result depends on query order; such points get a"
                + " 4th column 'tie=a|b|..' listing all biomes with minimal fitness (first = deterministic answer). Non-multinoise sources (end) are"
                + " sampled with createUncachedResolver.");
        if (scale == 4) {
            out.println("# x,z are QUART coords (block = quart*4); y is a BLOCK y, sampled at quart y = y>>2 (floorDiv 4).");
            int qy = Math.floorDiv(y, 4);
            for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) {
                int qx = x0 + i * step, qz = z0 + j * step;
                out.println(qx + " " + qz + " " + det.lookupWithTie(qx, qy, qz));
            }
        } else if (scale == 1) {
            out.println("# x,z,y are BLOCK coords. biome = BiomeManager(resolver, BiomeManager.obfuscateSeed(seed)).getBiome(x,y,z) (voronoi zoom, as the game reads block biomes); tie flags refer to the chosen quart cell.");
            BiomeManager bm = new BiomeManager(det::lookup, BiomeManager.obfuscateSeed(seed));
            for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) {
                int x = x0 + i * step, z = z0 + j * step;
                Holder<Biome> b = bm.getBiome(x, y, z);
                out.println(x + " " + z + " " + name(b) + det.lastTie);
            }
        } else throw new IllegalArgumentException("scale must be 1 or 4");
    }

    /** Deterministic (hint-free) biome lookup + exact-tie detection, using the game's own sampler/ParameterList/RTree. */
    static class Det {
        final NoiseBiomeResolver fallback;
        Climate.ParameterList<Holder<Biome>> pl;
        ThreadLocal<?> hint;
        Climate.Sampler sampler;
        String lastTie = "";

        @SuppressWarnings("unchecked")
        Det(BiomeSource src, RandomState rs) {
            fallback = src.createUncachedResolver(rs);
            if (src instanceof MultiNoiseBiomeSource m) {
                try {
                    Method pm = MultiNoiseBiomeSource.class.getDeclaredMethod("parameters");
                    pm.setAccessible(true);
                    pl = (Climate.ParameterList<Holder<Biome>>) pm.invoke(m);
                    java.lang.reflect.Field fi = Climate.ParameterList.class.getDeclaredField("index");
                    fi.setAccessible(true);
                    Object tree = fi.get(pl);
                    java.lang.reflect.Field fh = tree.getClass().getDeclaredField("lastResult");
                    fh.setAccessible(true);
                    hint = (ThreadLocal<?>) fh.get(tree);
                    sampler = rs.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
                } catch (Exception e) { throw new RuntimeException(e); }
            }
        }

        final HashMap<Long, Object[]> memo = new HashMap<>();

        Holder<Biome> lookup(int qx, int qy, int qz) {
            if (pl == null) { lastTie = ""; return fallback.getNoiseBiome(qx, qy, qz); }
            long key = ((long) qx & 0x3FFFFFL) | (((long) qz & 0x3FFFFFL) << 22) | (((long) qy & 0xFFFFFL) << 44);
            Object[] c = memo.get(key);
            if (c != null) { lastTie = (String) c[1]; @SuppressWarnings("unchecked") Holder<Biome> hb = (Holder<Biome>) c[0]; return hb; }
            if (memo.size() > 2_000_000) memo.clear();
            Holder<Biome> res = lookupRaw(qx, qy, qz);
            memo.put(key, new Object[]{res, lastTie});
            return res;
        }

        Holder<Biome> lookupRaw(int qx, int qy, int qz) {
            Climate.TargetPoint tp = sampler.sample(qx, qy, qz);
            hint.remove();
            Holder<Biome> b = pl.findValue(tp);
            long best = Long.MAX_VALUE;
            for (var p : pl.values()) best = Math.min(best, p.getFirst().fitness(tp));
            LinkedHashSet<String> tied = new LinkedHashSet<>();
            tied.add(name(b));
            for (var p : pl.values()) if (p.getFirst().fitness(tp) == best) tied.add(name(p.getSecond()));
            lastTie = tied.size() > 1 ? " tie=" + String.join("|", tied) : "";
            return b;
        }

        String lookupWithTie(int qx, int qy, int qz) {
            Holder<Biome> b = lookup(qx, qy, qz);
            return name(b) + lastTie;
        }
    }

    // ------------------------------------------------------------------ climate
    static void climate(PrintStream out, String[] a) {
        long seed = Long.parseLong(a[1]);
        int x = Integer.parseInt(a[2]), y = Integer.parseInt(a[3]), z = Integer.parseInt(a[4]);
        String preset = a.length > 5 ? a[5] : "normal";
        NoiseBasedChunkGenerator g = (NoiseBasedChunkGenerator) generator(preset, LevelStem.OVERWORLD);
        RandomState rs = randomState(g, seed);
        NoiseRouter r = g.generatorSettings().value().noiseRouter();
        var fns = new net.minecraft.world.level.levelgen.densityfunction.DensityFunction[]{
                r.temperature(), r.vegetation(), r.continents(), r.erosion(), r.depth(), r.ridges()};
        String[] names = {"temperature", "humidity", "continentalness", "erosion", "depth", "weirdness"};
        int qx = Math.floorDiv(x, 4), qy = Math.floorDiv(y, 4), qz = Math.floorDiv(z, 4);
        Climate.Sampler sampler = rs.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        Climate.TargetPoint tp = sampler.sample(qx, qy, qz);
        long[] q = {tp.temperature(), tp.humidity(), tp.continentalness(), tp.erosion(), tp.depth(), tp.weirdness()};
        out.println("{\"seed\":" + seed + ",\"preset\":\"" + preset + "\",\"block\":[" + x + "," + y + "," + z + "],"
                + "\"quart\":[" + qx + "," + qy + "," + qz + "],\"quart_block\":[" + qx * 4 + "," + qy * 4 + "," + qz * 4 + "],");
        out.println(" \"note\":\"raw = float from NoiseRouter density fn via RandomState.sampleBlockValueUncached (26.4 density functions are FLOAT); "
                + "raw_at_quart is evaluated at block (4qx,4qy,4qz) which is what Climate.Sampler.sample(qx,qy,qz) uses; "
                + "quantized = Climate.Sampler.sample(qx,qy,qz) = (long)(raw_at_quart * 10000f) (float multiply)\",");
        out.println(" \"params\":{");
        for (int i = 0; i < 6; i++) {
            float raw = rs.sampleBlockValueUncached(fns[i], x, y, z);
            float rq = rs.sampleBlockValueUncached(fns[i], qx * 4, qy * 4, qz * 4);
            out.println("  \"" + names[i] + "\":{\"raw\":" + raw + ",\"raw_bits\":\"0x" + Integer.toHexString(Float.floatToRawIntBits(raw))
                    + "\",\"raw_at_quart\":" + rq + ",\"raw_at_quart_as_double\":" + (double) rq
                    + ",\"quantized\":" + q[i] + ",\"quantizeCoord(raw_at_quart)\":" + Climate.quantizeCoord(rq) + "}" + (i < 5 ? "," : ""));
        }
        Holder<Biome> b = g.getBiomeSource().createUncachedResolver(rs).getNoiseBiome(qx, qy, qz);
        out.println(" },\"biome_at_quart\":\"" + name(b) + "\"}");
    }

    /** climategrid <seed> <y> <qx0> <qz0> <w> <h> <step> [normal|large|amplified]: quantized TargetPoint on a quart grid. */
    static void climategrid(PrintStream out, String[] a) {
        long seed = Long.parseLong(a[1]);
        int y = Integer.parseInt(a[2]);
        int x0 = Integer.parseInt(a[3]), z0 = Integer.parseInt(a[4]);
        int w = Integer.parseInt(a[5]), h = Integer.parseInt(a[6]), step = Integer.parseInt(a[7]);
        String preset = a.length > 8 ? a[8] : "normal";
        ChunkGenerator g = generator(preset, LevelStem.OVERWORLD);
        RandomState rs = randomState(g, seed);
        Climate.Sampler sampler = rs.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        int qy = Math.floorDiv(y, 4);
        out.println("# oracle mc26.4 climategrid seed=" + seed + " preset=" + preset + " blockY=" + y + " (quart y=" + qy + ") qx0=" + x0 + " qz0=" + z0
                + " w=" + w + " h=" + h + " step=" + step);
        out.println("# qx qz temperature humidity continentalness erosion depth weirdness   (Climate.Sampler.sample(qx,qy,qz), quantized longs = (long)(float*10000f))");
        for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) {
            int qx = x0 + i * step, qz = z0 + j * step;
            Climate.TargetPoint t = sampler.sample(qx, qy, qz);
            out.println(qx + " " + qz + " " + t.temperature() + " " + t.humidity() + " " + t.continentalness() + " " + t.erosion() + " " + t.depth() + " " + t.weirdness());
        }
    }

    // ------------------------------------------------------------------ structures
    static Object call(Object o, String m) {
        try {
            Class<?> c = o.getClass();
            while (c != null) {
                try {
                    Method mm = c.getDeclaredMethod(m);
                    mm.setAccessible(true);
                    return mm.invoke(o);
                } catch (NoSuchMethodException e) { c = c.getSuperclass(); }
            }
        } catch (Exception e) { return "?" + e; }
        return "?";
    }

    static void structures(PrintStream out, String[] a) {
        long seed = Long.parseLong(a[1]);
        int r = Integer.parseInt(a[2]);
        String which = a.length > 3 ? a[3] : "all";
        out.println("# oracle mc26.4 structures seed=" + seed + " regionRadius=" + r);
        out.println("# Columns: dim set rx rz | cx cz = RandomSpreadStructurePlacement.getPotentialStructureChunk(seed, rx*spacing, rz*spacing) [PLACEMENT-ONLY]");
        out.println("#   place = placement.isStructureChunk(state,cx,cz): grid pos + frequency reduction + exclusion zone [PLACEMENT+FREQ+EXCLUSION, no biome]");
        out.println("#   valid = StructureSet.tryGenerateStartInChunk(...) returned a start with pieces [FULLY VALIDATED by game: biome check, height, jigsaw, etc.]");
        out.println("#   struct = structure id chosen by game (or '-'); start = generation stub position found with an always-true biome predicate;");
        out.println("#   startBiome = noise biome at that stub (quart of stub pos), inTag = whether that biome is in the structure's biome set");
        out.println("#   bbox = bounding box of the real (valid) start");
        for (String dim : which.equals("all") ? new String[]{"overworld", "nether", "end"} : new String[]{which}) {
            ChunkGenerator g = generator("normal", stemKey(dim));
            ResourceKey<Level> levelKey = dim.equals("nether") ? Level.NETHER : dim.equals("end") ? Level.END : Level.OVERWORLD;
            LevelHeightAccessor hh = heightOf(g);
            RandomState rs = randomState(g, seed);
            ChunkGeneratorStructureState st = g.createState(REG.lookupOrThrow(Registries.STRUCTURE_SET), rs, seed);
            Climate.Sampler sampler = rs.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
            Det res = new Det(g.getBiomeSource(), rs);
            out.println("# dim=" + dim + " dimensionOrigin(chunk)=" + st.getDimensionOrigin());
            for (Holder<StructureSet> hs : st.possibleStructureSets()) {
                StructureSet set = hs.value();
                if (!(set.placement() instanceof RandomSpreadStructurePlacement p)) continue;
                StringBuilder ss = new StringBuilder();
                for (var e : set.structures()) {
                    ss.append(name(e.structure())).append("(w=").append(e.weight()).append(",biomes=")
                            .append(e.structure().value().biomes().unwrapKey().map(k -> "#" + k.location()).orElse("direct"))
                            .append(",n=").append(e.structure().value().biomes().size()).append(") ");
                }
                out.println("## set " + name(hs) + " dim=" + dim + " spacing=" + p.spacing() + " separation=" + p.separation()
                        + " spread=" + p.spreadType() + " salt=" + call(p, "salt") + " frequency=" + call(p, "frequency")
                        + " freqMethod=" + call(p, "frequencyReductionMethod") + " exclusion=" + call(p, "exclusionZone")
                        + " locateOffset=" + p.locateOffset() + " structures=" + ss.toString().trim());
                for (int rz = -r; rz <= r; rz++) for (int rx = -r; rx <= r; rx++) {
                    ChunkPos cp = p.getPotentialStructureChunk(seed, rx * p.spacing(), rz * p.spacing());
                    boolean place = p.isStructureChunk(st, cp.x(), cp.z());
                    String valid = "-", struct = "-", startInfo = "-", bbox = "-";
                    if (place) {
                        StructureStart s = set.tryGenerateStartInChunk(g, REG, st, cp, hh, TEMPLATES, levelKey, sampler);
                        boolean ok = s != null && !s.getPieces().isEmpty();
                        valid = ok ? "1" : "0";
                        if (ok) {
                            struct = name(REG.lookupOrThrow(Registries.STRUCTURE).listElements()
                                    .filter(h -> h.value() == s.getStructure()).findFirst().orElseThrow());
                            var bb = s.getBoundingBox();
                            bbox = bb.minX() + "," + bb.minY() + "," + bb.minZ() + ".." + bb.maxX() + "," + bb.maxY() + "," + bb.maxZ();
                        }
                        // diagnostic: stub position for each candidate structure with always-true biome predicate
                        StringBuilder si = new StringBuilder();
                        for (var e : set.structures()) {
                            Structure sv = e.structure().value();
                            try {
                                Structure.GenerationContext ctx = new Structure.GenerationContext(REG, g, g.getBiomeSource(), sampler, rs,
                                        TEMPLATES, seed, cp, hh, h -> true);
                                var stub = sv.findValidGenerationPoint(ctx);
                                if (stub.isPresent()) {
                                    BlockPos bp = stub.get().position();
                                    Holder<Biome> b = res.lookup(QuartPos.fromBlock(bp.getX()), QuartPos.fromBlock(bp.getY()), QuartPos.fromBlock(bp.getZ()));
                                    si.append(name(e.structure())).append("@").append(bp.getX()).append(",").append(bp.getY()).append(",").append(bp.getZ())
                                            .append(":").append(name(b)).append(":inTag=").append(sv.biomes().contains(b) ? 1 : 0).append(res.lastTie.replace(" ", ":")).append(";");
                                } else si.append(name(e.structure())).append("@nostub;");
                            } catch (Throwable t) { si.append(name(e.structure())).append("@err:").append(t).append(";"); }
                        }
                        startInfo = si.toString();
                    }
                    out.println(dim + " " + name(hs) + " " + rx + " " + rz + " | " + cp.x() + " " + cp.z() + " place=" + (place ? 1 : 0)
                            + " valid=" + valid + " struct=" + struct + " start=" + startInfo + " bbox=" + bbox);
                }
            }
        }
    }

    // ------------------------------------------------------------------ strongholds
    static void strongholds(PrintStream out, String[] a) {
        long seed = Long.parseLong(a[1]);
        ChunkGenerator g = generator("normal", LevelStem.OVERWORLD);
        RandomState rs = randomState(g, seed);
        ChunkGeneratorStructureState st = g.createState(REG.lookupOrThrow(Registries.STRUCTURE_SET), rs, seed);
        st.ensureStructuresGenerated();
        Climate.Sampler sampler = rs.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        LevelHeightAccessor hh = heightOf(g);
        out.println("{\"seed\":" + seed + ",\"note\":\"ChunkGeneratorStructureState.getRingPositionsFor (biome-adjusted ring chunks, generation order); "
                + "valid=tryGenerateStartInChunk succeeded; startChunk/bbox from the real start\",\"sets\":[");
        boolean firstSet = true;
        for (Holder<StructureSet> hs : st.possibleStructureSets()) {
            if (!(hs.value().placement() instanceof ConcentricRingsStructurePlacement p)) continue;
            if (!firstSet) out.println(",");
            firstSet = false;
            List<ChunkPos> pos = st.getRingPositionsFor(p);
            out.println("{\"set\":\"" + name(hs) + "\",\"distance\":" + p.distance() + ",\"spread\":" + p.spread() + ",\"count\":" + p.count()
                    + ",\"preferredBiomesSize\":" + p.preferredBiomes().size() + ",\"salt\":" + call(p, "salt") + ",\"positions\":[");
            for (int i = 0; i < pos.size(); i++) {
                ChunkPos cp = pos.get(i);
                StructureStart s = hs.value().tryGenerateStartInChunk(g, REG, st, cp, hh, TEMPLATES, Level.OVERWORLD, sampler);
                boolean ok = s != null && !s.getPieces().isEmpty();
                String bb = "";
                if (ok) { var b = s.getBoundingBox(); bb = ",\"bbox\":[" + b.minX() + "," + b.minY() + "," + b.minZ() + "," + b.maxX() + "," + b.maxY() + "," + b.maxZ() + "]"; }
                out.print(" {\"i\":" + i + ",\"cx\":" + cp.x() + ",\"cz\":" + cp.z() + ",\"blockX\":" + (cp.x() * 16) + ",\"blockZ\":" + (cp.z() * 16)
                        + ",\"valid\":" + ok + bb + "}" + (i + 1 < pos.size() ? ",\n" : "\n"));
            }
            out.print("]}");
        }
        out.println("]}");
    }

    // ------------------------------------------------------------------ spawn
    static void spawn(PrintStream out, String[] a) {
        long seed = Long.parseLong(a[1]);
        String preset = a.length > 2 ? a[2] : "normal";
        NoiseBasedChunkGenerator g = (NoiseBasedChunkGenerator) generator(preset, LevelStem.OVERWORLD);
        RandomState rs = randomState(g, seed);
        NoiseGeneratorSettings s = g.generatorSettings().value();
        BlockPos sp = NoiseSpawnFinder.findSpawnPosition(s.spawnTarget(), rs.samplersWithContext(SamplerContext.builder().enableCaches().build()));
        ChunkPos origin = g.getOrigin(rs);
        out.println("{\"seed\":" + seed + ",\"preset\":\"" + preset + "\",\"noiseSpawnFinder\":[" + sp.getX() + "," + sp.getY() + "," + sp.getZ() + "],"
                + "\"originChunk\":[" + origin.x() + "," + origin.z() + "],\"originChunkCenterBlock\":[" + (origin.x() * 16 + 8) + "," + (origin.z() * 16 + 8) + "],"
                + "\"note\":\"MinecraftServer.setInitialSpawn: origin=ChunkGenerator.getOrigin(randomState) (NoiseSpawnFinder climate search -> ChunkPos.containing). "
                + "Then it spirals over chunks origin+-5 (11x11, up to 121 steps) calling PlayerSpawnFinder.getSpawnPosInChunk(level, chunk), which needs real generated blocks; "
                + "first non-null wins. Exact final spawn requires full terrain gen (blocks + surface + features), not reproduced here.\","
                + "\"spawnTargetPoints\":\"" + s.spawnTarget().toString().replace("\"", "'") + "\"}");
    }

    // ------------------------------------------------------------------ main
    static void dispatch(PrintStream out, String[] a) {
        switch (a[0]) {
            case "biomes" -> biomes(out, a);
            case "climate" -> climate(out, a);
            case "climategrid" -> climategrid(out, a);
            case "structures" -> structures(out, a);
            case "strongholds" -> strongholds(out, a);
            case "spawn" -> spawn(out, a);
            default -> throw new IllegalArgumentException("unknown mode " + a[0]);
        }
    }

    public static void main(String[] args) throws Exception {
        PrintStream realOut = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8");
        if (args.length == 0) {
            realOut.println("usage: biomes|climate|structures|strongholds|spawn|batch ...");
            return;
        }
        long t0 = System.currentTimeMillis();
        init();
        System.err.println("[oracle] registries loaded in " + (System.currentTimeMillis() - t0) + " ms");
        if (args[0].equals("batch")) {
            for (String line : Files.readAllLines(Paths.get(args[1]))) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\\s+");
                String outFile = parts[0];
                String[] cmd = Arrays.copyOfRange(parts, 1, parts.length);
                long t1 = System.currentTimeMillis();
                Path op = Paths.get(outFile);
                if (op.getParent() != null) Files.createDirectories(op.getParent());
                try (PrintStream ps = new PrintStream(new BufferedOutputStream(new FileOutputStream(outFile), 1 << 16), false, "UTF-8")) {
                    dispatch(ps, cmd);
                }
                System.err.println("[oracle] " + String.join(" ", cmd) + " -> " + outFile + " (" + (System.currentTimeMillis() - t1) + " ms)");
            }
        } else {
            PrintStream ps = new PrintStream(new BufferedOutputStream(new FileOutputStream(FileDescriptor.out), 1 << 16), false, "UTF-8");
            dispatch(ps, args);
            ps.flush();
        }
        System.exit(0);
    }
}
