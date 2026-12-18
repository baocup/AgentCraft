package baocup.builder.client;

import baocup.builder.util.Bounds;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 服务端状态快照的客户端镜像，字段与 StateSnapshot 一一对应。 */
public final class ClientState {
    public String taskId = "";
    public String worldId = "";
    public String projectId = "";
    public String permissionVersion = "";
    public boolean archiveEnabled;
    public int pendingCapacity;
    public com.google.gson.JsonObject commit;
    public String owner = "";
    public String dimension = "";
    public String status = "IDLE";
    public String stage = "待命";
    /** 仅支持 external = 外部 Agent（MCP）。 */
    public String mode = "external";
    public String userBrief = "";
    public String digest = "";
    public int[] bounds = new int[6];
    public int[] activeBounds = new int[6];
    public String activeRegionId = "root";
    public boolean hasBounds;
    public List<RegionItem> regions = new ArrayList<>();
    public List<ForbiddenItem> forbiddenZones = new ArrayList<>();
    public boolean hasBuilt;
    public int version;
    public long blocksPlacedTotal;

    /** 外部 Agent 拍照落盘的 PNG 元数据。 */
    public List<CaptureItem> captures = new ArrayList<>();

    public static final class RegionItem {
        public String id = "root";
        public String parentId = "";
        public String name = "根建造区";
        public String description = "";
        public String status = "PLANNED";
        public int progress;
        public long blocksPlaced;
        public long subtreeBlocks = -1;
        public int confirmedVersion;
        public int[] bounds;
        public long createdAt;
        public long updatedAt;

        public Bounds bounds() {
            return Bounds.fromArray(bounds);
        }
    }

    public static final class ForbiddenItem {
        public String id = "";
        public String name = "禁建区";
        public String description = "";
        public int[] bounds;
        public long createdAt;

        public Bounds bounds() {
            return Bounds.fromArray(bounds);
        }
    }

    public static final class CaptureItem {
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
    }

    public List<LogItem> logs = new ArrayList<>();
    public List<VersionItem> versions = new ArrayList<>();
    public Map<String, Integer> materials = new LinkedHashMap<>();

    public static final class LogItem {
        public long ts;
        public String stage = "";
        public String level = "";
        public String text = "";
    }

    public static final class VersionItem {
        public int version;
        public long ts;
        public String instruction = "";
        public int blocks;
        public String digest = "";
    }

    public Bounds rootBounds() {
        return hasBounds ? Bounds.fromArray(bounds) : null;
    }

    public Bounds activeBounds() {
        if (!hasBounds) {
            return null;
        }
        Bounds active = activeBounds == null || activeBounds.length != 6 ? null : Bounds.fromArray(activeBounds);
        return active == null ? rootBounds() : active;
    }

    public RegionItem activeRegion() {
        for (RegionItem region : safeRegions()) {
            if (region.id.equals(activeRegionId)) {
                return region;
            }
        }
        return null;
    }

    public List<RegionItem> safeRegions() {
        return regions == null ? new ArrayList<>() : regions;
    }

    public List<ForbiddenItem> safeForbiddenZones() {
        return forbiddenZones == null ? new ArrayList<>() : forbiddenZones;
    }

    public String safe(String value) {
        return value == null ? "" : value;
    }

    public List<LogItem> safeLogs() {
        return logs == null ? new ArrayList<>() : logs;
    }

    public List<VersionItem> safeVersions() {
        return versions == null ? new ArrayList<>() : versions;
    }

    public Map<String, Integer> safeMaterials() {
        return materials == null ? new LinkedHashMap<>() : materials;
    }

    public List<CaptureItem> safeCaptures() {
        return captures == null ? new ArrayList<>() : captures;
    }
}
