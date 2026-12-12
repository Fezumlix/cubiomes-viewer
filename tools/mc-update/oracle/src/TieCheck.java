import java.io.*;
import java.lang.reflect.*;
import com.mojang.datafixers.util.Pair;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

/** usage: TieCheck <seed> <qx> <qy> <qz> [preset] : lists all parameter-list entries with minimal fitness at that quart */
public class TieCheck {
    public static void main(String[] a) throws Exception {
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8");
        Oracle.init();
        long seed = Long.parseLong(a[0]);
        int qx = Integer.parseInt(a[1]), qy = Integer.parseInt(a[2]), qz = Integer.parseInt(a[3]);
        var g = Oracle.generator(a.length > 4 ? a[4] : "normal", LevelStem.OVERWORLD);
        RandomState rs = Oracle.randomState(g, seed);
        Climate.TargetPoint tp = rs.createClimateSampler(SamplerContext.EMPTY_UNCACHED).sample(qx, qy, qz);
        Method pm = MultiNoiseBiomeSource.class.getDeclaredMethod("parameters");
        pm.setAccessible(true);
        @SuppressWarnings("unchecked")
        Climate.ParameterList<Holder<Biome>> pl = (Climate.ParameterList<Holder<Biome>>) pm.invoke(g.getBiomeSource());
        long best = Long.MAX_VALUE;
        for (Pair<Climate.ParameterPoint, Holder<Biome>> p : pl.values()) best = Math.min(best, p.getFirst().fitness(tp));
        out.println("target=" + tp + " minFitness=" + best);
        for (Pair<Climate.ParameterPoint, Holder<Biome>> p : pl.values())
            if (p.getFirst().fitness(tp) == best) out.println("  best: " + Oracle.name(p.getSecond()) + " " + p.getFirst());
        out.println("findValueBruteForce=" + Oracle.name(pl.findValueBruteForce(tp)) + " findValue(fresh thread hint)=" + Oracle.name(pl.findValue(tp)));
        System.exit(0);
    }
}
