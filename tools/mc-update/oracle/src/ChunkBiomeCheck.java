import java.io.*;
import java.util.*;

import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.NoiseBiomeResolver;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;

/**
 * Checks that the point-sampled biome oracle (BiomeSource.createUncachedResolver -> Climate.Sampler.sample, the path used by
 * Oracle 'biomes') equals what real chunk generation stores (ChunkGenerator.createNoiseBiomes on a ProtoChunk, which uses
 * the volume/buffer sampling path createResolverForChunk).
 * usage: ChunkBiomeCheck <seed> <chunkRadius> [normal|large] [stride]
 */
public class ChunkBiomeCheck {
    public static void main(String[] a) throws Exception {
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8");
        Oracle.init();
        long seed = Long.parseLong(a[0]);
        int r = Integer.parseInt(a[1]);
        String preset = a.length > 2 ? a[2] : "normal";
        int stride = a.length > 3 ? Integer.parseInt(a[3]) : 1;
        ChunkGenerator g = Oracle.generator(preset, LevelStem.OVERWORLD);
        LevelHeightAccessor hh = Oracle.heightOf(g);
        RandomState rs = Oracle.randomState(g, seed);
        NoiseBiomeResolver res = g.getBiomeSource().createUncachedResolver(rs);
        PalettedContainerFactory pcf = PalettedContainerFactory.create((RegistryAccess) Oracle.REG);
        long total = 0, mism = 0, ties = 0, tieMism = 0;
        Oracle.Det det = new Oracle.Det(g.getBiomeSource(), rs);
        int minQy = hh.getMinY() >> 2, nQy = hh.getHeight() >> 2;
        for (int cz = -r; cz <= r; cz += stride) for (int cx = -r; cx <= r; cx += stride) {
            ProtoChunk pc = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, hh, pcf, null);
            g.createNoiseBiomes(rs, Blender.empty(), pc, pcf).get();
            for (int qy = minQy; qy < minQy + nQy; qy++) for (int dz = 0; dz < 4; dz++) for (int dx = 0; dx < 4; dx++) {
                int qx = cx * 4 + dx, qz = cz * 4 + dz;
                Holder<Biome> chunkB = pc.getNoiseBiomeChunk().getNoiseBiome(qx, qy, qz);
                Holder<Biome> pointB = det.lookup(qx, qy, qz);
                total++;
                if (!det.lastTie.isEmpty()) ties++;
                if (!chunkB.equals(pointB)) {
                    if (det.lastTie.isEmpty()) {
                        if (mism < 20) out.println("MISMATCH(non-tie) q=" + qx + "," + qy + "," + qz + " chunk=" + Oracle.name(chunkB) + " oracle=" + Oracle.name(pointB));
                        mism++;
                    } else tieMism++;
                }
            }
        }
        out.println("seed=" + seed + " preset=" + preset + " chunks r=" + r + " stride=" + stride + " quarts compared=" + total + " non-tie mismatches=" + mism
                + " exact-fitness-tie quarts=" + ties + " (of which chunk-gen picked the other tied biome: " + tieMism + ")");
        System.exit(0);
    }
}
