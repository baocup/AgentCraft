package baocup.builder.agent;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.util.*;

/** 方块状态统一序列化。只将声明的稳定属性纳入普通对账，回滚冲突检查使用完整状态。 */
public final class BlockStates {
    private BlockStates() {}

    public static String full(BlockState state) {
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        if (state.getProperties().isEmpty()) return id;
        StringJoiner pairs = new StringJoiner(",", id + "[", "]");
        state.getProperties().stream().sorted(Comparator.comparing(Property::getName))
                .forEach(p -> pairs.add(p.getName() + "=" + value(state, p)));
        return pairs.toString();
    }

    private static <T extends Comparable<T>> String value(BlockState state, Property<T> p) {
        return p.getName(state.getValue(p));
    }

    public static BlockState parse(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 1024) return null;
        if (raw.contains("[") && (!raw.endsWith("]") || raw.indexOf('[') != raw.lastIndexOf('['))) return null;
        BlockState state = BlockIndex.toState(raw);
        if (state == null || !raw.contains("[")) return state;
        var actual = properties(full(state));
        String body = raw.substring(raw.indexOf('[') + 1, raw.length() - 1);
        for (String item : body.split(",", -1)) {
            String[] kv = item.trim().split("=", -1);
            if (kv.length != 2 || !kv[1].trim().equals(actual.remove(kv[0].trim()))) return null;
        }
        return state;
    }

    /** 保留调用者声明的属性，规范顺序后再比较与存档。 */
    public static String canonical(String block, String properties) {
        String id = block.trim().toLowerCase(Locale.ROOT);
        if (properties != null && !properties.isBlank()) {
            if (id.contains("[")) return null;
            id += "[" + properties.trim().toLowerCase(Locale.ROOT) + "]";
        }
        if (parse(id) == null) return null;
        if (!id.contains("[")) return base(id);
        StringJoiner result = new StringJoiner(",", base(id) + "[", "]");
        new TreeMap<>(properties(id)).forEach((k,v) -> result.add(k.trim()+"="+v.trim()));
        return result.toString();
    }

    public static String base(String state) {
        int i = state.indexOf('[');
        String id = i < 0 ? state : state.substring(0, i);
        return id.contains(":") ? id : "minecraft:" + id;
    }

    public static Map<String, String> properties(String state) {
        Map<String, String> out = new LinkedHashMap<>();
        int i = state.indexOf('[');
        if (i >= 0 && state.endsWith("]")) {
            for (String pair : state.substring(i + 1, state.length() - 1).split(",")) {
                int eq = pair.indexOf('=');
                if (eq > 0) out.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
            }
        }
        return out;
    }

    public enum Difference { MATCH, UNKNOWN, MISSING, MATERIAL, PROPERTY, CLEARANCE, NATURAL }

    public static Difference compare(Placement expected, String actual, boolean strict, boolean allowNatural) {
        String want = base(expected.block), got = base(actual);
        boolean air = Set.of("minecraft:air", "minecraft:cave_air", "minecraft:void_air").contains(got);
        if (expected.air()) return air ? Difference.MATCH : Difference.CLEARANCE;
        if (air) return Difference.MISSING;
        if (!want.equals(got)) {
            if (allowNatural && !strict && (want.equals("minecraft:grass_block") && got.equals("minecraft:dirt")
                    || want.equals("minecraft:dirt") && got.equals("minecraft:grass_block"))) {
                return Difference.NATURAL;
            }
            return Difference.MATERIAL;
        }
        if (expected.version == 0 && (expected.state == null || expected.state.isBlank())
                && actual.contains("[")) return Difference.UNKNOWN;
        Map<String, String> props = properties(actual);
        for (var pair : properties(expected.fullState()).entrySet()) {
            if (!strict && !STABLE.contains(pair.getKey())) continue;
            if (!pair.getValue().equals(props.get(pair.getKey()))) return Difference.PROPERTY;
        }
        return Difference.MATCH;
    }

    private static final Set<String> STABLE = Set.of("axis", "facing", "half", "type", "part", "hinge",
            "face", "rotation", "attachment", "hanging", "layers", "slab_type", "vertical_direction");
}
