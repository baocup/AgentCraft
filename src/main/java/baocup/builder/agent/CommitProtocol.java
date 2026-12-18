package baocup.builder.agent;

import baocup.builder.util.Json;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** 两端共享的提交清单。分片哈希绑定坐标顺序、方块和属性，整批哈希与传输分片方式无关。 */
public final class CommitProtocol {
    public static final String VERSION = "2";
    // Minecraft serverbound custom payload 的物理上限比 clientbound 小得多。
    public static final int MAX_BATCH_BYTES = 26_000;
    public static final int MAX_BATCH_BLOCKS = 4096;
    public static final int MAX_BATCHES = 8192;

    private CommitProtocol() {}

    public record Entry(int x, int y, int z, String state) {
        public Entry {
            if (state == null || state.isBlank() || state.length() > 1024 || state.indexOf('\n') >= 0
                    || x < -30_000_000 || x >= 30_000_000 || z < -30_000_000 || z >= 30_000_000
                    || y < -2048 || y >= 2048) throw new IllegalArgumentException("无效方块坐标或状态");
        }
        public long key() { return VoxelWorld.key(x, y, z); }
        public Placement placement() {
            int i = state.indexOf('[');
            return i < 0 ? new Placement(x, y, z, state)
                    : new Placement(x, y, z, state.substring(0, i), state.substring(i + 1, state.length() - 1));
        }
    }

    public record Header(String commitId, String taskId, String projectId, String worldId, String dimension,
                         String regionId, String permissionVersion, String claimId, int baseVersion,
                         long revision, int batchCount, int total, String deltaHash, String summary, String expectedWorldHash) {
        public Header(String commitId, String taskId, String projectId, String worldId, String dimension,
                      String regionId, String permissionVersion, String claimId, int baseVersion,
                      long revision, int batchCount, int total, String deltaHash, String summary) {
            this(commitId, taskId, projectId, worldId, dimension, regionId, permissionVersion, claimId, baseVersion,
                    revision, batchCount, total, deltaHash, summary, "");
        }
        public Header {
            if (expectedWorldHash == null) expectedWorldHash = "";
            if (!expectedWorldHash.isEmpty() && !expectedWorldHash.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("前镜像指纹无效");
            if (!UUID.fromString(commitId).toString().equals(commitId)) throw new IllegalArgumentException("事务标识无效");
            if (taskId.isBlank() || projectId.isBlank() || worldId.isBlank() || dimension.isBlank()
                    || regionId.isBlank() || permissionVersion.isBlank() || claimId == null
                    || baseVersion < 0 || revision < 0 || batchCount < 1 || batchCount > MAX_BATCHES
                    || total < batchCount || total > batchCount * MAX_BATCH_BLOCKS
                    || !deltaHash.matches("[a-f0-9]{64}") || summary == null || summary.length() > 512) {
                throw new IllegalArgumentException("提交清单不完整");
            }
        }
    }

    public record Batch(int batchIndex, String batchHash, List<Entry> blocks) {
        public Batch {
            blocks = List.copyOf(blocks);
            if (batchIndex < 0 || blocks.isEmpty() || blocks.size() > MAX_BATCH_BLOCKS
                    || !hash(blocks).equals(batchHash)) throw new IllegalArgumentException("分片校验失败");
        }
    }

    public static List<Batch> split(List<Entry> entries) {
        List<Batch> batches = new ArrayList<>();
        int start = 0, bytes = 2;
        for (int i = 0; i < entries.size(); i++) {
            int length = Json.GSON.toJson(entries.get(i)).getBytes(StandardCharsets.UTF_8).length + 1;
            if (bytes + length > MAX_BATCH_BYTES || i - start == MAX_BATCH_BLOCKS) {
                List<Entry> part = entries.subList(start, i);
                batches.add(new Batch(batches.size(), hash(part), part));
                start = i;
                bytes = 2;
            }
            bytes += length;
        }
        if (start < entries.size()) {
            List<Entry> part = entries.subList(start, entries.size());
            batches.add(new Batch(batches.size(), hash(part), part));
        }
        if (batches.isEmpty() || batches.size() > MAX_BATCHES) throw new IllegalArgumentException("请按区域拆分提交");
        return List.copyOf(batches);
    }

    public static final class Manifest {
        public final Header header;
        private final Map<Integer, Batch> batches = new TreeMap<>();
        private int count;

        public Manifest(Header header) { this.header = Objects.requireNonNull(header); }

        /** 同号同内容是幂等重传。混入新内容必须拒绝，不能覆盖已接收的片。 */
        public boolean add(Batch batch) {
            int index = batch.batchIndex();
            if (index >= header.batchCount()) throw new IllegalArgumentException("分片序号越界");
            Batch previous = batches.get(index);
            if (previous != null) {
                if (!previous.equals(batch)) throw new IllegalArgumentException("同号分片内容冲突");
                return false;
            }
            if (count + batch.blocks().size() > header.total()) throw new IllegalArgumentException("提交超过声明总量");
            batches.put(index, batch);
            count += batch.blocks().size();
            return true;
        }

        public int received() { return count; }
        public boolean complete() { return batches.size() == header.batchCount(); }
        public List<Integer> missing() {
            List<Integer> missing = new ArrayList<>();
            for (int i = 0; i < header.batchCount(); i++) if (!batches.containsKey(i)) missing.add(i);
            return missing;
        }
        public List<String> hashes() { return batches.values().stream().map(Batch::batchHash).toList(); }
        public List<Entry> verify() {
            if (!complete() || count != header.total()) throw new IllegalStateException("事务缺片或数量不符");
            List<Entry> entries = new ArrayList<>(count);
            Set<Long> keys = new HashSet<>();
            for (Batch batch : batches.values()) {
                for (Entry e : batch.blocks()) {
                    if (!keys.add(e.key())) throw new IllegalArgumentException("提交包含重复坐标");
                    entries.add(e);
                }
            }
            if (!hash(entries).equals(header.deltaHash())) throw new IllegalArgumentException("整批差量校验失败");
            entries.sort(Comparator.comparingInt(Entry::y).thenComparingInt(Entry::x).thenComparingInt(Entry::z));
            return List.copyOf(entries);
        }
    }

    public static String hash(List<Entry> entries) {
        MessageDigest digest = sha256();
        for (Entry e : entries) {
            digest.update((e.x() + "," + e.y() + "," + e.z() + "," + e.state() + "\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    public static String fingerprint(String value) {
        return HexFormat.of().formatHex(sha256().digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    public static JsonObject admission(int blocks, int pending, int capacity, boolean active, int retryMs) {
        JsonObject out = new JsonObject();
        String code = blocks <= 0 ? "INVALID_ARGUMENT" : blocks > capacity ? "SPLIT_REQUIRED"
                : active || (long) pending + blocks > capacity ? "BUSY" : "OK";
        out.addProperty("allowed", code.equals("OK"));
        out.addProperty("code", code);
        out.addProperty("capacity", capacity);
        out.addProperty("pendingBlocks", pending);
        out.addProperty("requestedBlocks", blocks);
        out.addProperty("retryable", code.equals("BUSY"));
        out.addProperty("retryAfterMs", code.equals("BUSY") ? retryMs : 0);
        if (!code.equals("OK")) {
            out.addProperty("accepted", 0);
            out.addProperty("next", switch (code) {
                case "SPLIT_REQUIRED" -> "split_by_region";
                case "BUSY" -> "wait_for_commit";
                default -> "specify_requestedBlocks";
            });
            out.addProperty("error", switch (code) {
                case "SPLIT_REQUIRED" -> "差量超过空队列容量，请分区提交";
                case "BUSY" -> "上批尚未结束，请按事务查询";
                default -> "预检必须指定实际差量 requestedBlocks";
            });
            out.add("reason", out.get("error"));
        }
        return out;
    }
}
