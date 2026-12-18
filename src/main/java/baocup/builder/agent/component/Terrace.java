package baocup.builder.agent.component;

import com.google.gson.JsonObject;

import baocup.builder.util.Json;

/**
 * 台地 / 场地平整构件：terrain-aware 挖填 + 内建「清 footprint 上方残留」。
 *
 * <p>实测两个根因在这里消除：
 * <ul>
 *   <li>掏空高度不足留「洞穴顶」（事后靠 uncover 补）→ 这里默认清到原地表 + 树高；</li>
 *   <li>设计标高与地形无法温和衔接时 silently 浮空或硬平整平 → 这里给土方报告与坡度拒绝，
 *       保护「不整山移除」。</li>
 * </ul>
 */
public final class Terrace {
    private Terrace() {
    }

    public static JsonObject build(ComponentContext ctx, JsonObject args) {
        int[] fp = ComponentContext.footprint(args, "footprint");
        if (fp == null) {
            return error("需要 footprint [x1,z1,x2,z2]");
        }
        int x1 = fp[0], z1 = fp[1], x2 = fp[2], z2 = fp[3];
        int fallback = ctx.bounds == null ? 64 : ctx.bounds.y1;
        int level = Json.integer(args, "level", Integer.MIN_VALUE);
        int skirt = Math.max(0, Json.integer(args, "skirt", 2));
        int clearAbove = Math.max(0, Json.integer(args, "clearAbove", 12));
        int earthworkBudget = Math.max(0, Json.integer(args, "earthworkBudget", 200000));
        int maxRelief = Math.max(1, Json.integer(args, "maxRelief", 6));
        boolean rejectOnSteep = Json.bool(args, "rejectOnSteep", true);

        // 逐列精确地表，决定设计标高与土方
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        long sum = 0;
        int n = 0;
        int waterCols = 0;
        for (int x = x1; x <= x2; x++) {
            for (int z = z1; z <= z2; z++) {
                int g = ctx.groundY(x, z, fallback);
                min = Math.min(min, g);
                max = Math.max(max, g);
                sum += g;
                n++;
                if (ctx.water(x, z)) {
                    waterCols++;
                }
            }
        }
        if (n == 0) {
            return error("footprint 为空");
        }
        int avg = (int) Math.round(sum / (double) n);
        if (level == Integer.MIN_VALUE) {
            level = avg + 1;
        }
        int relief = max - min;
        if (rejectOnSteep && relief > maxRelief) {
            JsonObject out = new JsonObject();
            out.addProperty("component", "terrace");
            out.addProperty("feasible", false);
            out.addProperty("relief", relief);
            out.addProperty("maxRelief", maxRelief);
            out.addProperty("groundMin", min);
            out.addProperty("groundMax", max);
            out.addProperty("suggestedLevel", avg + 1);
            out.addProperty("error", "地形高差 " + relief + " 格超过 maxRelief=" + maxRelief
                    + "：整平会移除过多山体。建议拆成多级台地（每级 footprint 更小），"
                    + "或显式提高 maxRelief 并给 earthworkBudget");
            return out;
        }

        int cut = 0;
        int fill = 0;
        int cleared = 0;
        for (int x = x1; x <= x2; x++) {
            for (int z = z1; z <= z2; z++) {
                int g = ctx.groundY(x, z, fallback);
                // 挖方：设计标高以上的原有地形
                for (int y = level + 1; y <= g; y++) {
                    ctx.clear(x, y, z);
                    cut++;
                }
                // 填方：设计标高以下到地表
                for (int y = g + 1; y <= level; y++) {
                    ctx.put(x, y, z, ctx.foundation);
                    fill++;
                }
                // 台面
                ctx.put(x, level, z, ctx.floor);
                // 内建 uncover：清掉 footprint 上方残留（树冠 / 悬挑地形），避免「洞穴顶」
                var column = ctx.ground(x, z);
                int top = column == null || column.topY() == baocup.builder.agent.TerrainSurvey.NONE
                        ? g : column.topY();
                int upper = Math.min(ctx.bounds.y2,Math.max(top,level+clearAbove));
                for (int y = Math.max(level + 1, g + 1); y <= upper; y++) {
                    var existing = ctx.world.get(x, y, z);
                    if (y<=top || existing != null && !baocup.builder.agent.VoxelWorld.isAir(existing)) {
                        ctx.clear(x, y, z);
                        cleared++;
                    }
                }
                if (cut + fill + cleared > earthworkBudget) {
                    JsonObject out = new JsonObject();
                    out.addProperty("component", "terrace");
                    out.addProperty("feasible", false);
                    out.addProperty("error", "土方量超过 earthworkBudget=" + earthworkBudget
                            + "（已挖 " + cut + " / 填 " + fill + "）；请缩小 footprint 或提高预算");
                    out.add("earthwork", ctx.earthwork());
                    return out;
                }
            }
        }
        // 挡土退台：台地边缘向下做裙墙，避免填方边坡塌落
        if (skirt > 0) {
            for (int x = x1 - 1; x <= x2 + 1; x++) {
                for (int z = z1 - 1; z <= z2 + 1; z++) {
                    boolean edge = x == x1 - 1 || x == x2 + 1 || z == z1 - 1 || z == z2 + 1;
                    if (!edge) {
                        continue;
                    }
                    int g = ctx.groundY(x, z, fallback);
                    for (int y = Math.min(level, g); y <= level; y++) {
                        ctx.put(x, y, z, ctx.foundation);
                    }
                    for (int y = level - skirt; y < level; y++) {
                        if (y > g) {
                            ctx.put(x, y, z, ctx.wall);
                        }
                    }
                }
            }
        }

        JsonObject out = new JsonObject();
        out.addProperty("component", "terrace");
        out.addProperty("feasible", true);
        out.addProperty("level", level);
        out.addProperty("groundMin", min);
        out.addProperty("groundMax", max);
        out.addProperty("groundAvg", avg);
        out.addProperty("relief", relief);
        out.addProperty("waterColumns", waterCols);
        out.addProperty("cut", cut);
        out.addProperty("fill", fill);
        out.addProperty("clearedAbove", cleared);
        out.addProperty("skirt", skirt);
        out.add("earthwork", ctx.earthwork());
        out.addProperty("guarantee", "挖填到设计标高 + 挡土裙墙 + 内建清除上方残留（无洞穴顶）");
        if (waterCols > 0) {
            out.addProperty("warning", "footprint 含 " + waterCols + " 列水面：已按水下固体标高平整，"
                    + "如需保留水面请缩小 footprint");
        }
        return out;
    }

    private static JsonObject error(String message) {
        JsonObject out = new JsonObject();
        out.addProperty("error", message);
        return out;
    }
}
