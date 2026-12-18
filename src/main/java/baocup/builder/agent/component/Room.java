package baocup.builder.agent.component;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import baocup.builder.util.Json;

/**
 * 房间构件：构造即保证包络水密（地板 + 四壁 + 天花全闭合），门窗是显式开洞。
 *
 * <p>Agent 只给 footprint / 层高 / 门窗位置，不必自己拼六面体 —— 也就不会再漏一面墙。
 */
public final class Room {
    private Room() {
    }

    public static JsonObject build(ComponentContext ctx, JsonObject args) {
        int[] fp = ComponentContext.footprint(args, "footprint");
        if (fp == null) {
            return error("需要 footprint [x1,z1,x2,z2]");
        }
        int x1 = fp[0], z1 = fp[1], x2 = fp[2], z2 = fp[3];
        int floorY = Json.integer(args, "floorY", Integer.MIN_VALUE);
        if (floorY == Integer.MIN_VALUE) {
            int g = Integer.MIN_VALUE;
            for (int x = x1; x <= x2; x++) {
                for (int z = z1; z <= z2; z++) {
                    g = Math.max(g, ctx.groundY(x, z, ctx.bounds == null ? 64 : ctx.bounds.y1));
                }
            }
            floorY = g + 1;
        }
        int h = Math.max(2, Json.integer(args, "h", 4));
        int thick = Math.max(1, Json.integer(args, "thick", 1));
        boolean ceiling = Json.bool(args, "ceiling", true);
        if (x2-x1<2*thick || z2-z1<2*thick) return error("房间厚度未留出内部空间");
        boolean windows = Json.bool(args, "windows", true);
        int windowEvery = Math.max(1, Json.integer(args, "windowEvery", 3));
        int windowHeight = Math.max(1, Json.integer(args, "windowHeight", 1));
        String doorSide = Json.str(args, "doorSide", "south").trim().toLowerCase();
        if (!java.util.Set.of("north", "south", "east", "west").contains(doorSide)) {
            return error("doorSide 必须是 north / south / east / west");
        }
        int doorHeight = 2; // 原版门固定为两格高。
        int topY = floorY + h;

        // 地板
        for (int x = x1; x <= x2; x++) {
            for (int z = z1; z <= z2; z++) {
                ctx.put(x, floorY, z, ctx.floor);
                // 基础填实到地表，杜绝悬空
                int g = ctx.groundY(x, z, floorY - 1);
                for (int y = g + 1; y < floorY; y++) {
                    ctx.put(x, y, z, ctx.foundation);
                    ctx.fill++;
                }
            }
        }
        // 四壁（含厚度），转角必然重叠覆盖，不存在漏列
        for (int y = floorY + 1; y <= topY; y++) {
            for (int x = x1; x <= x2; x++) {
                for (int t = 0; t < thick; t++) {
                    ctx.put(x, y, z1 + t, ctx.wall);
                    ctx.put(x, y, z2 - t, ctx.wall);
                }
            }
            for (int z = z1; z <= z2; z++) {
                for (int t = 0; t < thick; t++) {
                    ctx.put(x1 + t, y, z, ctx.wall);
                    ctx.put(x2 - t, y, z, ctx.wall);
                }
            }
        }
        // 天花：整层闭合，保证包络水密
        if (ceiling) {
            for (int x = x1; x <= x2; x++) {
                for (int z = z1; z <= z2; z++) {
                    ctx.put(x, topY + 1, z, ctx.roof);
                }
            }
        }
        // 窗：从一侧向中心按间隔取样，同时写入镜像列，避免偶数 footprint 的窗格偏到一边。
        if (windows) {
            int wy = Math.min(topY, floorY + Math.max(1, h / 2));
            windowHeight = Math.min(windowHeight, Math.max(1, topY - wy + 1));
            int xMin = x1 + thick, xMax = x2 - thick;
            for (int x = xMin; x <= xMax; x++) {
                int mirrorX = x1 + x2 - x;
                if (x > mirrorX) {
                    break;
                }
                if ((x - xMin) % windowEvery != 0) {
                    continue;
                }
                for (int t = 0; t < thick; t++) {
                    putWindow(ctx, x, z1 + t, wy, windowHeight);
                    putWindow(ctx, x, z2 - t, wy, windowHeight);
                    if (mirrorX != x) {
                        putWindow(ctx, mirrorX, z1 + t, wy, windowHeight);
                        putWindow(ctx, mirrorX, z2 - t, wy, windowHeight);
                    }
                }
            }
            int zMin = z1 + thick, zMax = z2 - thick;
            for (int z = zMin; z <= zMax; z++) {
                int mirrorZ = z1 + z2 - z;
                if (z > mirrorZ) {
                    break;
                }
                if ((z - zMin) % windowEvery != 0) {
                    continue;
                }
                for (int t = 0; t < thick; t++) {
                    putWindow(ctx, x1 + t, z, wy, windowHeight);
                    putWindow(ctx, x2 - t, z, wy, windowHeight);
                    if (mirrorZ != z) {
                        putWindow(ctx, x1 + t, mirrorZ, wy, windowHeight);
                        putWindow(ctx, x2 - t, mirrorZ, wy, windowHeight);
                    }
                }
            }
        }
        // 门：显式开洞 + 门扇
        int doorWidth = Math.max(1, Json.integer(args, "doorWidth", 2));
        int axisMin = (doorSide.equals("north") || doorSide.equals("south")) ? x1 + thick : z1 + thick;
        int axisMax = (doorSide.equals("north") || doorSide.equals("south")) ? x2 - thick : z2 - thick;
        doorWidth = Math.min(doorWidth, Math.max(1, axisMax - axisMin + 1));
        int doorStart = Math.floorDiv(axisMin + axisMax - doorWidth + 1, 2);
        JsonArray doorCells = new JsonArray();
        for (int w = 0; w < doorWidth; w++) {
            int px = doorSide.equals("north") || doorSide.equals("south")
                    ? doorStart + w : (doorSide.equals("west") ? x1 : x2);
            int pz = doorSide.equals("west") || doorSide.equals("east")
                    ? doorStart + w : (doorSide.equals("north") ? z1 : z2);
            for (int y = floorY + 1; y <= floorY + doorHeight; y++) {
                for (int t = 0; t < thick; t++) {
                    int ax = doorSide.equals("west") ? px + t : doorSide.equals("east") ? px - t : px;
                    int az = doorSide.equals("north") ? pz + t : doorSide.equals("south") ? pz - t : pz;
                    ctx.clear(ax, y, az);
                }
            }
            String facing = switch (doorSide) {
                case "north" -> "south";
                case "south" -> "north";
                case "west" -> "east";
                default -> "west";
            };
            String hinge = doorWidth > 1 && (w % 2 == 0) ? "right" : "left";
            ctx.put(px, floorY + 1, pz, ctx.door,
                    "facing=" + facing + ",half=lower,hinge=" + hinge + ",open=false,powered=false");
            ctx.put(px, floorY + 2, pz, ctx.door,
                    "facing=" + facing + ",half=upper,hinge=" + hinge + ",open=false,powered=false");
            JsonObject cell = new JsonObject();
            cell.addProperty("x", px);
            cell.addProperty("z", pz);
            doorCells.add(cell);
        }

        JsonObject out = new JsonObject();
        out.addProperty("component", "room");
        out.addProperty("floorY", floorY);
        out.addProperty("topY", topY);
        out.addProperty("h", h);
        out.addProperty("thick", thick);
        out.addProperty("ceiling", ceiling);
        out.addProperty("watertight", ceiling);
        out.add("door", doorCells);
        out.add("earthwork", ctx.earthwork());
        out.addProperty("guarantee", "地板 + 四壁 + 天花闭合包络，门窗为显式开洞");
        return out;
    }

    private static void putWindow(ComponentContext ctx, int x, int z, int y, int height) {
        for (int dy = 0; dy < height; dy++) {
            ctx.put(x, y + dy, z, ctx.glass);
        }
    }

    private static JsonObject error(String message) {
        JsonObject out = new JsonObject();
        out.addProperty("error", message);
        return out;
    }
}
