import java.io.*;
import java.lang.reflect.*;
import java.util.*;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.synth.*;

/**
 * Compares the game's 26.4 NormalNoise output with
 *  (a) a re-implementation of the 1.21.x double-precision NormalNoise/PerlinNoise/ImprovedNoise algorithm
 *      using the SAME permutation tables/offsets (pulled from the 26.4 objects), and
 *  (b) a re-implementation of the 26.4 float algorithm (to verify the recipe for the C port is bit exact).
 * usage: NoiseCompare <seed> <nPoints> [noise names...]
 */
public class NoiseCompare {
    static PrintStream OUT;
    static { try { OUT = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8"); } catch (Exception e) { throw new RuntimeException(e); } }
    static Field f(Class<?> c, String n) throws Exception { Field x = c.getDeclaredField(n); x.setAccessible(true); return x; }

    // ---------------- 26.4 float emulation
    static final int[][] G = {{1,1,0},{-1,1,0},{1,-1,0},{-1,-1,0},{1,0,1},{-1,0,1},{1,0,-1},{-1,0,-1},{0,1,1},{0,-1,1},{0,1,-1},{0,-1,-1},{1,1,0},{0,-1,1},{-1,1,0},{0,-1,-1}};
    static final double HALF = Math.nextDown(16777216.0);
    static double wrap264(double x) {
        if (x >= -HALF && x < HALF) return x;
        return x - Math.floor(x / 33554432.0 + 0.5) * 33554432.0;
    }
    static double wrap121(double x) { return x - (double) floorL(x / 3.3554432E7 + 0.5) * 3.3554432E7; }
    static long floorL(double d) { long l = (long) d; return d < (double) l ? l - 1L : l; }
    static int floorI(double d) { int i = (int) d; return d < (double) i ? i - 1 : i; }

    static int p(byte[] perm, int i) { return perm[i & 255] & 255; }
    static float gdf(int h, float x, float y, float z) { int[] g = G[h & 15]; return (float) g[0] * x + (float) g[1] * y + (float) g[2] * z; }
    static double gdd(int h, double x, double y, double z) { int[] g = G[h & 15]; return (double) g[0] * x + (double) g[1] * y + (double) g[2] * z; }
    static float ssf(float x) { return x * x * x * (x * (x * 6.0f - 15.0f) + 10.0f); }
    static double ssd(double x) { return x * x * x * (x * (x * 6.0 - 15.0) + 10.0); }
    static float lf(float t, float a, float b) { return a + t * (b - a); }
    static double ld(double t, double a, double b) { return a + t * (b - a); }

    static float perlinF(byte[] pm, double ox, double oy, double oz, double x, double y, double z) {
        double xd = wrap264(x) + ox, yd = wrap264(y) + oy, zd = wrap264(z) + oz;
        int i = floorI(xd), j = floorI(yd), k = floorI(zd);
        float fx = (float) (xd - i), fy = (float) (yd - j), fz = (float) (zd - k);
        int a = p(pm, i), b = p(pm, i + 1);
        int aa = p(pm, a + j), ab = p(pm, a + j + 1), ba = p(pm, b + j), bb = p(pm, b + j + 1);
        float d000 = gdf(p(pm, aa + k), fx, fy, fz);
        float d100 = gdf(p(pm, ba + k), fx - 1f, fy, fz);
        float d010 = gdf(p(pm, ab + k), fx, fy - 1f, fz);
        float d110 = gdf(p(pm, bb + k), fx - 1f, fy - 1f, fz);
        float d001 = gdf(p(pm, aa + k + 1), fx, fy, fz - 1f);
        float d101 = gdf(p(pm, ba + k + 1), fx - 1f, fy, fz - 1f);
        float d011 = gdf(p(pm, ab + k + 1), fx, fy - 1f, fz - 1f);
        float d111 = gdf(p(pm, bb + k + 1), fx - 1f, fy - 1f, fz - 1f);
        float sx = ssf(fx), sy = ssf(fy), sz = ssf(fz);
        return lf(sz, lf(sy, lf(sx, d000, d100), lf(sx, d010, d110)), lf(sy, lf(sx, d001, d101), lf(sx, d011, d111)));
    }

    static double perlinD(byte[] pm, double ox, double oy, double oz, double x, double y, double z) {
        double xd = x + ox, yd = y + oy, zd = z + oz;
        int i = floorI(xd), j = floorI(yd), k = floorI(zd);
        double fx = xd - i, fy = yd - j, fz = zd - k;
        int a = p(pm, i), b = p(pm, i + 1);
        int aa = p(pm, a + j), ab = p(pm, a + j + 1), ba = p(pm, b + j), bb = p(pm, b + j + 1);
        double d000 = gdd(p(pm, aa + k), fx, fy, fz);
        double d100 = gdd(p(pm, ba + k), fx - 1, fy, fz);
        double d010 = gdd(p(pm, ab + k), fx, fy - 1, fz);
        double d110 = gdd(p(pm, bb + k), fx - 1, fy - 1, fz);
        double d001 = gdd(p(pm, aa + k + 1), fx, fy, fz - 1);
        double d101 = gdd(p(pm, ba + k + 1), fx - 1, fy, fz - 1);
        double d011 = gdd(p(pm, ab + k + 1), fx, fy - 1, fz - 1);
        double d111 = gdd(p(pm, bb + k + 1), fx - 1, fy - 1, fz - 1);
        double sx = ssd(fx), sy = ssd(fy), sz = ssd(fz);
        return ld(sz, ld(sy, ld(sx, d000, d100), ld(sx, d010, d110)), ld(sy, ld(sx, d001, d101), ld(sx, d011, d111)));
    }

    public static void main(String[] args) throws Exception {
        Oracle.init();
        long seed = Long.parseLong(args[0]);
        int n = Integer.parseInt(args[1]);
        String[] names = args.length > 2 ? Arrays.copyOfRange(args, 2, args.length)
                : new String[]{"temperature", "vegetation", "continentalness", "erosion", "ridge", "offset", "temperature_large", "continentalness_large"};
        var gen = Oracle.generator("normal", LevelStem.OVERWORLD);
        RandomState rs = Oracle.randomState(gen, seed);
        Class<?> layerC = Class.forName("net.minecraft.world.level.levelgen.synth.NoiseStack$Layer");
        Field layersF = f(NoiseStack.class, "layers");
        Field permsF = f(GradientNoise.class, "perms"), oxF = f(GradientNoise.class, "offsetX"), oyF = f(GradientNoise.class, "offsetY"), ozF = f(GradientNoise.class, "offsetZ");
        Field paramsF = f(NormalNoise.class, "parameters"), nfF = f(NormalNoise.class, "normalizationFactor");
        Class<?> parC = Class.forName("net.minecraft.world.level.levelgen.synth.NormalNoise$Parameters");
        Field baF = f(parC, "baseAmplitude"), boF = f(parC, "baseOctave"), ocF = f(parC, "octaveCount"), amF = f(parC, "amplitudeModifiers"), normF = f(parC, "normalize");
        Method lNoise = layerC.getMethod("noise"), lFreq = layerC.getMethod("frequency"), lAmp = layerC.getMethod("amplitude");
        OUT.println("seed=" + seed + " points=" + n);
        Random R = new Random(12345);
        for (String nm : names) {
            ResourceKey<NormalNoise> key = ResourceKey.create(Registries.NOISE, Identifier.withDefaultNamespace(nm));
            NormalNoise nn = Oracle.REG.lookupOrThrow(Registries.NOISE).getOrThrow(key).value();
            Object par = paramsF.get(nn);
            double ba = baF.getDouble(par); int bo = boF.getInt(par), oc = ocF.getInt(par);
            List<Double> mods = new ArrayList<>((List<Double>) amF.get(par));
            if (mods.isEmpty()) for (int i = 0; i < oc; i++) mods.add(1.0);
            double nf = nfF.getDouble(nn);
            // 1.21 constants
            int first = -1, last = -1;
            for (int i = 0; i < oc; i++) if (mods.get(i) != 0.0) { if (first < 0) first = i; last = i; }
            double vf121 = (1.0 / 6.0) / (0.1 * (1.0 + 1.0 / (last - first + 1)));
            double lowest = Math.pow(2.0, oc - 1) / (Math.pow(2.0, oc) - 1.0);
            Noise noise = rs.getOrCreateNoise(key);
            Object[] layers = (Object[]) layersF.get(noise);
            // map layers: octave-major, [first, second] per nonzero octave
            int L = layers.length;
            byte[][] pm = new byte[L][]; double[] ox = new double[L], oy = new double[L], oz = new double[L], fr = new double[L]; float[] am = new float[L];
            for (int i = 0; i < L; i++) {
                Object pn = lNoise.invoke(layers[i]);
                pm[i] = (byte[]) permsF.get(pn); ox[i] = oxF.getDouble(pn); oy[i] = oyF.getDouble(pn); oz[i] = ozF.getDouble(pn);
                fr[i] = (double) lFreq.invoke(layers[i]); am[i] = (float) lAmp.invoke(layers[i]);
            }
            List<Integer> octs = new ArrayList<>();
            for (int i = 0; i < oc; i++) if (mods.get(i) != 0.0) octs.add(i);
            OUT.printf(Locale.ROOT, "%n== %s: base_octave=%d octave_count=%d mods=%s base_amplitude=%.17g normalize=%s%n", nm, bo, oc, mods, ba, normF.get(par));
            OUT.printf(Locale.ROOT, "   normalizationFactor(26.4)=%.17g  nf*base_amplitude=%.17g  1.21 valueFactor=%.17g  ratio=%.17g%n", nf, nf * ba, vf121, nf * ba / vf121);
            int ampMismatch = 0;
            for (int t = 0; t < octs.size(); t++) {
                int i = octs.get(t);
                double amp121 = vf121 * mods.get(i) * lowest * Math.pow(0.5, i);   // 1.21 effective weight of octave i
                double amp264d = nf * ba * lowest * Math.pow(0.5, i) * mods.get(i);
                float amp264 = am[2 * t];
                if ((float) amp121 != amp264) ampMismatch++;
                if (t < 3 || t == octs.size() - 1)
                    OUT.printf(Locale.ROOT, "   octave %d (idx %d): freq=%.10g/%.10g  layerAmp(float)=%.9g  amp264(double)=%.17g  amp121(double)=%.17g  (float)amp121==layerAmp:%s%n",
                            bo + i, i, fr[2 * t], fr[2 * t + 1], amp264, amp264d, amp121, (float) amp121 == amp264);
            }
            OUT.println("   octaves whose float layer amplitude != (float)1.21-amplitude: " + ampMismatch + "/" + octs.size());
            // sample
            long emuMismatch = 0, qMismatch = 0, q4Mismatch = 0; double maxDiff = 0, sumDiff = 0;
            for (int s = 0; s < n; s++) {
                double x, y, z;
                if (s % 2 == 0) { x = R.nextInt(200001) - 100000; y = R.nextInt(400) - 64; z = R.nextInt(200001) - 100000; } // block-ish ints
                else { x = (R.nextDouble() - 0.5) * 2e6; y = (R.nextDouble() - 0.5) * 600; z = (R.nextDouble() - 0.5) * 2e6; }
                float game = noise.get(x, y, z);
                // 26.4 emulation (interleaved float accumulation)
                float acc = 0f;
                for (int i = 0; i < L; i++) acc += am[i] * perlinF(pm[i], ox[i], oy[i], oz[i], x * fr[i], y * fr[i], z * fr[i]);
                if (Float.floatToRawIntBits(acc) != Float.floatToRawIntBits(game)) emuMismatch++;
                // 1.21 double algorithm
                double a1 = 0, a2 = 0;
                double xs = x * 1.0181268882175227, ys = y * 1.0181268882175227, zs = z * 1.0181268882175227;
                for (int t = 0; t < octs.size(); t++) {
                    int i = octs.get(t);
                    double inF = Math.pow(2.0, bo + i), vF = lowest / Math.pow(2.0, i);
                    int l1 = 2 * t, l2 = 2 * t + 1;
                    a1 += mods.get(i) * perlinD(pm[l1], ox[l1], oy[l1], oz[l1], wrap121(x * inF), wrap121(y * inF), wrap121(z * inF)) * vF;
                    a2 += mods.get(i) * perlinD(pm[l2], ox[l2], oy[l2], oz[l2], wrap121(xs * inF), wrap121(ys * inF), wrap121(zs * inF)) * vF;
                }
                double v121 = (a1 + a2) * vf121;
                double d = Math.abs(v121 - game);
                maxDiff = Math.max(maxDiff, d); sumDiff += d;
                if ((long) (v121 * 10000.0) != (long) (game * 10000.0f)) qMismatch++;
                if ((long) ((float) v121 * 10000.0f) != (long) (game * 10000.0f)) q4Mismatch++;
            }
            OUT.printf(Locale.ROOT, "   26.4 float re-implementation vs game NoiseStack.get: %d/%d bit mismatches%n", emuMismatch, n);
            OUT.printf(Locale.ROOT, "   1.21 double algorithm vs game: max|diff|=%.3g mean|diff|=%.3g ; quantized (long)(v*1e4) mismatches: %d/%d (%.4f%%)%n",
                    maxDiff, sumDiff / n, qMismatch, n, 100.0 * qMismatch / n);
        }
        System.exit(0);
    }
}
