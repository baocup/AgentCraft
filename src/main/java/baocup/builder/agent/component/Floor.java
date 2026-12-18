package baocup.builder.agent.component;

import com.google.gson.JsonObject;

import baocup.builder.util.Json;

/**
 * 楼板 / 地面构件：整层铺满 + 可选基础填实，保证没有漏格。
 */
public final class Floor {
    private Floor() {
    }

    public static JsonObject build(ComponentContext ctx, JsonObject args) {
        int[] fp = ComponentContext.footprint(args, "footprint");
        if (fp == null) {
            return error("需要 footprint [x1,z1,x2,z2]");
        }
        int x1 = fp[0], z1 = fp[1], x2 = fp[2], z2 = fp[3];
        int y = Json.integer(args, "y", Integer.MIN_VALUE);
        if (y == Integer.MIN_VALUE) {
            int g = Integer.MIN_VALUE;
            for (int x = x1; x <= x2; x++) {
                for (int z = z1; z <= z2; z++) {
                    g = Math.max(g, ctx.groundY(x, z, ctx.bounds == null ? 64 : ctx.bounds.y1));
                }
            }
            y = g + 1;
        }
        int thickness = Math.max(1, Json.integer(args, "thickness", 1));
        boolean foundation = Json.bool(args, "foundation", true);
        String material = Json.str(args, "material", "");
        String block = material.isBlank() ? ctx.floor
                : (material.contains(":") ? material : "minecraft:" + material);
        int cells = 0;
        for (int x = x1; x <= x2; x++) {
            for (int z = z1; z <= z2; z++) {
                for (int t = 0; t < thickness; t++) {
                    ctx.put(x, y - t, z, block);
                    cells++;
                }
                if (foundation) {
                    int g = ctx.groundY(x, z, y - 1);
                    for (int fy = g + 1; fy < y - thickness + 1; fy++) {
                        ctx.put(x, fy, z, ctx.foundation);
                        ctx.fill++;
                    }
                }
            }
        }
        JsonObject out = new JsonObject();
        out.addProperty("component", "floor");
        out.addProperty("y", y);
        out.addProperty("thickness", thickness);
        out.addProperty("cells", cells);
        out.addProperty("material", block);
        out.add("earthwork", ctx.earthwork());
        out.addProperty("guarantee", "整层铺满 + 基础填实到地表");
        return out;
    }

    private static JsonObject error(String message) {
        JsonObject out = new JsonObject();
        out.addProperty("error", message);
        return out;
    }
}