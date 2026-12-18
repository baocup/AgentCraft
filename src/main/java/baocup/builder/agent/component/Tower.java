package baocup.builder.agent.component;

import com.google.gson.JsonObject;

import baocup.builder.util.Json;

/**
 * 塔楼构件：筒体 + 分层 + 顶部（垛口 / 锥顶 / 双坡）+ 门，一次生成闭合塔身。
 *
 * <p>kind = round（圆塔）/ square（方塔）。顶部 top = crenel（垛口）/ cone（锥顶）/ roof（双坡）。
 */
public final class Tower {
    private Tower() {
    }

    public static JsonObject build(ComponentContext ctx, JsonObject args) {
        JsonObject center = args.getAsJsonObject("center");
        int cx = center != null ? Json.integer(center, "x", 0) : Json.integer(args, "x", 0);
        int cz = center != null ? Json.integer(center, "z", 0) : Json.integer(args, "z", 0);
        int radius = Math.max(1, Json.integer(args, "radius", 3));
        int height = Math.max(3, Json.integer(args, "h", 10));
        String kind = Json.str(args, "kind", "round").trim().toLowerCase();
        String top = Json.str(args, "top", "crenel").trim().toLowerCase();
        int floors = Math.max(0, Json.integer(args, "floors", 0));
        int floorEvery = Math.max(2, Json.integer(args, "floorEvery", 4));
        boolean hollow = Json.bool(args, "hollow", true);
        int baseY = Json.integer(args, "baseY", Integer.MIN_VALUE);
        if (baseY == Integer.MIN_VALUE) {
            baseY = ctx.groundY(cx, cz, ctx.bounds == null ? 64 : ctx.bounds.y1) + 1;
        }
        int topY = baseY + height - 1;
        int cells = 0;

        for (int y = baseY; y <= topY; y++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    boolean inside;
                    boolean shell;
                    if (kind.equals("square")) {
                        inside = true;
                        shell = Math.abs(dx) == radius || Math.abs(dz) == radius;
                    } else {
                        double dist = Math.sqrt(dx * dx + dz * dz);
                        inside = dist <= radius + 0.5;
                        shell = dist >= radius - 0.5;
                    }
                    if (!inside) {
                        continue;
                    }
                    if (hollow && !shell) {
                        // 内部楼层
                        if (floors > 0 && (y - baseY) > 0 && (y - baseY) % floorEvery == 0
                                && (y - baseY) / floorEvery <= floors) {
                            ctx.put(cx + dx, y, cz + dz, ctx.floor);
                            cells++;
                        }
                        continue;
                    }
                    ctx.put(cx + dx, y, cz + dz, ctx.wall);
                    cells++;
                }
            }
        }
        // 基础填实到地表
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (kind.equals("round") && Math.sqrt(dx * dx + dz * dz) > radius + 0.5) {
                    continue;
                }
                int g = ctx.groundY(cx + dx, cz + dz, baseY - 1);
                for (int y = g + 1; y < baseY; y++) {
                    ctx.put(cx + dx, y, cz + dz, ctx.foundation);
                    ctx.fill++;
                }
            }
        }
        // 顶部
        switch (top) {
            case "cone" -> {
                int rise = Math.max(1, radius);
                for (int r = radius; r >= 0; r--) {
                    int y = topY + 1 + (radius - r);
                    for (int dx = -r; dx <= r; dx++) {
                        for (int dz = -r; dz <= r; dz++) {
                            double dist = Math.sqrt(dx * dx + dz * dz);
                            if (dist > r + 0.5 || dist < r - 0.5) {
                                continue;
                            }
                            ctx.put(cx + dx, y, cz + dz, r == radius ? ctx.roofTrim : ctx.roof);
                        }
                    }
                }
                ctx.put(cx, topY + 1 + rise, cz, ctx.roofTrim);
            }
            case "roof" -> {
                JsonObject roofArgs = new JsonObject();
                roofArgs.add("footprint", Json.GSON.toJsonTree(new int[]{
                        cx - radius, cz - radius, cx + radius, cz + radius}));
                roofArgs.addProperty("kind", "gable");
                roofArgs.addProperty("wallTop", topY);
                roofArgs.addProperty("eaves", 1);
                Roof.build(ctx, roofArgs);
            }
            default -> {
                // 垛口：外缘交替 2 高垛 / 1 高口，顶面铺步道
                int i = 0;
                for (int dx = -radius; dx <= radius; dx++) {
                    for (int dz = -radius; dz <= radius; dz++) {
                        boolean shell;
                        if (kind.equals("square")) {
                            shell = Math.abs(dx) == radius || Math.abs(dz) == radius;
                        } else {
                            double dist = Math.sqrt(dx * dx + dz * dz);
                            shell = dist <= radius + 0.5 && dist >= radius - 0.5;
                        }
                        if (!shell) {
                            continue;
                        }
                        ctx.put(cx + dx, topY, cz + dz, ctx.trim);
                        ctx.put(cx + dx, topY + 1, cz + dz, ctx.wall);
                        if (i % 2 == 0) {
                            ctx.put(cx + dx, topY + 2, cz + dz, ctx.wall);
                        }
                        i++;
                    }
                }
            }
        }
        // 门
        String doorSide = Json.str(args, "doorSide", "south").trim().toLowerCase();
        int dx = doorSide.equals("west") ? -radius : doorSide.equals("east") ? radius : 0;
        int dz = doorSide.equals("north") ? -radius : doorSide.equals("south") ? radius : 0;
        String facing = switch (doorSide) {
            case "north" -> "south";
            case "south" -> "north";
            case "west" -> "east";
            default -> "west";
        };
        ctx.clear(cx + dx, baseY, cz + dz);
        ctx.clear(cx + dx, baseY + 1, cz + dz);
        ctx.put(cx + dx, baseY, cz + dz, ctx.door,
                "facing=" + facing + ",half=lower,hinge=left,open=false,powered=false");
        ctx.put(cx + dx, baseY + 1, cz + dz, ctx.door,
                "facing=" + facing + ",half=upper,hinge=left,open=false,powered=false");

        JsonObject out = new JsonObject();
        out.addProperty("component", "tower");
        out.addProperty("kind", kind);
        out.addProperty("top", top);
        out.addProperty("baseY", baseY);
        out.addProperty("topY", topY);
        out.addProperty("radius", radius);
        out.addProperty("height", height);
        out.addProperty("cells", cells);
        out.add("earthwork", ctx.earthwork());
        out.addProperty("guarantee", "闭合筒体 + 基础贴地 + 顶部垛口/锥顶 + 门");
        return out;
    }
}