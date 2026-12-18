package baocup.builder.agent.component;

import baocup.builder.agent.VoxelWorld;
import baocup.builder.util.Json;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.*;

/** 端点均为踏面方块坐标。整条路径先在整数格上生成和检查，失败时不留下半段楼梯。 */
public final class Stair {
    private Stair() {}

    private record Point(int x, int y, int z) {
        long key() { return VoxelWorld.key(x, y, z); }
        Point shift(int dx, int dy, int dz) { return new Point(x + dx, y + dy, z + dz); }
    }
    private record Tread(Point p, String facing) {}

    private static Point point(JsonElement input) {
        if (input != null && input.isJsonArray()) {
            int[] a = Json.GSON.fromJson(input, int[].class);
            if (a.length == 3) return new Point(a[0], a[1], a[2]);
        } else if (input != null && input.isJsonObject()) {
            JsonObject p = input.getAsJsonObject();
            if (p.has("x") && p.has("y") && p.has("z")) {
                return new Point(p.get("x").getAsInt(), p.get("y").getAsInt(), p.get("z").getAsInt());
            }
        }
        throw new IllegalArgumentException("楼梯需要 from 和 to 三维端点");
    }

    public static JsonObject build(ComponentContext ctx, JsonObject args) {
        try { return generate(ctx, args); }
        catch (IllegalArgumentException ex) {
            JsonObject out = new JsonObject();
            out.addProperty("error", ex.getMessage());
            return out;
        }
    }

    private static JsonObject generate(ComponentContext ctx, JsonObject args) {
        String kind = Json.str(args, "kind", "straight");
        Point a = point(args.get("from")), b = point(args.get("to"));
        if (!inside(ctx, a) || !inside(ctx, b)) throw new IllegalArgumentException("楼梯端点越界");
        int width = Json.integer(args, "width", "spiral".equals(kind) ? 1 : 2);
        if (width < 1 || width > 32) throw new IllegalArgumentException("width 必须在 1–32 内");
        int rise = Math.abs(a.y - b.y);
        if (rise == 0) throw new IllegalArgumentException("楼梯需要非零高差");
        boolean solid = Json.bool(args, "solidUnder", !kind.equals("spiral"));
        List<Point> route = new ArrayList<>();
        List<Tread> extras = new ArrayList<>();
        switch (kind) {
            case "straight" -> {
                line(route, a, b);
            }
            case "switchback" -> {
                boolean alongX = Math.abs(b.z - a.z) >= width && Math.abs(b.x - a.x) <= 1;
                int cross = alongX ? b.z - a.z : b.x - a.x;
                int offset = alongX ? b.x - a.x : b.z - a.z;
                if (rise < 2 || Math.abs(cross) < width || Math.abs(cross) > width + 16 || Math.abs(offset) > 1) {
                    throw new IllegalArgumentException("折返两跑须平行，端点横向间隔至少 width，纵向错位至多 1 格");
                }
                int sign = Json.bool(args, "reverse", false) ? -1 : 1;
                int fx = alongX ? sign : 0, fz = alongX ? 0 : sign;
                int length = Math.max(rise / 2, rise - rise / 2 + sign * offset);
                Point left = a.shift(fx * length, Integer.signum(b.y - a.y) * (rise / 2), fz * length);
                Point right = left.shift(alongX ? 0 : cross, 0, alongX ? cross : 0);
                line(route, a, left);
                line(route, left, right);
                line(route, right, b);
                for (int depth = 0; depth < width; depth++) {
                    for (int w = Math.min(0, cross); w <= Math.max(0, cross) + width - 1; w++) {
                        extras.add(new Tread(left.shift(fx * depth + (alongX ? 0 : w), 0,
                                fz * depth + (alongX ? w : 0)), ""));
                    }
                }
            }
            case "spiral" -> {
                if (width != 1) throw new IllegalArgumentException("螺旋梯只支持 width=1");
                int radius = Json.integer(args, "radius", 1), cx = Json.integer(args, "cx", a.x - radius);
                int cz = Json.integer(args, "cz", a.z);
                int perTurn = Json.integer(args, "stepsPerTurn", 8 * radius);
                if (radius < 1 || radius > 64 || perTurn != 8 * radius) {
                    throw new IllegalArgumentException("方格螺旋要求 stepsPerTurn=8×radius，半径 1–64");
                }
                int direction = Json.bool(args, "clockwise", true) ? 1 : -1;
                List<Point> ring = new ArrayList<>();
                for (int i = 0; i < perTurn; i++) {
                    int side = i / (2 * radius), n = i % (2 * radius) - radius;
                    ring.add(new Point(cx + switch (side) { case 0 -> radius; case 1 -> -n; case 2 -> -radius; default -> n; },
                            0, cz + switch (side) { case 0 -> n; case 1 -> radius; case 2 -> -n; default -> -radius; }));
                }
                int start = ring.indexOf(new Point(a.x, 0, a.z)), end = ring.indexOf(new Point(b.x, 0, b.z));
                if (start < 0 || end < 0) throw new IllegalArgumentException("螺旋端点必须都在指定半径的方环上");
                int steps = Math.floorMod(direction * (end - start), perTurn);
                while (steps < rise) steps += perTurn;
                steps = Json.integer(args, "steps", steps);
                if (steps < rise || steps > 10000 || Math.floorMod(start + steps * direction, perTurn) != end) {
                    throw new IllegalArgumentException("螺旋步数与端点或高差不匹配");
                }
                for (int i = 0; i <= steps; i++) {
                    Point p = ring.get(Math.floorMod(start + direction * i, perTurn));
                    route.add(p.shift(0, interpolate(a.y, b.y, i, steps), 0));
                }
            }
            default -> throw new IllegalArgumentException("kind 只支持 straight、switchback、spiral");
        }

        Map<Long, Tread> treads = new LinkedHashMap<>();
        boolean alongX = Math.abs(b.x - a.x) >= Math.abs(b.z - a.z);
        if (kind.equals("switchback")) alongX = Math.abs(b.z - a.z) >= width && Math.abs(b.x - a.x) <= 1;
        for (int i = 0; i < route.size(); i++) {
            Point p = route.get(i);
            Point prev = route.get(Math.max(0, i - 1)), next = route.get(Math.min(route.size() - 1, i + 1));
            Point lower = prev.y < p.y ? prev : next.y < p.y ? next : null;
            String facing = lower == null ? "" : facing(p.x - lower.x, p.z - lower.z);
            for (int w = 0; w < width; w++) {
                Point q = p.shift(alongX ? 0 : w, 0, alongX ? w : 0);
                treads.putIfAbsent(q.key(), new Tread(q, facing));
            }
        }
        for (Tread t : extras) treads.putIfAbsent(t.p.key(), t);
        int low = Math.min(a.y, b.y);
        long cells = 0;
        for (Tread t : treads.values()) {
            Point p = t.p;
            if (!inside(ctx, p)) throw new IllegalArgumentException("踏面或平台超出区域");
            for (int dy = 1; dy <= 2; dy++) {
                Point head = p.shift(0, dy, 0);
                VoxelWorld.Voxel existing = ctx.world.get(head.x, head.y, head.z);
                if (treads.containsKey(head.key()) || existing != null && !VoxelWorld.isAir(existing)) {
                    throw new IllegalArgumentException("净高不足 " + head);
                }
            }
            cells += 1L + (solid ? p.y - low : 0);
            if (cells > ctx.limit()) throw new IllegalArgumentException("楼梯超过单次构件预算");
            if (solid && kind.equals("spiral")) {
                for (int y = low; y < p.y; y++) {
                    if (treads.containsKey(VoxelWorld.key(p.x, y, p.z))) throw new IllegalArgumentException("多圈螺旋请关闭 solidUnder");
                }
            }
        }
        for (Tread t : treads.values()) {
            Point p = t.p;
            if (solid) for (int y = low; y < p.y; y++) ctx.put(p.x, y, p.z, ctx.wall);
            if (t.facing.isEmpty()) ctx.put(p.x, p.y, p.z, ctx.trim);
            else ctx.put(p.x, p.y, p.z, ctx.stair, "facing=" + t.facing + ",half=bottom,shape=straight");
        }
        JsonObject out = new JsonObject();
        out.addProperty("component", "stair");
        out.addProperty("kind", kind);
        out.addProperty("steps", route.size() - 1);
        out.addProperty("width", width);
        out.add("earthwork", ctx.earthwork());
        return out;
    }

    private static boolean inside(ComponentContext ctx, Point p) {
        return ctx.bounds != null && ctx.bounds.contains(p.x, p.y, p.z);
    }

    private static int interpolate(int a, int b, int i, int run) {
        return a + (int) Math.round((b - (double) a) * i / run);
    }

    /** 分别插值 X/Z。每次斜向位移插入同一标高的拐点，楼梯朝向始终沿一条轴。 */
    private static void line(List<Point> route, Point a, Point b) {
        int dx = Math.abs(b.x - a.x), dz = Math.abs(b.z - a.z);
        int run = Math.max(dx, dz);
        if (run < Math.abs(b.y - a.y) || run < 1 || run > 100_000) throw new IllegalArgumentException("直跑长度无法容纳高差或超出预算");
        if (route.isEmpty()) route.add(a);
        for (int i = 1; i <= run; i++) {
            Point prev = route.getLast();
            Point next = new Point(interpolate(a.x, b.x, i, run), interpolate(a.y, b.y, i, run),
                    interpolate(a.z, b.z, i, run));
            if (prev.x != next.x && prev.z != next.z) {
                route.add(dx >= dz ? new Point(prev.x, prev.y, next.z) : new Point(next.x, prev.y, prev.z));
            }
            route.add(next);
        }
    }

    private static String facing(int dx, int dz) {
        return dx > 0 ? "east" : dx < 0 ? "west" : dz > 0 ? "south" : "north";
    }
}
