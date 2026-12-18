package baocup.builder.client;

import baocup.builder.agent.*;
import baocup.builder.memory.BuildMemory;
import baocup.builder.net.ModPackets.C2SCommit;
import baocup.builder.util.Json;
import com.google.gson.JsonObject;
import net.minecraft.server.level.ServerLevel;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

/** 用真实的 Draft、VoxelWorld 和 ToolExecutor 替代图形客户端的调度与界面。 */
public final class RunnerClient {
    private VoxelWorld local;
    private Draft draft;
    private String area = "";

    public JsonObject call(BuildMemory memory, String name, JsonObject args, String claim, ServerLevel level,
                           Path captures, Consumer<C2SCommit> send) {
        ClientState state = Json.GSON.fromJson(StateSnapshot.of(memory), ClientState.class);
        if (!area.equals(state.activeRegionId)) {
            if (draft != null && draft.dirty(local)) throw new AssertionError("切区丢弃草稿");
            area = state.activeRegionId;
            local = new VoxelWorld(state.activeBounds());
            draft = new Draft(state.version);
        }
        JsonObject out = new JsonObject();
        switch(name) {
            case "get_context" -> {
                out.addProperty("held", false);
                out.addProperty("worldId", state.worldId);
                out.addProperty("taskId", state.taskId);
                out.addProperty("projectId", state.projectId);
                out.addProperty("permissionVersion", state.permissionVersion);
                out.addProperty("dimension", state.dimension);
                out.addProperty("archiveEnabled", state.archiveEnabled);
                out.addProperty("version", state.version);
                out.addProperty("pendingCapacity", state.pendingCapacity);
                out.addProperty("activeRegionId", area);
                out.add("bounds", Json.GSON.toJsonTree(state.activeBounds));
                out.add("rootBounds", Json.GSON.toJsonTree(state.bounds));
                out.addProperty("revision", local.revision());
                out.addProperty("pendingChanges", draft.dirty(local));
                if (draft.pending != null) out.addProperty("commitId", draft.pending.header().commitId());
            }
            case "place_blocks", "resume" -> {
                var tool = new ToolExecutor(state.taskId, state.activeBounds(), local, null, state.version);
                var result = tool.execute(new ToolExecutor.ToolCall("test", "place_blocks", args.toString()));
                if (name.equals("resume")) draft.baseline(local.snapshot(), local.revision(), state.version);
                return Json.GSON.fromJson(result.result, JsonObject.class);
            }
            case "export_draft" -> {
                var delta = Draft.diff(draft.baseline, local.snapshot());
                out.addProperty("regionId", area);
                out.addProperty("total", delta.size());
                out.addProperty("hasMore", false);
                out.addProperty("revision", local.revision());
                out.add("blocks", Json.GSON.toJsonTree(delta));
            }
            case "validate_build" -> {
                var snapshot = local.snapshot();
                var anchors = StructureCheck.anchors(snapshot, StructureCheck.live(level));
                var context = new DraftValidation(state.taskId,area,state.activeBounds(),
                        state.safeForbiddenZones().stream().map(ClientState.ForbiddenItem::bounds).toList(),
                        List.of(),local.revision(),state.version,state.permissionVersion,Draft.diff(draft.baseline, snapshot).size());
                out = context.evaluate(args, snapshot, anchors);
            }
            case "capture" -> {
                var scan = new TerrainCapture(level, state.rootBounds(), 150000);
                scan.project(args.getAsJsonObject("index"));
                while (!scan.advance(Long.MAX_VALUE)) {}
                var tool = new ToolExecutor(state.taskId, state.activeBounds(), local,
                        captures.resolve(state.activeRegionId), state.version);
                var result = tool.captureWithTerrain(args, scan.blocks, scan.box, scan.unloaded());
                out = Json.GSON.fromJson(result.result, JsonObject.class);
                scan.describe(out);
                out.addProperty("revision",local.revision());
                out.addProperty("baseVersion",state.version);
            }
            case "check_access" -> {
                var check = new Walkability(level, state.rootBounds(), local.snapshot(), args);
                while (!check.advance(Long.MAX_VALUE)) {}
                out = check.report();
                out.addProperty("source", "draft");
                out.addProperty("revision", local.revision());
            }
            case "submit_build" -> {
                if (args.get("expectedRevision").getAsLong() != local.revision()
                        || args.get("expectedVersion").getAsInt() != state.version) throw new AssertionError("版本不符");
                var pending = draft.freeze(state,claim,local.revision(),Json.str(args,"summary",""),local.snapshot(),
                        Json.str(args,"expectedWorldHash",""),Json.str(args,"commitId",""),Json.str(args,"expectedDeltaHash",""));
                var h = pending.header();
                for (var batch : pending.batches()) send.accept(new C2SCommit(h.taskId(), h.commitId(),
                        Json.GSON.toJson(h), Json.GSON.toJson(batch)));
                out.addProperty("taskId", h.taskId());
                out.addProperty("regionId", h.regionId());
                out.addProperty("commitId", h.commitId());
                out.addProperty("baseVersion", h.baseVersion());
                out.addProperty("revision", h.revision());
                out.addProperty("submitted", h.total());
                out.addProperty("deltaHash", h.deltaHash());
                out.addProperty("phase", "RECEIVING");
            }
            default -> throw new AssertionError("未知本地工具 " + name);
        }
        return out;
    }

    public void acknowledge(JsonObject result) { draft.acknowledge(result); }
}
