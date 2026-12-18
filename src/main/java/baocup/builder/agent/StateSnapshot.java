package baocup.builder.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import baocup.builder.memory.BuildMemory;
import baocup.builder.util.Json;

/**
 * 给 GUI 显示用的状态快照（服务端生成，客户端 Gson 直接反序列化）。
 *
 * 只包含外部 Agent 链路真实产生的数据：选区 / 区域树 / 版本 / 提交统计 / 照片元数据 / 日志。
 * logOffset 只用于协议包超过 Minecraft 物理上限时按「整条」跳过最旧日志，
 * 任何单条文本都不会被裁剪，服务端磁盘记忆始终保存全量。
 */
public final class StateSnapshot {
    private StateSnapshot() {
    }

    public static JsonObject of(BuildMemory m) {
        return of(m, 0);
    }

    public static JsonObject of(BuildMemory m, int logOffset) {
        JsonObject o = new JsonObject();
        o.addProperty("taskId", m.taskId);
        o.addProperty("worldId", m.worldId);
        o.addProperty("projectId", m.project());
        o.addProperty("permissionVersion", m.permissionVersion());
        o.addProperty("archiveEnabled", baocup.builder.BuilderConfig.SAVE_PLACEMENTS.getAsBoolean());
        o.addProperty("pendingCapacity", baocup.builder.BuilderConfig.maxPendingSubmitBlocks());
        if (m.progress != null) o.add("commit", m.progress);
        else if (m.receipts.containsKey(m.lastCommitId)) o.add("commit", m.receipts.get(m.lastCommitId).result());
        o.addProperty("owner", m.ownerName);
        o.addProperty("dimension", m.dimension);
        o.addProperty("hasBounds", m.hasBounds);
        JsonArray bounds = new JsonArray();
        if (m.bounds != null) {
            for (int v : m.bounds.toArray()) {
                bounds.add(v);
            }
        } else {
            for (int i = 0; i < 6; i++) {
                bounds.add(0);
            }
        }
        o.add("bounds", bounds);
        m.ensureRegions();
        o.addProperty("activeRegionId", m.activeRegionId);
        o.add("activeBounds", Json.GSON.toJsonTree(m.activeRegion().bounds == null
                ? new int[0] : m.activeRegion().bounds));
        o.add("regions", Json.GSON.toJsonTree(m.safeRegions()));
        o.add("forbiddenZones", Json.GSON.toJsonTree(m.safeForbiddenZones()));
        o.addProperty("status", m.status);
        o.addProperty("stage", m.stage);
        o.addProperty("mode", m.linkMode);
        o.addProperty("userBrief", m.userBrief);
        o.addProperty("version", m.version);
        o.addProperty("blocksPlacedTotal", m.blocksPlacedTotal);
        o.addProperty("hasBuilt", m.version > 0);
        o.addProperty("digest", m.digestText());
        o.add("materials", Json.intMap(m.materials));

        // 照片元数据：独立虚拟相机渲染并落盘的 PNG，路径可直接读取
        JsonArray captures = new JsonArray();
        for (BuildMemory.CaptureLine capture : m.captures) {
            JsonObject item = new JsonObject();
            item.addProperty("id", capture.id);
            item.addProperty("name", capture.name);
            item.addProperty("path", capture.path);
            item.addProperty("width", capture.width);
            item.addProperty("height", capture.height);
            item.addProperty("blockPixels", capture.blockPixels);
            item.addProperty("skyPixels", capture.skyPixels);
            item.addProperty("materials", capture.materials);
            item.addProperty("pose", capture.pose);
            item.addProperty("ts", capture.ts);
            captures.add(item);
        }
        o.add("captures", captures);

        JsonArray logs = new JsonArray();
        int logStart = Math.min(Math.max(0, logOffset), m.logs.size());
        for (int i = logStart; i < m.logs.size(); i++) {
            BuildMemory.LogLine line = m.logs.get(i);
            JsonObject item = new JsonObject();
            item.addProperty("ts", line.ts);
            item.addProperty("stage", line.stage);
            item.addProperty("level", line.level);
            item.addProperty("text", line.text);
            logs.add(item);
        }
        o.add("logs", logs);

        JsonArray versions = new JsonArray();
        for (BuildMemory.VersionLine line : m.versions.subList(Math.max(0,m.versions.size()-50),m.versions.size())) {
            JsonObject item = new JsonObject();
            item.addProperty("version", line.version);
            item.addProperty("ts", line.ts);
            item.addProperty("instruction", line.instruction);
            item.addProperty("blocks", line.blocks);
            item.addProperty("digest", line.digest);
            versions.add(item);
        }
        o.add("versions", versions);
        return o;
    }
}
