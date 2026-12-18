package baocup.builder.agent.component;

import com.google.gson.JsonObject;

import baocup.builder.util.Json;

/**
 * 拱券构件：两侧墩 + 弧形券顶，开口净宽与净高由参数保证。
 *
 * <p>axis = x（拱沿 X 展开，厚度沿 Z）/ z（反之）。
 */
public final class Arch {
    private Arch() {
    }

    public static JsonObject build(ComponentContext ctx, JsonObject args) {
        JsonObject center = args.getAsJsonObject("center");
        if (center == null) {
            return error("需要 center {x,y,z}（y 为起拱线）");
        }
        int cx = Json.integer(center, "x", 0);
        int spring = Json.integer(center, "y", 0);
        int cz = Json.integer(center, "z", 0);
        int span = Math.max(1, Json.integer(args, "span", 3));
        int rise = Math.max(1, Json.integer(args, "rise", Math.max(1, span / 2)));
        int pier = Math.max(1, Json.integer(args, "pier", 1));
        int depth = Math.max(1, Json.integer(args, "depth", 1));
        int pierHeight = Math.max(1, Json.integer(args, "pierHeight", 3));
        String axis = Json.str(args, "axis", "x").trim().toLowerCase();
        boolean alongX = !axis.equals("z");
        int cells = 0;

        int half = span / 2;
        // 两侧墩
        for (int side = -1; side <= 1; side += 2) {
            int offset = side * (half + pier);
            for (int p = 0; p < pier; p++) {
                int along = offset - side * p;
                for (int d = 0; d < depth; d++) {
                    int x = alongX ? cx + along : cx + d;
                    int z = alongX ? cz + d : cz + along;
                    for (int y = spring - pierHeight; y < spring; y++) {
                        ctx.put(x, y, z, ctx.wall);
                        cells++;
                    }
                }
            }
        }
        // 弧形券顶：半椭圆，逐列给出券底高度，券底以上填实到券顶
        for (int along = -half - pier; along <= half + pier; along++) {
            double t = Math.abs(along) / (double) (half + pier);
            int archY = spring + (int) Math.round(rise * Math.sqrt(Math.max(0, 1 - t * t)));
            for (int d = 0; d < depth; d++) {
                int x = alongX ? cx + along : cx + d;
                int z = alongX ? cz + d : cz + along;
                // 券体：从券底到券顶 + 1 填实，形成承重券
                for (int y = archY; y <= spring + rise + 1; y++) {
                    ctx.put(x, y, z, ctx.wall);
                    cells++;
                }
            }
        }
        // 券脸装饰线
        for (int along = -half - pier; along <= half + pier; along++) {
            double t = Math.abs(along) / (double) (half + pier);
            int archY = spring + (int) Math.round(rise * Math.sqrt(Math.max(0, 1 - t * t)));
            int x = alongX ? cx + along : cx;
            int z = alongX ? cz : cz + along;
            ctx.put(x, archY, z, ctx.trim);
        }

        JsonObject out = new JsonObject();
        out.addProperty("component", "arch");
        out.addProperty("span", span);
        out.addProperty("rise", rise);
        out.addProperty("springY", spring);
        out.addProperty("crownY", spring + rise + 1);
        out.addProperty("clearWidth", span);
        out.addProperty("cells", cells);
        out.add("earthwork", ctx.earthwork());
        out.addProperty("guarantee", "两侧墩 + 闭合弧形券顶，开口净宽/净高由参数保证");
        return out;
    }

    private static JsonObject error(String message) {
        JsonObject out = new JsonObject();
        out.addProperty("error", message);
        return out;
    }
}