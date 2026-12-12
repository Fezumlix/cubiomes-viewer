import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.JsonOps;
import net.minecraft.world.level.biome.Climate;

import java.io.FileReader;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * Builds Minecraft's Climate.RTree (using the game's own code) from a
 * biome_parameters report and dumps it in pre-order:
 *   N <depth> <nchildren> <7 x (min max)>
 *   L <depth> <biome>     <7 x (min max)>
 */
public class DumpTree {
    public static void main(String[] args) throws Exception {
        JsonObject root = JsonParser.parseReader(new FileReader(args[0])).getAsJsonObject();
        JsonArray arr = root.getAsJsonArray("biomes");
        List<Pair<Climate.ParameterPoint, String>> list = new ArrayList<>();
        for (JsonElement e : arr) {
            JsonObject o = e.getAsJsonObject();
            Climate.ParameterPoint pp = Climate.ParameterPoint.CODEC
                    .parse(JsonOps.INSTANCE, o.get("parameters")).getOrThrow();
            list.add(Pair.of(pp, o.get("biome").getAsString()));
        }
        Class<?> rtree = Class.forName("net.minecraft.world.level.biome.Climate$RTree");
        java.lang.reflect.Method create = rtree.getDeclaredMethod("create", List.class, int.class);
        create.setAccessible(true);
        Object tree = create.invoke(null, list, Integer.parseInt(args[2]));
        Field fRoot = rtree.getDeclaredField("root");
        fRoot.setAccessible(true);
        Object node = fRoot.get(tree);
        try (PrintWriter out = new PrintWriter(args[1])) {
            dump(out, node, 0);
        }
    }

    static Field field(Class<?> c, String name) throws Exception {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try {
                Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(name);
    }

    static void dump(PrintWriter out, Object node, int depth) throws Exception {
        Climate.Parameter[] ps = (Climate.Parameter[]) field(node.getClass(), "parameterSpace").get(node);
        StringBuilder sb = new StringBuilder();
        for (Climate.Parameter p : ps) sb.append(' ').append(p.min()).append(' ').append(p.max());
        String cls = node.getClass().getSimpleName();
        if (cls.equals("Leaf")) {
            Object v = field(node.getClass(), "value").get(node);
            out.println("L " + depth + " " + v + sb);
        } else {
            Object[] ch = (Object[]) field(node.getClass(), "children").get(node);
            out.println("N " + depth + " " + ch.length + sb);
            for (Object c : ch) dump(out, c, depth + 1);
        }
    }
}
