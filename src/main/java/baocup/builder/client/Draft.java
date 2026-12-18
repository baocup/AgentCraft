package baocup.builder.client;

import baocup.builder.agent.CommitProtocol;
import baocup.builder.agent.CommitProtocol.*;
import baocup.builder.agent.VoxelWorld;
import baocup.builder.agent.VoxelWorld.Voxel;
import baocup.builder.util.Json;
import com.google.gson.JsonObject;

import java.util.*;

/** 已确认基线与在途快照分开持有。所有确认只作用于匹配的任务、事务、版本和差量。 */
final class Draft {
    record Pending(Header header, List<Batch> batches, Map<Long, Voxel> snapshot) {
        Pending {
            batches = List.copyOf(batches);
            snapshot = Map.copyOf(snapshot);
        }
    }

    volatile Map<Long, Voxel> baseline = Map.of();
    volatile Pending pending;
    volatile int version;
    int confirmed;
    long confirmedRevision;
    volatile boolean frozen;

    Draft(int version) { this.version = version; }

    synchronized void baseline(Map<Long, Voxel> current, long revision, int version) {
        this.version = version;
        this.baseline = Map.copyOf(current);
        this.confirmedRevision = revision;
        this.pending = null;
    }

    static List<Voxel> diff(Map<Long, Voxel> previous, Map<Long, Voxel> current) {
        List<Voxel> changes = new ArrayList<>();
        for (var entry : current.entrySet()) {
            var old = previous.get(entry.getKey());
            if (old == null || !old.fullState().equals(entry.getValue().fullState())) changes.add(entry.getValue());
        }
        for (var entry : previous.entrySet()) {
            Voxel old = entry.getValue();
            if (!current.containsKey(entry.getKey()) && !VoxelWorld.isAir(old)) {
                changes.add(new Voxel(old.x(), old.y(), old.z(), "minecraft:air", ""));
            }
        }
        changes.sort(Comparator.comparingInt(Voxel::y).thenComparingInt(Voxel::x).thenComparingInt(Voxel::z));
        return changes;
    }

    synchronized boolean dirty(VoxelWorld world) {
        if (pending != null) return true;
        if (confirmedRevision == world.revision() && baseline.size() == world.size()) return false;
        if (!diff(baseline, world.snapshot()).isEmpty()) return true;
        confirmedRevision = world.revision();
        return false;
    }

    Pending freeze(ClientState state, String claim, long revision, String summary, Map<Long, Voxel> snapshot) {
        return freeze(state, claim, revision, summary, snapshot, "");
    }

    synchronized Pending freeze(ClientState state, String claim, long revision, String summary,
                                Map<Long, Voxel> snapshot, String expectedHash) {
        return freeze(state, claim, revision, summary, snapshot, expectedHash, UUID.randomUUID().toString(), "");
    }

    synchronized Pending freeze(ClientState state, String claim, long revision, String summary,
                                Map<Long, Voxel> snapshot, String expectedHash, String commitId, String expectedDelta) {
        if (pending != null || frozen || version != state.version) throw new IllegalStateException("版本或草稿尚未确认");
        var entries = diff(baseline, snapshot).stream()
                .map(v -> new Entry(v.x(), v.y(), v.z(), v.fullState())).toList();
        if (entries.isEmpty()) {
            confirmedRevision = revision;
            return null;
        }
        String deltaHash = CommitProtocol.hash(entries);
        if (!expectedDelta.isEmpty() && !expectedDelta.equals(deltaHash)) {
            throw new IllegalStateException("草稿差量与提交前核对的指纹不一致");
        }
        List<Batch> batches = CommitProtocol.split(entries);
        var header = new Header(commitId, state.taskId, state.projectId, state.worldId,
                state.dimension, state.activeRegionId, state.permissionVersion, claim, version,
                revision, batches.size(), entries.size(), deltaHash, summary, expectedHash);
        pending = new Pending(header, batches, snapshot);
        return pending;
    }

    synchronized boolean acknowledge(JsonObject result) {
        if (pending == null) return false;
        Header h = pending.header();
        if (!h.commitId().equals(Json.str(result, "commitId", ""))
                || !h.taskId().equals(Json.str(result, "taskId", ""))) return false;
        String phase = Json.str(result, "phase", "UNKNOWN");
        // 未能解析提交头的拒收只能回传传输层标识。其余终态必须绑定整笔差量，重用 UUID 也不能误确认。
        boolean rejected = "REJECTED".equals(phase);
        boolean early = rejected && !result.has("baseVersion") && !result.has("revision")
                && !result.has("regionId") && !result.has("deltaHash") && !result.has("total")
                && Set.of("INVALID_PACKET", "PERMISSION_DENIED").contains(Json.str(result, "code", ""));
        if (!early && (!h.regionId().equals(Json.str(result, "regionId", ""))
                || Json.lng(result, "revision", -1) != h.revision()
                || Json.integer(result, "baseVersion", -1) != h.baseVersion()
                || Json.integer(result, "total", -1) != h.total()
                || !h.deltaHash().equals(Json.str(result, "deltaHash", "")))) return false;
        if (result.has("projectId") && !h.projectId().equals(Json.str(result, "projectId", ""))) return false;
        if (rejected) {
            if (Json.bool(result, "done", false) || Json.integer(result, "accepted", -1) != 0
                    || Json.bool(result, "writing", !early) || Json.bool(result, "journalPending", false)
                    || Json.integer(result, "pendingWrites", early ? 0 : -1) != 0
                    || Json.integer(result, "written", early ? 0 : -1) != 0) return false;
            pending = null;
            return true;
        }
        if (Json.bool(result, "closed", false)) {
            if (!Set.of("PARTIAL", "UNKNOWN").contains(phase) || Json.bool(result, "journalPending", true)) return false;
            frozen = true;
            pending = null;
            return true;
        }
        String archive = Json.str(result, "archive", "");
        boolean archived = "ARCHIVED".equals(phase) && "CONFIRMED".equals(archive) && Json.bool(result, "durable", false);
        boolean disabled = "APPLIED".equals(phase) && "DISABLED".equals(archive) && !Json.bool(result, "durable", true);
        if ((!archived && !disabled) || !Json.bool(result, "done", false) || Json.bool(result, "writing", true)
                || Json.bool(result, "journalPending", true) || result.has("missingBatches")
                || Json.integer(result, "pendingWrites", -1) != 0 || result.has("error")
                || Json.bool(result, "isError", false) || !Json.bool(result, "ok", true)
                || Json.integer(result, "version", -1) != h.baseVersion() + 1
                || Json.integer(result, "accepted", -1) != h.total()
                || Json.integer(result, "written", -1) != h.total()
                || Json.integer(result, "verified", -1) != h.total()) return false;
        baseline(pending.snapshot(), h.revision(), h.baseVersion() + 1);
        confirmed++;
        return true;
    }
}
