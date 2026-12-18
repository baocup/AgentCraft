package baocup.builder.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * 选区原始地形勘测：把真实世界压成「一次调用就能拿来规划」的地形模型。
 *
 * <p>与 read_world 分工：read_world 给逐格原始方块（细节核对、分页）；这里给地表高度图、坡度、
 * 水域/植被/既有建筑分布、剖面与可建台地建议（规划决策）。按列采样 + 扫描预算，单次调用开销可控。
 */
public final class TerrainSurvey {
    public static final int DEFAULT_MAX_GRID = 48;
    /** 网格上限放宽：显式 step 不再被 maxGrid 反向钳制，规划精度由 Agent 自己决定。 */
    public static final int MAX_GRID_LIMIT = 512;
    public static final int DEFAULT_BUDGET = 262144;
    public static final int MAX_BUDGET = 8388608;
    /** 该列在范围内没有固体地形（水下深坑或未加载）。构件层据此判断基础标高。 */
    public static final int NONE = Integer.MIN_VALUE;
    static final char[] BANDS = {'.', ':', '-', '=', '+', '*', 'o', 'O', '@', '%'};

    static final int LOADED = 1, WATER = 2, LAVA = 4, TREE = 8, VEG = 16, BUILT = 32, ABOVE = 64, UNSAFE = 128;

    private TerrainSurvey() {
    }

    /** 采样结果与聚合量，供 TerrainReport 组装回执。 */
    static final class Scan {
        Bounds box;
        int nx, nz, step, reads, loadedCols;
        boolean truncated;
        int[][] gy, fy, fd, flag;
        char[][] cover;
        String[][] gid;
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE, n, above;
        int water, lava, trees, vegs, built, maxDepth;
        int[] wB, lB, tB, bB;
        long sum;
        final List<Integer> heights = new ArrayList<>();
        final Map<String, Integer> mats = new LinkedHashMap<>();

        int x(int i) {
            return (int) Math.min(box.x2, box.x1 + (long) i * step);
        }

        int z(int j) {
            return (int) Math.min(box.z2, box.z1 + (long) j * step);
        }
    }

    /** 一列的地表、覆盖和可用性分开记录。NONE 不会被替换为默认高度。 */
    public record Column(int x, int z, int groundY, String surface, boolean water,
                         int waterDepth, boolean loaded, int topY, boolean lava, boolean protect,
                         int supportY, Double standY, String unknownReason, int flags, char cover,
                         int fluidY, int depth, int reads) {}

    public static Column column(Level level, int x, int z, int yLo, int yHi) {
        return inspect(level, x, z, yLo, yHi, Integer.MAX_VALUE);
    }

    /** 所有读取发生在游戏线程，预算不足时不公布半列的数据。 */
    private static Column inspect(Level level, int x, int z, int yLo, int yHi, int remaining) {
        int bottom = Math.max(yLo, level.getMinBuildHeight());
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, bottom, z);
        if (!level.isLoaded(pos)) {
            return new Column(x, z, NONE, "", false, 0, false, NONE, false, false, NONE,
                    null, "UNLOADED", 0, '?', NONE, 0, 0);
        }
        int top = level.getHeightmapPos(Heightmap.Types.WORLD_SURFACE, pos).getY() - 1;
        int high = Math.min(top, Math.min(yHi, level.getMaxBuildHeight()-1));
        int flags = LOADED | (top > yHi ? ABOVE : 0);
        int fluids = 0, fluidY = NONE, reads = 0;
        char cover = ' ';
        boolean canopy = false;
        for (int y = high; y >= bottom; y--) {
            if (++reads > remaining) return null;
            BlockState state = level.getBlockState(pos.setY(y));
            if (state.isAir()) continue;
            String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
            String k = TerrainClass.key(id);
            if (cover == ' ') cover = TerrainClass.cover(k, state);
            if (!state.getFluidState().isEmpty()) {
                if (fluidY == NONE) fluidY = y;
                flags |= state.getFluidState().is(net.minecraft.tags.FluidTags.LAVA) ? LAVA : WATER;
                fluids++;
                if (state.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock) continue;
            }
            if (TerrainClass.tree(state)) {
                flags |= TREE;
                canopy = true;
                continue;
            }
            // 原木只有在竖直、未加工且本列上方有树冠时作树木处理。横梁和孤立原木待保护。
            if (canopy && state.is(net.minecraft.tags.BlockTags.LOGS) && !k.startsWith("stripped_")
                    && state.hasProperty(net.minecraft.world.level.block.RotatedPillarBlock.AXIS)
                    && state.getValue(net.minecraft.world.level.block.RotatedPillarBlock.AXIS)
                    == net.minecraft.core.Direction.Axis.Y) {
                flags |= TREE;
                continue;
            }
            var shape = state.getCollisionShape(level, pos);
            if (TerrainClass.plant(k, state) && shape.isEmpty()) {
                flags |= VEG;
                continue;
            }
            if (!id.startsWith("minecraft:") || !TerrainClass.terrain(k) || state.hasBlockEntity()) flags |= BUILT;
            boolean reliable = state.isFaceSturdy(level, pos, net.minecraft.core.Direction.UP)
                    && !k.equals("magma_block") && !k.equals("powder_snow") && !k.equals("pointed_dripstone")
                    && (flags & (ABOVE | WATER | LAVA | BUILT)) == 0;
            if (!reliable) flags |= UNSAFE;
            Double stand = null;
            if (!shape.isEmpty() && (flags & (WATER | LAVA)) == 0 && !k.equals("magma_block")
                    && !k.equals("cactus") && !k.equals("powder_snow") && !k.equals("pointed_dripstone")) {
                double face = shape.max(net.minecraft.core.Direction.Axis.Y);
                boolean clear = face <= 1 && y + 2 < level.getMaxBuildHeight();
                for (int d = 1; clear && d <= 2; d++) {
                    if (++reads > remaining) return null;
                    BlockPos up = pos.above(d);
                    BlockState other = level.getBlockState(up);
                    clear = other.getCollisionShape(level, up).isEmpty() && other.getFluidState().isEmpty()
                            && !other.is(net.minecraft.tags.BlockTags.FIRE);
                }
                if (clear) stand = y + face;
            }
            boolean protect = (flags & BUILT) != 0;
            String reason = (flags & ABOVE) != 0 ? "ABOVE_REGION" : protect ? "PROTECTED"
                    : (flags & LAVA) != 0 ? "LAVA" : (flags & WATER) != 0 ? "WATER"
                    : reliable ? "" : "UNSTABLE_FACE";
            return new Column(x, z, y, id, (flags & WATER) != 0, fluids, true, top,
                    (flags & LAVA) != 0, protect, reliable ? y : NONE, stand, reason, flags,
                    cover, fluidY, high - y + 1, reads);
        }
        return new Column(x, z, NONE, "", (flags & WATER) != 0, fluids, true, top,
                (flags & LAVA) != 0, false, NONE, null, "NO_SURFACE", flags | UNSAFE, cover,
                fluidY, Math.max(0, high-bottom+1), reads);
    }

    public static Bounds resolve(Bounds root, Bounds fallback, JsonObject args) {
        Bounds box = fallback;
        int n = 0;
        for (String key : List.of("bounds", "region", "footprint")) {
            if (!args.has(key)) continue;
            if (++n > 1) throw new IllegalArgumentException("请只指定一种地形范围");
            int[] a = Json.GSON.fromJson(args.get(key), int[].class);
            if (a == null || a.length != (key.equals("footprint") ? 4 : 6)) {
                throw new IllegalArgumentException("地形范围维数错误");
            }
            if (a.length == 6) box = Bounds.fromArray(a);
            else if (fallback != null) box = new Bounds(a[0], fallback.y1, a[1], a[2], fallback.y2, a[3]);
        }
        if (box == null || root == null || !root.contains(box)) {
            throw new IllegalArgumentException("地形范围必须在当前项目根区内");
        }
        return box.copy();
    }

    public static void survey(ServerLevel level, Bounds box, JsonObject args, JsonObject out) {
        new Job(level, box, args, out, false).advance(Long.MAX_VALUE);
    }

    public static void columns(Level level, JsonObject args, Bounds fallback, JsonObject out) {
        new Job(level, resolve(fallback, fallback, args), args, out, true).advance(Long.MAX_VALUE);
    }

    /** 同一页可跨多个 tick。行优先的 offset 始终指向下一完整列，固定精度永不静默调粗。 */
    public static final class Job {
        private final Level level;
        private final Bounds box;
        private final JsonObject out;
        private final boolean precise, compact;
        private final int offset, total, width, height, budget, tolerance;
        private final Scan s = new Scan();
        private int index, maxDepth, unknown;
        private long tickMicros;
        private final Map<String, JsonArray> matrices = new LinkedHashMap<>();
        private final StringBuilder digest = new StringBuilder();
        private final java.util.Set<String> missing = new java.util.LinkedHashSet<>();

        public Job(Level level, Bounds box, JsonObject args, JsonObject out, boolean precise) {
            this.level = level;
            this.box = box.copy();
            this.out = out;
            this.precise = precise;
            this.compact = !"full".equalsIgnoreCase(Json.str(args, "detail", "full"));
            int maxGrid = clamp(Json.integer(args, "maxGrid", DEFAULT_MAX_GRID), 8, MAX_GRID_LIMIT);
            tolerance = clamp(Json.integer(args, "tolerance", 1), 0, 16);
            budget = clamp(Json.integer(args, "scanBudget", precise ? MAX_BUDGET : DEFAULT_BUDGET), 4096, MAX_BUDGET);
            int requested = Math.max(0, Json.integer(args, "step", precise ? 1 : 0));
            long sx = box.sizeXLong(), sz = box.sizeZLong();
            int step = requested > 0 ? requested : (int) Math.max(1, Math.max(ceil(sx,maxGrid), ceil(sz,maxGrid)));
            boolean fixed = precise || Json.bool(args, "fixedStep", false);
            if (!fixed) {
                int high = Integer.MAX_VALUE, low = step;
                while (low < high) {
                    int mid = low + (high - low) / 2;
                    if (ceil(sx,mid) > budget / ceil(sz,mid)) low = mid+1;
                    else high = mid;
                }
                step = low;
            }
            s.step = step;
            if (ceil(sx,step) > Integer.MAX_VALUE / ceil(sz,step)) throw new IllegalArgumentException("网格过大，请分区");
            width = (int) ceil(sx,step);
            height = (int) ceil(sz,step);
            total = width * height;
            offset = Json.integer(args, "offset", 0);
            if (offset < 0 || offset >= total) throw new IllegalArgumentException("offset 超出网格");
            int limit = precise ? clamp(Json.integer(args, "maxColumns",65536), 1,262144) : 65536;
            int col = offset % width, row = offset / width;
            s.nx = Math.min(limit, width-col);
            s.nz = col != 0 || s.nx != width ? 1 : Math.min(height-row, limit / s.nx);
            s.box = new Bounds((int)(box.x1 + (long)col * step), box.y1,
                    (int)(box.z1 + (long)row * step), box.x2, box.y2, box.z2);
            s.gy = new int[s.nx][s.nz];
            s.fy = new int[s.nx][s.nz];
            s.fd = new int[s.nx][s.nz];
            s.flag = new int[s.nx][s.nz];
            s.cover = new char[s.nx][s.nz];
            s.gid = new String[s.nx][s.nz];
            for (int i = 0; i < s.nx; i++) {
                java.util.Arrays.fill(s.gy[i], NONE);
                java.util.Arrays.fill(s.fy[i], NONE);
                java.util.Arrays.fill(s.cover[i], '?');
            }
            if (precise && !compact) {
                for (String k : List.of("groundY","surface","topY","supportY","standY","water","lava",
                        "protected","unknownReason","cover")) matrices.put(k,new JsonArray());
            }
            out.addProperty("requestedStep",requested);
            out.addProperty("actualStep",step);
            out.addProperty("step",step);
            out.addProperty("stepOverridden",requested > 0 && requested != step);
            if (requested > 0 && requested != step) out.addProperty("stepOverrideReason","网格列数超过读取预算，fixedStep 可保持步长分页");
            out.addProperty("dimension",level.dimension().location().toString());
            out.add("region",Json.GSON.toJsonTree(box.toArray()));
            digest.append(Json.str(out,"worldId","")).append('|').append(level.dimension().location())
                    .append('|').append(box.display()).append('|').append(offset).append('|').append(step);
        }

        public boolean advance(long deadline) {
            long start = System.nanoTime();
            while (index < s.nx*s.nz) {
                if (System.nanoTime() >= deadline) {
                    tickMicros += (System.nanoTime()-start)/1000;
                    return false;
                }
                int i = index % s.nx, j = index / s.nx;
                Column c = inspect(level,s.x(i),s.z(j),box.y1,box.y2,budget-s.reads);
                if (c == null) {
                    s.reads = budget;
                    break;
                }
                s.reads += c.reads;
                s.gy[i][j] = c.groundY;
                s.cover[i][j] = c.cover;
                s.gid[i][j] = c.surface;
                s.fy[i][j] = c.fluidY;
                s.fd[i][j] = c.waterDepth;
                s.flag[i][j] = c.flags;
                maxDepth = Math.max(maxDepth, c.depth);
                if (c.loaded) s.loadedCols++;
                else missing.add((c.x >> 4) + "," + (c.z >> 4));
                if (c.supportY == NONE) unknown++;
                digest.append('|').append(c.groundY).append(',').append(c.topY).append(',').append(c.flags)
                        .append(',').append(c.fluidY).append(',').append(c.surface).append(',').append(c.standY);
                for (var entry : matrices.entrySet()) {
                    JsonArray matrix = entry.getValue();
                    if (i == 0) matrix.add(new JsonArray());
                    JsonArray line = matrix.get(j).getAsJsonArray();
                    switch (entry.getKey()) {
                        case "groundY" -> line.add(c.groundY == NONE ? null : c.groundY);
                        case "topY" -> line.add(c.topY == NONE ? null : c.topY);
                        case "supportY" -> line.add(c.supportY == NONE ? null : c.supportY);
                        case "standY" -> line.add(c.standY);
                        case "surface" -> line.add(c.surface);
                        case "water" -> line.add(c.water);
                        case "lava" -> line.add(c.lava);
                        case "protected" -> line.add(c.protect);
                        case "unknownReason" -> line.add(c.unknownReason);
                        case "cover" -> line.add(String.valueOf(c.cover));
                    }
                }
                index++;
            }
            if (index == 0) throw new IllegalArgumentException("预算无法完成一列，请提高 scanBudget");
            s.nz = (int) ceil(index,s.nx);
            s.nx = Math.min(s.nx,index);
            s.truncated = offset+index < total;
            aggregate(s);
            out.addProperty("offset",offset);
            out.addProperty("truncated",s.truncated);
            out.addProperty("hasMore",s.truncated);
            if (s.truncated) out.addProperty("nextOffset",offset+index);
            out.addProperty("sampledColumns",index);
            out.addProperty("loadedColumns",s.loadedCols);
            out.addProperty("unloadedColumns",index-s.loadedCols);
            out.addProperty("unknownColumns",unknown);
            out.addProperty("protectedColumns",s.built);
            out.addProperty("reads",s.reads);
            out.addProperty("sampleDepth",maxDepth);
            out.addProperty("coverage",round(s.loadedCols/(double)total));
            out.addProperty("surfaceOnly",true);
            out.addProperty("totalColumns",total);
            out.addProperty("terrainFingerprint",CommitProtocol.fingerprint(digest.toString()));
            if (!missing.isEmpty()) out.add("missingChunks",Json.GSON.toJsonTree(missing));
            JsonObject grid = new JsonObject();
            grid.addProperty("nx",s.nx);
            grid.addProperty("nz",s.nz);
            grid.addProperty("originX",s.box.x1);
            grid.addProperty("originZ",s.box.z1);
            grid.addProperty("totalNx",width);
            grid.addProperty("totalNz",height);
            if (precise) {
                grid.entrySet().forEach(e -> out.add(e.getKey(),e.getValue()));
                out.addProperty("waterColumns",s.water);
                out.addProperty("lavaColumns",s.lava);
                matrices.forEach(out::add);
                JsonObject stats = new JsonObject();
                if (s.n > 0) {
                    stats.addProperty("min",s.min);
                    stats.addProperty("max",s.max);
                    stats.addProperty("avg",round(s.sum/(double)s.n));
                    stats.addProperty("relief",s.max-s.min);
                }
                out.add("stats",stats);
            } else {
                out.add("grid",grid);
                out.addProperty("tolerance",tolerance);
                out.addProperty("cellSize",s.step + "x" + s.step);
                int center = index / 2, i = center % s.nx, j = center / s.nx;
                int y = s.gy[i][j];
                if (y != NONE && level instanceof ServerLevel server) {
                    out.addProperty("biome",biome(server,s.x(i),y,s.z(j)));
                    out.addProperty("biomeY",y);
                }
                TerrainReport.write(out,s,compact,tolerance);
            }
            if (s.loadedCols == 0) out.addProperty("error","本页区块都未加载");
            out.addProperty("tickMicros",tickMicros + (System.nanoTime()-start)/1000);
            return true;
        }
    }

    private static void aggregate(Scan s) {
        for (int i = 0; i < s.nx; i++) {
            for (int j = 0; j < s.nz; j++) {
                int f = s.flag[i][j];
                if ((f & LOADED) == 0) {
                    continue;
                }
                int x = s.x(i), z = s.z(j);
                if ((f & ABOVE) != 0) {
                    s.above++;
                }
                if ((f & WATER) != 0) {
                    s.water++;
                    s.maxDepth = Math.max(s.maxDepth, s.fd[i][j]);
                    s.wB = grow(s.wB, x, z);
                }
                if ((f & LAVA) != 0) {
                    s.lava++;
                    s.lB = grow(s.lB, x, z);
                }
                if ((f & TREE) != 0) {
                    s.trees++;
                    s.tB = grow(s.tB, x, z);
                }
                if ((f & VEG) != 0) {
                    s.vegs++;
                }
                if ((f & BUILT) != 0) {
                    s.built++;
                    s.bB = grow(s.bB, x, z);
                }
                if (s.gy[i][j] != NONE) {
                    s.min = Math.min(s.min, s.gy[i][j]);
                    s.max = Math.max(s.max, s.gy[i][j]);
                    s.sum += s.gy[i][j];
                    s.n++;
                    s.heights.add(s.gy[i][j]);
                    s.mats.merge(s.gid[i][j], 1, Integer::sum);
                }
            }
        }
    }

    static int[] grow(int[] b, int x, int z) {
        if (b == null) {
            return new int[]{x, z, x, z};
        }
        b[0] = Math.min(b[0], x);
        b[1] = Math.min(b[1], z);
        b[2] = Math.max(b[2], x);
        b[3] = Math.max(b[3], z);
        return b;
    }

    private static String biome(ServerLevel level, int x, int y, int z) {
        try {
            return level.getBiome(new BlockPos(x, y, z)).unwrapKey()
                    .map(k -> k.location().toString()).orElse("unknown");
        } catch (RuntimeException ex) {
            return "unknown";
        }
    }

    static long ceil(long a, long b) {
        return (a + b - 1) / b;
    }

    static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    static double round(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}