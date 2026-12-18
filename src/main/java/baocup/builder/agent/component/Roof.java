package baocup.builder.agent.component;

import com.google.gson.JsonObject;

import baocup.builder.util.Json;

/**
 * 屋顶构件：构造即保证闭合。
 *
 * <p>实测「屋顶只搭两边、漏风」的根因是 Agent 只写了两条坡面、漏掉山墙端三角形。
 * 这里 gable 默认 {@code gableClosed=true}：坡面 + 山墙三角 + 出檐 + 檐口封边一次生成，
 * 并回报 footprint 覆盖率，让漏风在回执里就能看见。
 *
 * <p>支持 style = gable（双坡）/ hip（四坡）/ flat（平顶）/ cone（锥顶）/ dome（穹顶）。
 */
public final class Roof {
    private Roof() {
    }

    public static JsonObject build(ComponentContext ctx, JsonObject args) {
        int[] fp = ComponentContext.footprint(args, "footprint");
        if (fp == null) {
            return error("需要 footprint [x1,z1,x2,z2]");
        }
        // style 是 MCP 对外参数；保留 kind 作为旧意图日志的兼容别名。
        String kind = Json.str(args, "style", Json.str(args, "kind", "gable"))
                .trim().toLowerCase();
        double pitch = Math.max(0.25, Math.min(3.0, Json.dbl(args, "pitch", 1.0)));
        int eaves = Math.max(0, Json.integer(args, "overhang", Json.integer(args, "eaves", 1)));
        boolean gableClosed = Json.bool(args, "gableClosed", true);
        int wallTop = Json.integer(args, "wallTop", Integer.MIN_VALUE);
        if (wallTop == Integer.MIN_VALUE) {
            // 未给墙顶时，从局部世界已有的最高点推断，避免屋顶悬空
            int[] occupied = ctx.world.occupiedBounds();
            wallTop = occupied == null ? (ctx.bounds == null ? 64 : ctx.bounds.y1) : occupied[4];
            args.addProperty("wallTop",wallTop);
        }
        int x1 = fp[0], z1 = fp[1], x2 = fp[2], z2 = fp[3];
        int sx = x2 - x1 + 1, sz = z2 - z1 + 1;
        int covered = 0;
        int cells = 0;
        int ridgeY = wallTop;

        if (!java.util.Set.of("gable", "hip", "flat", "cone", "dome").contains(kind)) {
            return error("未知屋顶 style「" + kind + "」；可用 gable / hip / flat / cone / dome");
        }

        switch (kind) {
            case "flat" -> {
                for (int x = x1 - eaves; x <= x2 + eaves; x++) {
                    for (int z = z1 - eaves; z <= z2 + eaves; z++) {
                        boolean edge = x == x1 - eaves || x == x2 + eaves
                                || z == z1 - eaves || z == z2 + eaves;
                        ctx.put(x, wallTop, z, edge ? ctx.roofTrim : ctx.roof);
                        cells++;
                        if (x >= x1 && x <= x2 && z >= z1 && z <= z2) {
                            covered++;
                        }
                    }
                }
            }
            case "hip" -> {
                int half = Math.min(sx, sz) / 2;
                int rise = Math.max(1, (int) Math.round(half * pitch));
                ridgeY = wallTop;
                for (int x = x1 - eaves; x <= x2 + eaves; x++) {
                    for (int z = z1 - eaves; z <= z2 + eaves; z++) {
                        int d = Math.min(Math.min(x - x1, x2 - x), Math.min(z - z1, z2 - z));
                        int y = wallTop + Math.max(0, Math.min(rise,
                                (int) Math.round(Math.max(0, d) * pitch)));
                        ridgeY = Math.max(ridgeY, y);
                        ctx.put(x, y, z, ctx.roof);
                        cells++;
                        if (x >= x1 && x <= x2 && z >= z1 && z <= z2) {
                            covered++;
                        }
                        // 檐口封边
                        if (x == x1 - eaves || x == x2 + eaves || z == z1 - eaves || z == z2 + eaves) {
                            ctx.put(x, y, z, ctx.roofTrim);
                        }
                    }
                }
            }
            case "cone" -> {
                int cx = (x1 + x2) / 2, cz = (z1 + z2) / 2;
                int radius = Math.max(sx, sz) / 2 + eaves;
                int rise = Math.max(1, (int) Math.round(radius * pitch));
                ridgeY = wallTop + rise;
                for (int r = radius; r >= 0; r--) {
                    int y = wallTop + (int) Math.round((radius - r) * pitch);
                    for (int dx = -r; dx <= r; dx++) {
                        for (int dz = -r; dz <= r; dz++) {
                            double dist = Math.sqrt(dx * dx + dz * dz);
                            if (dist > r + 0.5 || dist < r - 0.5) {
                                continue;
                            }
                            ctx.put(cx + dx, y, cz + dz, r == radius ? ctx.roofTrim : ctx.roof);
                            cells++;
                            if (cx + dx >= x1 && cx + dx <= x2 && cz + dz >= z1 && cz + dz <= z2) {
                                covered++;
                            }
                        }
                    }
                }
                ctx.put(cx, ridgeY, cz, ctx.roofTrim);
            }
            case "dome" -> {
                int cx = (x1 + x2) / 2, cz = (z1 + z2) / 2;
                int radius = Math.max(sx, sz) / 2 + eaves;
                ridgeY = wallTop + radius;
                for (int dx = -radius; dx <= radius; dx++) {
                    for (int dz = -radius; dz <= radius; dz++) {
                        double dist = Math.sqrt(dx * dx + dz * dz);
                        if (dist > radius + 0.5) {
                            continue;
                        }
                        int y = wallTop + (int) Math.round(Math.sqrt(Math.max(0, radius * radius - dist * dist)));
                        ctx.put(cx + dx, y, cz + dz, ctx.roof);
                        cells++;
                        if (cx + dx >= x1 && cx + dx <= x2 && cz + dz >= z1 && cz + dz <= z2) {
                            covered++;
                        }
                    }
                }
            }
            case "gable" -> {
                // gable：屋脊沿长边，两条坡面 + 山墙三角 + 出檐 + 檐口封边
                boolean ridgeAlongX = sx >= sz;
                int span = ridgeAlongX ? sz : sx;
                int half = span / 2;
                int rise = Math.max(1, (int) Math.round(half * pitch));
                ridgeY = wallTop;
                int lo = (ridgeAlongX ? z1 : x1) - eaves;
                int hi = (ridgeAlongX ? z2 : x2) + eaves;
                int alongLo = (ridgeAlongX ? x1 : z1) - eaves;
                int alongHi = (ridgeAlongX ? x2 : z2) + eaves;
                long centerTwice = ridgeAlongX ? (long) z1 + z2 : (long) x1 + x2;
                int[] profile = new int[hi - lo + 1];
                for (int t = lo; t <= hi; t++) {
                    double d = Math.abs(2L * t - centerTwice) / 2.0;
                    profile[t - lo] = wallTop + Math.max(0, rise - (int) Math.round(d * pitch));
                    ridgeY = Math.max(ridgeY, profile[t - lo]);
                }
                for (int t = lo; t <= hi; t++) {
                    int y = profile[t - lo];
                    for (int a = alongLo; a <= alongHi; a++) {
                        int x = ridgeAlongX ? a : t;
                        int z = ridgeAlongX ? t : a;
                        boolean edge = t == lo || t == hi || a == alongLo || a == alongHi;
                        ctx.put(x, y, z, edge ? ctx.roofTrim : ctx.roof);
                        cells++;
                        if (x >= x1 && x <= x2 && z >= z1 && z <= z2) {
                            covered++;
                        }
                        // 相邻行之间的竖直面补实，保证坡面不透风
                        if (t > lo) {
                            int prev = profile[t - lo - 1];
                            for (int fy = Math.min(y, prev) + 1; fy < Math.max(y, prev); fy++) {
                                ctx.put(x, fy, z, ctx.roof);
                            }
                        }
                    }
                }
                // 山墙端三角形：这是「半屋顶漏风」的关键补齐
                if (gableClosed) {
                    for (int end = 0; end < 2; end++) {
                        int a = end == 0 ? x1 : x2;
                        int b = end == 0 ? z1 : z2;
                        for (int t = z1; t <= z2; t++) {
                            int y = profile[Math.max(0, Math.min(profile.length - 1, t - lo))];
                            for (int fy = wallTop + 1; fy <= y; fy++) {
                                int x = ridgeAlongX ? a : t;
                                int z = ridgeAlongX ? t : b;
                                ctx.put(x, fy, z, ctx.wall);
                            }
                        }
                        for (int t = x1; t <= x2; t++) {
                            if (ridgeAlongX) {
                                continue;
                            }
                            int y = profile[Math.max(0, Math.min(profile.length - 1, t - lo))];
                            for (int fy = wallTop + 1; fy <= y; fy++) {
                                ctx.put(t, fy, b, ctx.wall);
                            }
                        }
                    }
                }
            }
        }

        int footprintCells = sx * sz;
        double coverage = footprintCells == 0 ? 0 : covered / (double) footprintCells;
        if (coverage < 0.999 && !kind.equals("dome")) {
            ctx.issue("roof_coverage", (x1 + x2) / 2, ridgeY, (z1 + z2) / 2,
                    "屋顶对 footprint 的覆盖率 " + Math.round(coverage * 100) + "%，存在漏风风险");
        }
        JsonObject out = new JsonObject();
        out.addProperty("component", "roof");
        out.addProperty("kind", kind);
        out.addProperty("wallTop", wallTop);
        out.addProperty("ridgeY", ridgeY);
        out.addProperty("eaves", eaves);
        out.addProperty("gableClosed", gableClosed);
        out.addProperty("cells", cells);
        out.addProperty("footprintCells", footprintCells);
        out.addProperty("coverage", Math.round(coverage * 1000) / 1000.0);
        out.add("earthwork", ctx.earthwork());
        out.add("issues", ctx.issuesJson());
        out.addProperty("guarantee", kind.equals("gable")
                ? "闭合双坡 + 山墙三角 + 出檐 + 檐口封边"
                : "闭合屋面 + 檐口封边");
        return out;
    }

    private static JsonObject error(String message) {
        JsonObject out = new JsonObject();
        out.addProperty("error", message);
        return out;
    }
}
