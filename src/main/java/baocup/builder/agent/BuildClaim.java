package baocup.builder.agent;

import com.google.gson.JsonObject;

import baocup.builder.util.Bounds;

/**
 * 一个 Agent 对一块建造空间的认领记录。
 *
 * <p>认领是多 Agent 并行的空间隔离单位：同一维度内 ACTIVE 认领之间不允许包围盒相交，
 * 因此两个 Agent 不可能同时往同一格方块写入。认领带租约（{@link #expiresAt}），
 * Agent 必须周期性 renew_claim 续租；进程崩了租约到期自动释放，空间不会永久被占。
 *
 * <p>全部 public 字段，便于 Gson 直接序列化进 list_claims 回执。
 */
public final class BuildClaim {
    public static final String ACTIVE = "ACTIVE";
    public static final String WAITING = "WAITING";

    public String id = "";
    public String agentId = "";
    public String agentName = "";
    /** 认领绑定的建造任务；一个任务最多一条认领。 */
    public String taskId = "";
    public String dimension = "";
    public Bounds bounds;
    public String state = WAITING;
    public long createdAt;
    public long renewedAt;
    public long expiresAt;
    /** 认领被释放的原因（主动释放 / 租约过期 / Agent 注销），仅用于日志与回执。 */
    public String releasedReason = "";

    public boolean active() {
        return ACTIVE.equals(state);
    }

    public boolean expired(long now) {
        return expiresAt > 0 && now >= expiresAt;
    }

    /** 是否与其它认领争夺同一块空间：只有同维度的包围盒相交才算冲突。 */
    public boolean conflictsWith(BuildClaim other) {
        return other != null && !other.id.equals(id)
                && dimension != null && dimension.equals(other.dimension)
                && bounds != null && bounds.intersects(other.bounds);
    }

    public JsonObject toJson(long now) {
        JsonObject out = new JsonObject();
        out.addProperty("claimId", id);
        out.addProperty("agentId", agentId);
        out.addProperty("agentName", agentName);
        out.addProperty("taskId", taskId);
        out.addProperty("dimension", dimension);
        out.addProperty("state", state);
        if (bounds != null) {
            out.add("bounds", baocup.builder.util.Json.GSON.toJsonTree(bounds.toArray()));
        }
        out.addProperty("createdAt", createdAt);
        out.addProperty("renewedAt", renewedAt);
        out.addProperty("expiresAt", expiresAt);
        out.addProperty("leaseSecondsLeft", expiresAt <= 0 ? 0 : Math.max(0, (expiresAt - now) / 1000));
        return out;
    }
}
