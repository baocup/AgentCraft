package baocup.builder.memory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import baocup.builder.util.Bounds;

/**
 * 单个建造任务的完整记忆。任务结束后不删除：
 * - 内存里常驻（服务端生命周期内）
 * - 每次改动原子写入 config/agentcraft/memory/tasks/&lt;uuid&gt;.json
 * - 每个完成版本另存 gzip 的完整方块图，用于修改时做差量对比
 * 游戏 / 服务器重启后由 MemoryStore 重新加载。
 */
public final class BuildMemory {
    public String taskId = "";
    /** 源手杖任务同时是项目标识。代理的根区与禁建区来自该源，不能由客户端自行指定。 */
    public String projectId = "";
    public String worldId = "";
    public String registeredAgent = "";
    public long permissionRevision;
    public Map<String, Receipt> receipts = new LinkedHashMap<>();
    public String lastCommitId = "";
    public com.google.gson.JsonObject reviewPlan;
    public transient com.google.gson.JsonObject progress;
    public record Receipt(baocup.builder.agent.CommitProtocol.Header header,
                          List<String> hashes, com.google.gson.JsonObject result) {}

    public String project() {
        return projectId == null || projectId.isBlank() ? taskId : projectId;
    }

    public String permissionVersion() {
        return baocup.builder.agent.CommitProtocol.fingerprint(worldId + "|" + project() + "|" + dimension
                + "|" + permissionRevision + "|" + baocup.builder.util.Json.GSON.toJson(bounds)
                + "|" + baocup.builder.util.Json.GSON.toJson(safeForbiddenZones()));
    }

    public String ownerUuid = "";
    public String ownerName = "";
    public String dimension = "minecraft:overworld";
    public Bounds bounds;
    public boolean hasBounds;
    /** 根区域与任意深度子区域；扁平存储避免巨大工程的递归序列化。 */
    public List<BuildRegion> regions = new ArrayList<>();
    /** 禁建区独立存在，不要求与根选区相交。 */
    public List<ForbiddenZone> forbiddenZones = new ArrayList<>();
    public String activeRegionId = BuildRegion.ROOT_ID;

    public String status = "IDLE";
    public String stage = "待命";
    /** 建造只由外部 Agent（MCP）驱动。 */
    public String linkMode = "external";
    public String userBrief = "";
    public String notes = "";

    public int version;
    public long blocksPlacedTotal;
    public long createdAt = System.currentTimeMillis();
    public long updatedAt = System.currentTimeMillis();

    public List<Instruction> instructions = new ArrayList<>();
    public List<LogLine> logs = new ArrayList<>();
    public List<VersionLine> versions = new ArrayList<>();
    public Map<String, Integer> materials = new LinkedHashMap<>();
    /** 外部 Agent 拍照落盘的照片元数据（PNG 落在 captures/ 目录）。 */
    public List<CaptureLine> captures = new ArrayList<>();

    /** 不参与序列化：仅用于决定是否要把状态推送给客户端 / 落盘。 */
    public transient boolean dirty = true;

    public static final class Instruction {
        public long ts;
        public String mode = "";
        public String text = "";
        public int version;
        public int blocks;

        public Instruction() {
        }

        public Instruction(String mode, String text) {
            this.ts = System.currentTimeMillis();
            this.mode = mode;
            this.text = text;
        }
    }

    public static final class LogLine {
        public long ts;
        public String stage = "";
        public String level = "";
        public String text = "";

        public LogLine() {
        }

        public LogLine(String stage, String level, String text) {
            this.ts = System.currentTimeMillis();
            this.stage = stage;
            this.level = level;
            this.text = text;
        }
    }

    public static final class VersionLine {
        public int version;
        public boolean archived;
        public long ts;
        public String instruction = "";
        public int blocks;
        public String digest = "";
        /** digest 绑定本次差量，archiveHash 单独绑定合并后的整份 gzip 文件。 */
        public String archiveHash = "";

        public VersionLine() {
        }
    }

    public static final class CaptureLine {
        public String id = "";
        public String name = "";
        public String path = "";
        public int width;
        public int height;
        public int blockPixels;
        public int skyPixels;
        public String materials = "";
        public String pose = "";
        public long ts;

        public CaptureLine() {
        }
    }

    public void ensureRegions() {
        linkMode = "external";
        if (regions == null) {
            regions = new ArrayList<>();
        }
        if (forbiddenZones == null) {
            forbiddenZones = new ArrayList<>();
        }
        BuildRegion root = findRegionDirect(BuildRegion.ROOT_ID);
        if (root == null) {
            root = new BuildRegion(BuildRegion.ROOT_ID, "", "根建造区", bounds);
            regions.add(0, root);
        } else if (bounds != null) {
            root.bounds = bounds.toArray();
        }
        if (findRegionDirect(activeRegionId) == null) {
            activeRegionId = BuildRegion.ROOT_ID;
        }
    }

    private BuildRegion findRegionDirect(String id) {
        if (regions == null || id == null) {
            return null;
        }
        for (BuildRegion region : regions) {
            if (region != null && id.equals(region.id)) {
                return region;
            }
        }
        return null;
    }

    public BuildRegion region(String id) {
        ensureRegions();
        return findRegionDirect(id);
    }

    public BuildRegion rootRegion() {
        ensureRegions();
        return findRegionDirect(BuildRegion.ROOT_ID);
    }

    /**
     * 区域嵌套深度：根区=0，一级子区=1，二级子区=2。沿 parentId 链向上数到根，
     * 带环保护。用于「最多套 2 层」校验：深度≥2 的区域不能再当父级。
     */
    public int regionDepth(String id) {
        if (id == null || id.isEmpty() || BuildRegion.ROOT_ID.equals(id)) {
            return 0;
        }
        int depth = 0;
        String cur = id;
        Set<String> seen = new HashSet<>();
        while (cur != null && !cur.isEmpty() && !BuildRegion.ROOT_ID.equals(cur) && seen.add(cur)) {
            BuildRegion r = findRegionDirect(cur);
            if (r == null) {
                break;
            }
            cur = r.parentId;
            depth++;
        }
        return depth;
    }

    public BuildRegion activeRegion() {
        ensureRegions();
        BuildRegion active = findRegionDirect(activeRegionId);
        return active == null ? rootRegion() : active;
    }

    public List<BuildRegion> safeRegions() {
        ensureRegions();
        return regions;
    }

    public List<ForbiddenZone> safeForbiddenZones() {
        if (forbiddenZones == null) {
            forbiddenZones = new ArrayList<>();
        }
        return forbiddenZones;
    }

    public ForbiddenZone forbiddenAt(int x, int y, int z) {
        for (ForbiddenZone zone : safeForbiddenZones()) {
            if (zone != null && zone.contains(x, y, z)) {
                return zone;
            }
        }
        return null;
    }

    public void resetRegions(Bounds rootBounds) {
        permissionRevision++;
        bounds = rootBounds == null ? null : rootBounds.copy();
        hasBounds = bounds != null;
        regions = new ArrayList<>();
        activeRegionId = BuildRegion.ROOT_ID;
        BuildRegion root = new BuildRegion(BuildRegion.ROOT_ID, "", "根建造区", bounds);
        root.status = BuildRegion.PLANNED;
        regions.add(root);
        touch();
    }

    public void touch() {
        updatedAt = System.currentTimeMillis();
        dirty = true;
    }

    /** 过程输出全量保留：提交批次、拍照报告、拒绝原因都不按字符数或条数淘汰。 */
    public void addLog(String stage, String level, String text) {
        logs.add(new LogLine(stage, level, text));
        this.stage = stage;
        dirty = true;
    }

    public void addInstruction(String mode, String text) {
        instructions.add(new Instruction(mode, text));
        dirty = true;
    }

    public String digestText() {
        StringBuilder sb = new StringBuilder();
        sb.append("版本 v").append(version).append("，已放置 ").append(blocksPlacedTotal).append(" 方块");
        for (Map.Entry<String, Integer> e : materials.entrySet()) {
            sb.append("，").append(e.getKey()).append("×").append(e.getValue());
        }
        return sb.toString();
    }
}
