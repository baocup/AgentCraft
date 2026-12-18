package baocup.builder.agent.component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

import baocup.builder.agent.TerrainSurvey;
import baocup.builder.agent.VoxelWorld;
import baocup.builder.util.Bounds;
import baocup.builder.util.Json;

/**
 * 构件施工的共享上下文：材质调色板、写入原语、逐列地形缓存、土方计量。
 *
 * <p>设计目标：Agent 只声明意图参数（位置 / 尺寸 / 风格 / 标高），
 * 由构件层产出「构造即正确」的几何 —— 闭合屋顶、连续女墙、贴地基础、正确朝向的楼梯。
 * 形状各异靠参数与组合，不靠每个 Agent 重写公式。
 */
public final class ComponentContext {
    /**
     * 逐列地形采样器。构件层不直接持有世界，避免在客户端工作线程上读 ClientLevel。
     * 服务端可传 {@link #live(Level, Bounds)}；客户端先在主线程预采样，再传 {@link #snapshot(Map)}。
     */
    @FunctionalInterface
    public interface GroundSampler {
        TerrainSurvey.Column column(int x, int z);
    }

    public final VoxelWorld world;
    public final Bounds bounds;
    /** 地形采样器；为 null 时构件退化为「按显式标高施工」，不做地形自适应。 */
    public final GroundSampler groundSampler;
    public final VoxelWorld.WriteResult result = new VoxelWorld.WriteResult();

    public String wall = "minecraft:stone_bricks";
    public String trim = "minecraft:smooth_stone";
    public String roof = "minecraft:dark_oak_planks";
    public String roofTrim = "minecraft:dark_oak_log";
    public String floor = "minecraft:oak_planks";
    public String foundation = "minecraft:cobblestone";
    public String glass = "minecraft:glass_pane";
    public String door = "minecraft:oak_door";
    public String stair = "minecraft:oak_stairs";
    public String fence = "minecraft:oak_fence";
    public String light = "minecraft:lantern";

    /** 挖方 / 填方 / 清除残留 的格数，用于土方报告。 */
    public int cut;
    public int fill;
    public int cleared;
    public final List<String> notes = new ArrayList<>();
    /** 构件自身发现的构造问题（供 validate_build 兜底与定点修复）。 */
    public final List<JsonObject> issues = new ArrayList<>();

    private final Map<Long, TerrainSurvey.Column> groundCache = new HashMap<>();
    private int budget = 200000;
    private int attempted;

    public ComponentContext(VoxelWorld world, Bounds bounds, GroundSampler groundSampler) {
        this.world = world;
        this.bounds = bounds;
        this.groundSampler = groundSampler;
    }

    /** 二维列键（与 groundCache 一致）。 */
    public static long columnKey(int x, int z) {
        return (((long) x) << 32) ^ (z & 0xFFFFFFFFL);
    }

    /** 直接读真实世界的采样器（服务端主线程用）。level 为 null 时返回 null。 */
    public static GroundSampler live(Level level, Bounds bounds) {
        if (level == null) {
            return null;
        }
        return (x, z) -> TerrainSurvey.column(level, x, z, bounds.y1, bounds.y2);
    }

    /** 预采样快照采样器（客户端工作线程用）：只查表，不碰世界。 */
    public static GroundSampler snapshot(Map<Long, TerrainSurvey.Column> map) {
        if (map == null) {
            return null;
        }
        return (x, z) -> map.get(columnKey(x, z));
    }

    public void budget(int maxCells) {
        this.budget = Math.max(1, maxCells);
    }

    public int limit() { return budget; }

    public List<TerrainSurvey.Column> sampled() {
        return groundCache.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(Map.Entry::getValue).toList();
    }

    private void reserve() {
        if (++attempted > budget) throw new IllegalArgumentException("达到构件操作上限 " + budget + "，请分段生成");
    }

    public void palette(JsonObject args, String type) {
        JsonObject nested = args != null && args.has("palette") && args.get("palette").isJsonObject()
                ? args.getAsJsonObject("palette") : null;
        String primary = material(args, nested, "block", "");
        if (!primary.isBlank()) {
            switch (type == null ? "" : type) {
                case "roof" -> roof = primary;
                case "stair" -> stair = primary;
                case "floor", "terrace" -> floor = primary;
                case "wall", "room", "tower", "arch" -> wall = primary;
                default -> { }
            }
        }
        // MCP 的公开契约使用 palette 对象；继续接受旧版顶层字段，兼容既有意图日志。
        wall = material(args, nested, "wall", wall);
        trim = material(args, nested, "trim", trim);
        roof = material(args, nested, "roof", roof);
        roofTrim = material(args, nested, "roofTrim", roofTrim);
        floor = material(args, nested, "floor", floor);
        foundation = material(args, nested, "foundation", foundation);
        glass = material(args, nested, "glass", glass);
        door = material(args, nested, "door", door);
        stair = material(args, nested, "stair", stair);
        fence = material(args, nested, "fence", fence);
        light = material(args, nested, "light", light);
    }

    private static String material(JsonObject args, JsonObject palette, String key, String fallback) {
        String value = palette == null ? "" : Json.str(palette, key, "");
        if (value.isBlank() && args != null && args.has(key) && args.get(key).isJsonPrimitive()
                && args.getAsJsonPrimitive(key).isString()) {
            value = Json.str(args, key, "");
        }
        if (value.isBlank()) {
            return fallback;
        }
        return value.contains(":") ? value : "minecraft:" + value;
    }

    public void put(int x, int y, int z, String block) {
        put(x, y, z, block, "");
    }

    public void put(int x, int y, int z, String block, String state) {
        reserve();
        world.write(result, x, y, z, block, state, false);
        rejectInvalid();
    }

    /** 只在空位放置，不覆盖已有构件（例如门塔与城墙交接处）。 */
    public void putIfAbsent(int x, int y, int z, String block) {
        reserve();
        world.write(result, x, y, z, block, "", true);
        rejectInvalid();
    }

    public void clear(int x, int y, int z) {
        var existing = world.get(x, y, z);
        if (existing != null && !VoxelWorld.isAir(existing)) {
            cut++;
        }
        put(x,y,z,"minecraft:air");
        cleared++;
    }

    private void rejectInvalid() {
        if (!result.rejections.isEmpty()) {
            var r = result.rejections.getFirst();
            throw new IllegalArgumentException(r.reason() + " [" + r.x() + "," + r.y() + "," + r.z() + "]");
        }
    }

    public void box(int x1, int y1, int z1, int x2, int y2, int z2, String block) {
        for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++) {
            for (int x = Math.min(x1, x2); x <= Math.max(x1, x2); x++) {
                for (int z = Math.min(z1, z2); z <= Math.max(z1, z2); z++) {
                    put(x, y, z, block);
                }
            }
        }
    }

    public void clearBox(int x1, int y1, int z1, int x2, int y2, int z2) {
        for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++) {
            for (int x = Math.min(x1, x2); x <= Math.max(x1, x2); x++) {
                for (int z = Math.min(z1, z2); z <= Math.max(z1, z2); z++) {
                    clear(x, y, z);
                }
            }
        }
    }

    /** 逐列精确地表（1 格分辨率，带缓存）。没有地形采样器时返回 null。 */
    public TerrainSurvey.Column ground(int x, int z) {
        if (groundSampler == null) {
            return null;
        }
        long key = columnKey(x, z);
        TerrainSurvey.Column cached = groundCache.get(key);
        if (cached != null) {
            return cached;
        }
        if (groundCache.size() >= budget) throw new IllegalArgumentException("构件地形足迹超过预算");
        TerrainSurvey.Column column = groundSampler.column(x, z);
        if (column == null || !column.loaded() || column.x() != x || column.z() != z
                || column.lava() || column.protect()) {
            throw new IllegalArgumentException("足迹未加载、受保护或含熔岩 [" + x + "," + z + "]");
        }
        groundCache.put(key, column);
        return column;
    }

    /** 地表固体顶面 Y；未知时返回 fallback。 */
    public int groundY(int x, int z, int fallback) {
        var column = ground(x, z);
        if (column == null || !column.loaded() || column.supportY() == TerrainSurvey.NONE) {
            if (groundSampler != null) throw new IllegalArgumentException("足迹支撑未知 " + x + "," + z);
            return fallback;
        }
        return column.supportY();
    }

    public boolean water(int x, int z) {
        var column = ground(x, z);
        return column != null && column.water();
    }

    public void note(String text) {
        notes.add(text);
    }

    public void issue(String kind, int x, int y, int z, String detail) {
        JsonObject o = new JsonObject();
        o.addProperty("kind", kind);
        o.addProperty("x", x);
        o.addProperty("y", y);
        o.addProperty("z", z);
        o.addProperty("detail", detail);
        issues.add(o);
    }

    /** 土方与施工计量，回执给 Agent 判断「设计标高与地形能否温和衔接」。 */
    public JsonObject earthwork() {
        JsonObject o = new JsonObject();
        o.addProperty("cut", cut);
        o.addProperty("fill", fill);
        o.addProperty("cleared", cleared);
        o.addProperty("placed", result.placed);
        o.addProperty("removed", result.removed);
        return o;
    }

    public JsonArray issuesJson() {
        JsonArray array = new JsonArray();
        for (JsonObject issue : issues) {
            array.add(issue);
        }
        return array;
    }

    public JsonArray notesJson() {
        JsonArray array = new JsonArray();
        for (String note : notes) {
            array.add(note);
        }
        return array;
    }

    /** 解析 [x,z] 路径点列。 */
    public static List<int[]> path(JsonObject args, String key) {
        List<int[]> out = new ArrayList<>();
        JsonArray array = args.getAsJsonArray(key);
        if (array == null) {
            return out;
        }
        for (var element : array) {
            if (!element.isJsonArray() || element.getAsJsonArray().size()!=2) {
                throw new IllegalArgumentException(key+" 需要 [x,z] 点列");
            }
            JsonArray point = element.getAsJsonArray();
            out.add(new int[]{point.get(0).getAsInt(), point.get(1).getAsInt()});
        }
        return out;
    }

    /** 解析 footprint：[x1,z1,x2,z2] 或 {x1,z1,x2,z2}。 */
    public static int[] footprint(JsonObject args, String key) {
        if (!args.has(key)) return null;
        JsonArray array = args.get(key).isJsonArray() ? args.getAsJsonArray(key) : null;
        if (array != null && array.size() == 4) {
            int[] box = {array.get(0).getAsInt(), array.get(1).getAsInt(),
                    array.get(2).getAsInt(), array.get(3).getAsInt()};
            return new int[]{Math.min(box[0], box[2]), Math.min(box[1], box[3]),
                    Math.max(box[0], box[2]), Math.max(box[1], box[3])};
        }
        JsonObject o = args.get(key).isJsonObject() ? args.getAsJsonObject(key) : null;
        if (o != null) {
            int x1 = Json.integer(o, "x1", 0), z1 = Json.integer(o, "z1", 0);
            int x2 = Json.integer(o, "x2", x1), z2 = Json.integer(o, "z2", z1);
            return new int[]{Math.min(x1, x2), Math.min(z1, z2), Math.max(x1, x2), Math.max(z1, z2)};
        }
        return null;
    }

    public boolean inBounds(int x, int y, int z) {
        return bounds == null || bounds.contains(x, y, z);
    }

    public BlockPos pos(int x, int y, int z) {
        return new BlockPos(x, y, z);
    }
}
