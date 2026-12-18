package baocup.builder.agent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import baocup.builder.util.Bounds;

/**
 * 建造过程的唯一权威状态：一个稀疏体素表，键是绝对世界整数坐标。
 *
 * 借鉴 MineBench / 3D-GPT 的做法，模型只负责「哪些方块放在哪里」，本地只做编译与执行。
 * 所有工具（放置 / 形状 / 删除 / 读取 / 渲染）都读写这一份状态，避免「模型以为的」与
 * 「世界里真实的」两套坐标打架。任何写入都做硬校验，并把实际落地范围与被拒条目回执给模型。
 */
public final class VoxelWorld {
    /** 与 Placement.key() 完全一致的坐标打包方式，渲染器可直接命中。 */
    public static long key(int x, int y, int z) {
        return (((long) x & 0x3FFFFFF) << 38)
                | (((long) z & 0x3FFFFFF) << 12)
                | ((long) (y + 64) & 0xFFF);
    }

    public record Voxel(int x, int y, int z, String block, String state) {
        public String fullState() {
            return state == null || state.isBlank() ? block : block + "[" + state + "]";
        }
    }

    public record Rejection(int x, int y, int z, String reason) {
    }

    public static final class WriteResult {
        public int placed;
        public int unchanged;
        public int skipped;
        public int removed;
        public final List<Rejection> rejections = new ArrayList<>();
        public int minX = Integer.MAX_VALUE;
        public int minY = Integer.MAX_VALUE;
        public int minZ = Integer.MAX_VALUE;
        public int maxX = Integer.MIN_VALUE;
        public int maxY = Integer.MIN_VALUE;
        public int maxZ = Integer.MIN_VALUE;

        void touched(int x, int y, int z) {
            minX = Math.min(minX, x);
            minY = Math.min(minY, y);
            minZ = Math.min(minZ, z);
            maxX = Math.max(maxX, x);
            maxY = Math.max(maxY, y);
            maxZ = Math.max(maxZ, z);
        }

        public JsonObject actualBounds() {
            JsonObject o = new JsonObject();
            if (placed + removed == 0) {
                o.add("min", new JsonArray());
                o.add("max", new JsonArray());
                return o;
            }
            JsonArray min = new JsonArray();
            min.add(minX);
            min.add(minY);
            min.add(minZ);
            JsonArray max = new JsonArray();
            max.add(maxX);
            max.add(maxY);
            max.add(maxZ);
            o.add("min", min);
            o.add("max", max);
            return o;
        }

        public JsonArray rejectionJson() {
            JsonArray array = new JsonArray();
            for (Rejection rejection : rejections) {
                JsonObject item = new JsonObject();
                item.addProperty("x", rejection.x());
                item.addProperty("y", rejection.y());
                item.addProperty("z", rejection.z());
                item.addProperty("reason", rejection.reason());
                array.add(item);
            }
            return array;
        }
    }

    private volatile ConcurrentHashMap<Long, Voxel> voxels = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong revision = new java.util.concurrent.atomic.AtomicLong();
    private int capacity = Integer.MAX_VALUE;

    public void capacity(int max) { capacity = max; }
    public void restore(Map<Long, Voxel> snapshot, long savedRevision) {
        if (!voxels.isEmpty() || snapshot.size() > capacity) throw new IllegalStateException("无法装入草稿");
        for (var entry : snapshot.entrySet()) {
            Voxel v = entry.getValue();
            if (entry.getKey() != key(v.x(), v.y(), v.z())) throw new IllegalArgumentException("草稿坐标不符");
        }
        voxels.putAll(snapshot);
        revision.set(savedRevision);
    }

    public long revision() { return revision.get(); }
    public Map<Long, Voxel> snapshot() { return Map.copyOf(voxels); }

    /** 构件在隔离副本上运行。失败和超预算不发布，覆盖后内容相同也不增加修订。 */
    public synchronized JsonObject stage(java.util.function.Function<VoxelWorld, JsonObject> action) {
        VoxelWorld work = new VoxelWorld(selection, minY, maxY, forbiddenZones);
        work.capacity(capacity);
        work.voxels.putAll(voxels);
        work.revision.set(revision());
        JsonObject result = action.apply(work);
        if (result.has("error")) {
            result.addProperty("applied",false);
            result.addProperty("placed",0);
            result.addProperty("removed",0);
        } else if (!voxels.equals(work.voxels)) {
            voxels = work.voxels;
            revision.incrementAndGet();
        } else {
            result.addProperty("placed",0);
            result.addProperty("removed",0);
            result.addProperty("changed",0);
        }
        result.addProperty("localBlocks",realSize());
        return result;
    }

    private final Bounds selection;
    private final int minY;
    private final int maxY;
    private final List<Bounds> forbiddenZones;

    public VoxelWorld(Bounds selection) {
        this(selection, -64, 319, List.of());
    }

    public VoxelWorld(Bounds selection, int minY, int maxY, List<Bounds> forbiddenZones) {
        this.selection = selection == null ? null : selection.copy();
        this.minY = minY;
        this.maxY = maxY;
        this.forbiddenZones = forbiddenZones == null ? List.of() : List.copyOf(forbiddenZones);
    }

    /** 从上一版本的完整方块图恢复，用于「修改建筑」。 */
    public void load(List<Placement> previous) {
        for (Placement placement : previous) {
            placement.normalize();
            if ("minecraft:air".equals(placement.block)
                    || validate(placement.x, placement.y, placement.z, placement.block) != null) {
                continue;
            }
            voxels.put(key(placement.x, placement.y, placement.z),
                    new Voxel(placement.x, placement.y, placement.z,
                            placement.block, placement.state));
        }
    }

    public int size() {
        return voxels.size();
    }

    /** 清空整个局部体素表（先提交再清空）：不影响服务端世界与已提交版本。 */
    public synchronized void clear() {
        if (!voxels.isEmpty()) revision.incrementAndGet();
        voxels.clear();
    }

    /** 空气体素只是「删除墓碑」，不是真实方块；统计与展示一律排除。 */
    public static boolean isAir(Voxel v) {
        return v != null && ("minecraft:air".equals(v.block()) || "air".equals(v.block())
                || "minecraft:cave_air".equals(v.block()) || "minecraft:void_air".equals(v.block()));
    }

    public int realSize() {
        int count = 0;
        for (Voxel v : voxels.values()) {
            if (!isAir(v)) {
                count++;
            }
        }
        return count;
    }

    public Bounds selection() {
        return selection;
    }

    public Voxel get(int x, int y, int z) {
        return voxels.get(key(x, y, z));
    }

    /** 基础 id 校验；状态串留给 BlockIndex.toState 过滤，避免把合法属性误判成非法方块。 */
    public String validate(int x, int y, int z, String block) {
        if (selection != null && !selection.contains(x, y, z)) {
            return "坐标落在选区外";
        }
        if (y < minY || y > maxY) {
            return "Y 超出世界高度范围 " + minY + ".." + maxY;
        }
        for (Bounds forbidden : forbiddenZones) {
            if (forbidden.contains(x, y, z)) {
                return "坐标位于禁建区";
            }
        }
        if (block == null || block.isBlank()) {
            return "方块 id 为空";
        }
        String base = block;
        int bracket = base.indexOf('[');
        if (bracket >= 0) {
            base = base.substring(0, bracket);
        }
        if (!base.contains(":")) {
            base = "minecraft:" + base;
        }
        if (!BlockIndex.get().isValid(base)) {
            return "方块 id 不存在：" + base;
        }
        return null;
    }

    public synchronized WriteResult write(WriteResult result, int x, int y, int z,
                             String block, String state, boolean addOnly) {
        String reason = validate(x, y, z, block);
        if (reason != null) {
            result.rejections.add(new Rejection(x, y, z, reason));
            return result;
        }
        long key = key(x, y, z);
        if (voxels.size() >= capacity && !voxels.containsKey(key)) {
            result.rejections.add(new Rejection(x, y, z, "本地体素达到上限"));
            return result;
        }
        if (addOnly && voxels.containsKey(key) && !isAir(voxels.get(key))) {
            result.skipped++;
            return result;
        }
        String normalized = BlockStates.canonical(block, state);
        if (normalized == null) {
            result.rejections.add(new Rejection(x, y, z, "方块状态或属性无效"));
            return result;
        }
        int bracket = normalized.indexOf('[');
        Voxel value = new Voxel(x, y, z, BlockStates.base(normalized),
                bracket < 0 ? "" : normalized.substring(bracket + 1, normalized.length()-1));
        if (value.equals(voxels.get(key))) {
            result.unchanged++;
            return result;
        }
        voxels.put(key, value);
        revision.incrementAndGet();
        result.placed++;
        result.touched(x, y, z);
        return result;
    }

    public synchronized WriteResult erase(WriteResult result, int x, int y, int z) {
        if (selection != null && !selection.contains(x, y, z)) {
            result.rejections.add(new Rejection(x, y, z, "坐标落在选区外"));
            return result;
        }
        for (Bounds forbidden : forbiddenZones) {
            if (forbidden.contains(x, y, z)) {
                result.rejections.add(new Rejection(x, y, z, "坐标位于禁建区"));
                return result;
            }
        }
        if (voxels.remove(key(x, y, z)) != null) {
            revision.incrementAndGet();
            result.removed++;
            result.touched(x, y, z);
        }
        return result;
    }

    public List<Voxel> all() {
        List<Voxel> out = new ArrayList<>(voxels.values());
        out.sort(Comparator.comparingInt((Voxel v) -> v.y())
                .thenComparingInt(Voxel::x).thenComparingInt(Voxel::z));
        return out;
    }

    public List<Voxel> inRegion(int[] box) {
        List<Voxel> out = new ArrayList<>();
        for (Voxel voxel : voxels.values()) {
            if (inside(voxel, box)) {
                out.add(voxel);
            }
        }
        out.sort(Comparator.comparingInt((Voxel v) -> v.y())
                .thenComparingInt(Voxel::x).thenComparingInt(Voxel::z));
        return out;
    }

    private static boolean inside(Voxel v, int[] box) {
        return v.x() >= box[0] && v.x() <= box[3]
                && v.y() >= box[1] && v.y() <= box[4]
                && v.z() >= box[2] && v.z() <= box[5];
    }

    /** 当前真实占用的坐标范围；坐标一律以它为准，模型不必凭记忆推测。 */
    public int[] occupiedBounds() {
        return occupiedBounds(voxels.values());
    }

    public static int[] occupiedBounds(Iterable<Voxel> voxels) {
        int[] b = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE,
                Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
        boolean found = false;
        for (Voxel v : voxels) {
            if (isAir(v)) {
                continue;
            }
            found = true;
            b[0] = Math.min(b[0], v.x());
            b[1] = Math.min(b[1], v.y());
            b[2] = Math.min(b[2], v.z());
            b[3] = Math.max(b[3], v.x());
            b[4] = Math.max(b[4], v.y());
            b[5] = Math.max(b[5], v.z());
        }
        return found ? b : null;
    }

    public Map<String, Integer> materials() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Voxel v : voxels.values()) {
            if (!isAir(v)) {
                counts.merge(v.block(), 1, Integer::sum);
            }
        }
        return counts;
    }

    /** 每层的格数、材质与坐标范围，帮助模型在体素很多时定位。 */
    public JsonArray layerSummary() {
        Map<Integer, List<Voxel>> byY = new LinkedHashMap<>();
        for (Voxel v : voxels.values()) {
            if (!isAir(v)) {
                byY.computeIfAbsent(v.y(), k -> new ArrayList<>()).add(v);
            }
        }
        JsonArray layers = new JsonArray();
        for (Map.Entry<Integer, List<Voxel>> e : byY.entrySet()) {
            JsonObject item = new JsonObject();
            item.addProperty("y", e.getKey());
            item.addProperty("blocks", e.getValue().size());
            Map<String, Integer> mats = new LinkedHashMap<>();
            int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
            int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
            for (Voxel v : e.getValue()) {
                mats.merge(v.block(), 1, Integer::sum);
                minX = Math.min(minX, v.x());
                maxX = Math.max(maxX, v.x());
                minZ = Math.min(minZ, v.z());
                maxZ = Math.max(maxZ, v.z());
            }
            JsonObject box = new JsonObject();
            box.addProperty("minX", minX);
            box.addProperty("maxX", maxX);
            box.addProperty("minZ", minZ);
            box.addProperty("maxZ", maxZ);
            item.add("span", box);
            JsonObject top = new JsonObject();
            mats.entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .limit(5)
                    .forEach(entry -> top.addProperty(entry.getKey(), entry.getValue()));
            item.add("materials", top);
            layers.add(item);
        }
        return layers;
    }

    /** 导出成 Placement，供 gzip 存档、差量修改与视觉渲染复用。 */
    public List<Placement> placements() {
        List<Placement> out = new ArrayList<>(voxels.size());
        for (Voxel v : voxels.values()) {
            out.add(new Placement(v.x(), v.y(), v.z(), v.block(), v.state()));
        }
        return out;
    }
}
