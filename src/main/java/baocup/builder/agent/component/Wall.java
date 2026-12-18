package baocup.builder.agent.component;

import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import baocup.builder.util.Json;

/**
 * 城墙 / 围墙构件：构造即保证「分段水平墙基 + 连续女墙 + 墙顶步道 + 门塔同高」。
 *
 * <p>实测废墙的四个根因，这里逐条在构件层消除：
 * <ul>
 *   <li>墙基 = 逐点地表 → 墙顶随山起伏成「贴山丝带」。改为分段台地化：每段一个恒定 baseY。</li>
 *   <li>陡坡相邻列差 &gt; 墙高 → 竖直洞。改为按高差自动切段（阶梯墙段），段内基础填实到地表。</li>
 *   <li>seen 去重转弯漏列。改为先完整稠密化路径再统一写入，转角列必然被覆盖。</li>
 *   <li>垛口稀疏、无连续女墙 / 步道 / 城门塔整合。改为默认连续女墙 + 步道 + 门塔同高。</li>
 * </ul>
 */
public final class Wall {
    private Wall() {
    }

    /** 路径上的一列：中心坐标 + 该处法向（用于加厚）。 */
    private record Col(int x, int z, int nx, int nz, int index) {
    }

    public static JsonObject build(ComponentContext ctx, JsonObject args) {
        List<int[]> waypoints = ComponentContext.path(args, "path");
        if (waypoints.size() < 2) {
            return error("path 至少需要 2 个 [x,z] 路径点");
        }
        int height = Math.max(2, Json.integer(args, "h", 5));
        int thick = Math.max(1, Json.integer(args, "thick", 3));
        boolean parapet = Json.bool(args, "parapet", true);
        boolean walkway = Json.bool(args, "walkway", true);
        int maxStep = Math.max(1, Json.integer(args, "maxStep", 2));
        String baseMode = Json.str(args, "base", "terrain").trim().toLowerCase();
        int fixedLevel = Json.integer(args, "level", Integer.MIN_VALUE);
        boolean closed = Json.bool(args, "closed", false);
        List<int[]> gates = ComponentContext.path(args, "gates");
        int gateWidth = Math.max(1, Json.integer(args, "gateWidth", 3));
        int gateHeight = Math.max(2, Json.integer(args, "gateHeight", Math.min(4, height - 1)));

        if (!gates.isEmpty() && gateHeight>=height) return error("门洞上方必须至少留一格门楣");
        if (walkway && parapet && thick<2) return error("带女墙的步道至少需要两格宽");
        if (baseMode.equals("level") && fixedLevel==Integer.MIN_VALUE) return error("base=level 需要指定 level");
        List<Col> cols = densify(waypoints, closed,ctx.limit());
        if (cols.isEmpty()) {
            return error("路径稠密化后没有列");
        }
        // 逐列精确地表（1 格分辨率），不再用粗高度图猜基础
        int[] ground = new int[cols.size()];
        int fallback = ctx.bounds == null ? 64 : ctx.bounds.y1;
        boolean anyWater = false;
        for (int i = 0; i < cols.size(); i++) {
            Col c = cols.get(i);
            ground[i] = Integer.MIN_VALUE;
            for (int t=0;t<thick;t++) {
                int[] p = offset(c,t,thick);
                ground[i] = Math.max(ground[i],ctx.groundY(p[0],p[1],fallback));
                anyWater |= ctx.water(p[0],p[1]);
            }
        }

        // 分段台地化：段内高差 <= maxStep，段基 = 段内最高地表 + 1（永不埋墙）
        List<int[]> segments = new ArrayList<>();
        int start = 0;
        int lo = ground[0];
        int hi = ground[0];
        for (int i = 1; i < cols.size(); i++) {
            int nlo = Math.min(lo, ground[i]);
            int nhi = Math.max(hi, ground[i]);
            if (nhi - nlo > maxStep) {
                segments.add(new int[]{start, i - 1});
                start = i;
                lo = ground[i];
                hi = ground[i];
            } else {
                lo = nlo;
                hi = nhi;
            }
        }
        segments.add(new int[]{start, cols.size() - 1});

        int walkY = 0;
        int merlons = 0;
        int foundationCells = 0;
        JsonArray segJson = new JsonArray();
        for (int[] segment : segments) {
            lo = hi = ground[segment[0]];
            for (int i = segment[0] + 1; i <= segment[1]; i++) {
                lo = Math.min(lo, ground[i]);
                hi = Math.max(hi, ground[i]);
            }
            int baseY;
            if (baseMode.equals("level") || fixedLevel != Integer.MIN_VALUE) {
                baseY = fixedLevel == Integer.MIN_VALUE ? hi + 1 : fixedLevel;
            } else {
                baseY = hi + 1;
            }
            int topY = baseY + height - 1;
            walkY = topY;
            JsonObject seg = new JsonObject();
            seg.addProperty("fromIndex", segment[0]);
            seg.addProperty("toIndex", segment[1]);
            seg.addProperty("baseY", baseY);
            seg.addProperty("topY", topY);
            seg.addProperty("groundMin", lo);
            seg.addProperty("groundMax", hi);
            segJson.add(seg);

            for (int i = segment[0]; i <= segment[1]; i++) {
                Col c = cols.get(i);
                // 横坡两侧分别落基，不能拿中心线高程代替整段墙宽。
                for (int t = 0; t < thick; t++) {
                    int[] p = offset(c,t,thick);
                    int g = ctx.groundY(p[0],p[1],fallback);
                    for (int y = g + 1; y < baseY; y++) {
                        ctx.put(p[0], y, p[1], ctx.foundation);
                        foundationCells++;
                        ctx.fill++;
                    }
                }
                // 墙身
                for (int y = baseY; y <= topY; y++) {
                    for (int t = 0; t < thick; t++) {
                        int[] p = offset(c, t, thick);
                        ctx.put(p[0], y, p[1], ctx.wall);
                    }
                }
                // 墙顶步道：顶面整层铺平，可通行
                if (walkway) {
                    for (int t = 0; t < thick; t++) {
                        int[] p = offset(c, t, thick);
                        ctx.put(p[0], topY, p[1], ctx.trim);
                    }
                }
                // 连续女墙：外缘垛口（2 高垛 / 1 高口交替），内缘连续 1 高护墙
                if (parapet) {
                    boolean merlon = (i % 2) == 0;
                    int outerT = thick - 1;
                    int[] outer = offset(c, outerT, thick);
                    ctx.put(outer[0], topY + 1, outer[1], ctx.wall);
                    if (merlon) {
                        ctx.put(outer[0], topY + 2, outer[1], ctx.wall);
                        merlons++;
                    }
                    if (thick >= (walkway ? 3 : 2)) {
                        int[] inner = offset(c, 0, thick);
                        ctx.put(inner[0], topY + 1, inner[1], ctx.wall);
                    }
                }
            }
        }

        // 城门：开口 + 两侧门塔，塔顶与墙顶步道同高
        JsonArray gateJson = new JsonArray();
        for (int[] gate : gates) {
            int nearest = nearest(cols, gate[0], gate[1]);
            if (nearest<0 || cols.get(nearest).x()!=gate[0] || cols.get(nearest).z()!=gate[1])
                return error("门洞中心必须在墙路径上");
            int baseY = segmentBase(segments, ground, nearest, baseMode, fixedLevel);
            int topY = baseY + height - 1;
            int first = nearest-gateWidth/2, last = first+gateWidth-1;
            if (first<0 || last>=cols.size()) return error("门洞宽度超出路径长度");
            for (int i = first; i <= last; i++) {
                Col c = cols.get(i);
                if (segmentBase(segments,ground,i,baseMode,fixedLevel)!=baseY
                        || c.nx()!=cols.get(nearest).nx() || c.nz()!=cols.get(nearest).nz()
                        || c.nx()*c.nz()!=0) return error("门洞必须位于同高的直墙段");
                for (int y = baseY; y < baseY + gateHeight; y++) {
                    for (int t = 0; t < thick; t++) {
                        int[] p = offset(c, t, thick);
                        ctx.clear(p[0], y, p[1]);
                    }
                }
                // 门楣：开口上方补实，保证墙体连续
                for (int y = baseY + gateHeight; y <= topY; y++) {
                    for (int t = 0; t < thick; t++) {
                        int[] p = offset(c, t, thick);
                        ctx.put(p[0], y, p[1], ctx.wall);
                    }
                }
            }
            // 门塔：开口两侧各一座，顶与墙顶同高，塔顶做垛口
            for (int side = -1; side <= 1; side += 2) {
                int ti = side<0 ? first-2 : last+2;
                if (ti < 0 || ti >= cols.size()) {
                    continue;
                }
                Col c = cols.get(ti);
                int towerTop = topY + 2;
                for (int dx=-1; dx<=1; dx++) for (int dz=-1; dz<=1; dz++) {
                    int foot = ctx.groundY(c.x()+dx,c.z()+dz,fallback);
                    for (int y=foot+1; y<baseY; y++) {
                        ctx.put(c.x()+dx,y,c.z()+dz,ctx.foundation);
                        foundationCells++;
                        ctx.fill++;
                    }
                }
                for (int y = baseY; y <= towerTop; y++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            boolean edge = Math.abs(dx) == 1 || Math.abs(dz) == 1;
                            if (y == towerTop && !edge) {
                                continue;
                            }
                            ctx.put(c.x() + dx, y, c.z() + dz, ctx.wall);
                        }
                    }
                }
                for (int dx = -1; dx <= 1; dx += 2) {
                    for (int dz = -1; dz <= 1; dz += 2) {
                        ctx.put(c.x() + dx, towerTop + 1, c.z() + dz, ctx.wall);
                    }
                }
            }
            JsonObject g = new JsonObject();
            g.addProperty("x", cols.get(nearest).x());
            g.addProperty("z", cols.get(nearest).z());
            g.addProperty("baseY", baseY);
            g.addProperty("width", gateWidth);
            g.addProperty("height", gateHeight);
            gateJson.add(g);
        }

        if (anyWater) {
            ctx.note("路径经过水面：水下部分已按地表固体标高施工，如需跨水请显式给 base=level");
        }
        JsonObject out = new JsonObject();
        out.addProperty("component", "wall");
        out.addProperty("columns", cols.size());
        out.addProperty("segments", segments.size());
        out.addProperty("height", height);
        out.addProperty("thickness", thick);
        out.addProperty("walkwayY", walkY);
        out.addProperty("merlons", merlons);
        out.addProperty("foundationCells", foundationCells);
        out.addProperty("parapet", parapet);
        out.addProperty("walkway", walkway);
        out.add("segmentList", segJson);
        out.add("gates", gateJson);
        out.add("earthwork", ctx.earthwork());
        out.add("notes", ctx.notesJson());
        out.addProperty("walkwayChecked",false);
        return out;
    }

    /** 供校验层复用的路径稠密化：返回墙中心线逐列 [x,z]，与施工时完全一致。 */
    public static List<int[]> columnCenters(JsonObject args) {
        List<int[]> waypoints = ComponentContext.path(args, "path");
        boolean closed = Json.bool(args, "closed", false);
        List<int[]> out = new ArrayList<>();
        for (Col c : densify(waypoints, closed,2000000)) {
            out.add(new int[]{c.x(), c.z()});
        }
        return out;
    }

    private static int segmentBase(List<int[]> segments, int[] ground, int index,
                                   String baseMode, int fixedLevel) {
        if (baseMode.equals("level") || fixedLevel != Integer.MIN_VALUE) {
            return fixedLevel == Integer.MIN_VALUE ? ground[index] + 1 : fixedLevel;
        }
        for (int[] segment : segments) {
            if (index >= segment[0] && index <= segment[1]) {
                int hi = Integer.MIN_VALUE;
                for (int i = segment[0]; i <= segment[1]; i++) {
                    hi = Math.max(hi, ground[i]);
                }
                return hi + 1;
            }
        }
        return ground[index] + 1;
    }

    private static int nearest(List<Col> cols, int x, int z) {
        int best = -1;
        long bestDist = Long.MAX_VALUE;
        for (int i = 0; i < cols.size(); i++) {
            long dx = cols.get(i).x() - x;
            long dz = cols.get(i).z() - z;
            long dist = dx * dx + dz * dz;
            if (dist < bestDist) {
                bestDist = dist;
                best = i;
            }
        }
        return best;
    }

    /** 沿法向加厚：t=0 是内缘，t=thick-1 是外缘。 */
    private static int[] offset(Col c, int t, int thick) {
        int shift = t - thick / 2;
        return new int[]{c.x() + c.nx() * shift, c.z() + c.nz() * shift};
    }

    /**
     * 路径稠密化：Bresenham 逐格展开，转角处两段的列都会生成，
     * 因此不存在「去重导致转弯漏列」。法向取该点所在线段的垂直方向。
     */
    private static List<Col> densify(List<int[]> waypoints, boolean closed,int limit) {
        List<Col> out = new ArrayList<>();
        List<int[]> points = new ArrayList<>(waypoints);
        if (closed && points.size() > 2) {
            points.add(points.get(0));
        }
        int index = 0;
        for (int s = 0; s + 1 < points.size(); s++) {
            int x0 = points.get(s)[0], z0 = points.get(s)[1];
            int x1 = points.get(s + 1)[0], z1 = points.get(s + 1)[1];
            int dx = Integer.signum(x1 - x0), dz = Integer.signum(z1 - z0);
            int nx = -dz, nz = dx;
            if (nx == 0 && nz == 0) {
                nx = 1;
            }
            long length = Math.max(Math.abs((long)x1 - x0), Math.abs((long)z1 - z0));
            if (length + out.size() > limit) throw new IllegalArgumentException("城墙路径超过构件预算");
            int steps = (int)length;
            for (int i = 0; i <= steps; i++) {
                int x = x0 + (steps == 0 ? 0 : (int) Math.round((x1 - x0) * (i / (double) steps)));
                int z = z0 + (steps == 0 ? 0 : (int) Math.round((z1 - z0) * (i / (double) steps)));
                if (!out.isEmpty()) {
                    Col last = out.get(out.size() - 1);
                    if (last.x() == x && last.z() == z) {
                        continue;
                    }
                }
                out.add(new Col(x, z, nx, nz, index++));
            }
        }
        return out;
    }

    private static JsonObject error(String message) {
        JsonObject out = new JsonObject();
        out.addProperty("error", message);
        return out;
    }
}
