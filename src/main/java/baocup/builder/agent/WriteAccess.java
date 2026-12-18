package baocup.builder.agent;

import baocup.builder.memory.BuildMemory;
import baocup.builder.memory.BuildRegion;
import baocup.builder.util.Bounds;

import java.util.Arrays;

/** 收包和每批世界写入前均从源项目重新核对。 */
public final class WriteAccess {
    private WriteAccess() {}

    public static String check(BuildMemory task, BuildMemory source, CommitProtocol.Header h, int[] original,
                               BuildClaim claim, long now) {
        if (source == null || !task.project().equals(source.taskId) || !h.taskId().equals(task.taskId)
                || !task.project().equals(h.projectId()) || !source.worldId.equals(h.worldId())
                || !task.worldId.equals(h.worldId()) || task.version != h.baseVersion()) return "STALE";
        if (!source.dimension.equals(h.dimension()) || !task.dimension.equals(h.dimension())) return "WRONG_DIMENSION";
        BuildRegion region = task.region(h.regionId());
        Bounds box = region == null ? null : region.bounds();
        if (box == null || task.bounds == null || source.bounds == null || !source.bounds.contains(box)
                || !task.bounds.contains(box) || !Arrays.equals(box.toArray(), original)) return "BOUNDS_CHANGED";
        if (!h.permissionVersion().equals(source.permissionVersion())
                || !h.permissionVersion().equals(task.permissionVersion())) return "PERMISSION_CHANGED";
        if (task != source || !task.registeredAgent.isBlank() || task.taskId.startsWith("agent-") || !h.claimId().isBlank() || claim != null) {
            if (claim == null || claim.expired(now) || !claim.active() || !claim.id.equals(h.claimId())
                    || !claim.taskId.equals(task.taskId) || !claim.dimension.equals(h.dimension())
                    || !task.registeredAgent.isBlank() && !task.registeredAgent.equals(claim.agentId)) return "LEASE_EXPIRED";
            if (BuildRegion.ROOT_ID.equals(region.id) || claim.bounds == null || !claim.bounds.contains(box)) {
                return "OUTSIDE_CLAIM";
            }
        }
        return null;
    }
}
