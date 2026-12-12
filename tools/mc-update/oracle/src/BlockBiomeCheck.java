import java.io.*;
import java.util.*;

import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;

/**
 * 26.4 bakes per-BLOCK biomes into chunk sections in the 'biomes' chunk step:
 *   ChunkStatusTasks.generateBiomes -> ChunkGenerator.createBiomes(resolver over the 3x3 neighbour chunks' NoiseBiomeChunks)
 *   -> ChunkAccess.fillBiomes(new CachedChunkBiomeResolver(chunk, resolver, BiomeManager.obfuscateSeed(seed)))
 * This replays that path for chunks and compares every block biome with
 *   (a) BiomeManager(sameNoiseResolver, obfuscateSeed(seed)).getBiome(x,y,z)  -> is the baked result the classic voronoi zoom?
 *   (b) the Oracle 'biomes' scale-1 path (deterministic hint-free lookup)        -> differences only expected at exact fitness ties
 * usage: BlockBiomeCheck <seed> <chunkRadius> <stride> [normal|large]
 */
public class BlockBiomeCheck {
    public static void main(String[] a) throws Exception {
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8");
        Oracle.init();
        long seed = Long.parseLong(a[0]);
        int r = Integer.parseInt(a[1]), stride = Integer.parseInt(a[2]);
        String preset = a.length > 3 ? a[3] : "normal";
        ChunkGenerator g = Oracle.generator(preset, LevelStem.OVERWORLD);
        LevelHeightAccessor hh = Oracle.heightOf(g);
        RandomState rs = Oracle.randomState(g, seed);
        PalettedContainerFactory pcf = PalettedContainerFactory.create((RegistryAccess) Oracle.REG);
        Oracle.Det det = new Oracle.Det(g.getBiomeSource(), rs);
        BiomeManager oracleBm = new BiomeManager(det::lookup, BiomeManager.obfuscateSeed(seed));
        long total = 0, mA = 0, mB = 0, mBtie = 0;
        for (int cz = -r; cz <= r; cz += stride) for (int cx = -r; cx <= r; cx += stride) {
            Map<Long, ProtoChunk> nb = new HashMap<>();
            for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
                ProtoChunk pc = new ProtoChunk(new ChunkPos(cx + dx, cz + dz), UpgradeData.EMPTY, hh, pcf, null);
                g.createNoiseBiomes(rs, Blender.empty(), pc, pcf).get();
                nb.put(ChunkPos.pack(cx + dx, cz + dz), pc);
            }
            NoiseBiomeResolver nres = (qx, qy, qz) -> nb.get(ChunkPos.pack(qx >> 2, qz >> 2)).getNoiseBiomeChunk().getNoiseBiome(qx, qy, qz);
            ProtoChunk center = nb.get(ChunkPos.pack(cx, cz));
            g.createBiomes(nres, rs, center).get();
            center.setPersistedStatus(net.minecraft.world.level.chunk.status.ChunkStatus.BIOMES);
            BiomeManager bm = new BiomeManager(nres, BiomeManager.obfuscateSeed(seed));
            for (int by = hh.getMinY(); by < hh.getMaxY(); by++) for (int lz = 0; lz < 16; lz++) for (int lx = 0; lx < 16; lx++) {
                int bx = cx * 16 + lx, bz = cz * 16 + lz;
                Holder<Biome> baked = center.getBiome(bx, by, bz);
                Holder<Biome> vor = bm.getBiome(bx, by, bz);
                total++;
                if (!baked.equals(vor)) {
                    if (mA < 10) out.println("BAKED!=VORONOI b=" + bx + "," + by + "," + bz + " baked=" + Oracle.name(baked) + " voronoi=" + Oracle.name(vor));
                    mA++;
                }
                Holder<Biome> orc = oracleBm.getBiome(bx, by, bz);
                if (!baked.equals(orc)) {
                    if (det.lastTie.isEmpty()) {
                        if (mB < 10) out.println("BAKED!=ORACLE(non-tie) b=" + bx + "," + by + "," + bz + " baked=" + Oracle.name(baked) + " oracle=" + Oracle.name(orc));
                        mB++;
                    } else mBtie++;
                }
            }
        }
        out.println("seed=" + seed + " preset=" + preset + " r=" + r + " stride=" + stride + " blocks=" + total
                + " baked!=BiomeManager-voronoi(same noise biomes): " + mA
                + " ; baked!=oracle scale1 (non-tie): " + mB + " ; tie-only differences: " + mBtie);
        System.exit(0);
    }
}
