package baocup.builder.agent;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import baocup.builder.util.Bounds;

/**
 * 选区认领板：多 Agent 并行建造的空间仲裁与排队中枢。
 *
 * <p>规则：
 * <ul>
 *   <li>同一维度内 ACTIVE 认领的包围盒互不相交 —— 这是「两个 Agent 不会写同一格」的硬保证；</li>
 *   <li>空间被占时可选择排队（{@code wait=true}）：进入 WAITING，按先到先得晋升；</li>
 *   <li>认领带租约，到期自动释放并晋升排队者，崩掉的 Agent 不会永久霸占空间；</li>
 *   <li>注册代理数受配置限制，按任务维护认领。</li>
 * </ul>
 *
 * <p>本类只做记账与仲裁，不碰 Minecraft 类，也不做线程同步：
 * 全部调用都发生在服务端主线程（查询回包与 tick）。
 */
public final class ClaimBoard {
    /** 认领结果：成功时 claim 非空；被拒时 conflicts 给出占用者。 */
    public static final class Outcome {
        public BuildClaim claim;
        public final List<BuildClaim> conflicts = new ArrayList<>();
        public boolean queued;
        public String error;
    }

    private final Map<String, BuildClaim> claims = new LinkedHashMap<>();
    private final Map<String, String> byTask = new LinkedHashMap<>();

    public int size() {
        return claims.size();
    }

    public BuildClaim get(String claimId) {
        return claimId == null ? null : claims.get(claimId);
    }

    public BuildClaim byTask(String taskId) {
        String id = taskId == null ? null : byTask.get(taskId);
        return id == null ? null : claims.get(id);
    }

    public List<BuildClaim> all() {
        return new ArrayList<>(claims.values());
    }

    public List<BuildClaim> active() {
        List<BuildClaim> out = new ArrayList<>();
        for (BuildClaim claim : claims.values()) {
            if (claim.active()) {
                out.add(claim);
            }
        }
        return out;
    }

    /** 某块空间当前被哪些 ACTIVE 认领占用；excludeClaimId 用于排除自己的认领。 */
    public List<BuildClaim> conflictsFor(String dimension, Bounds bounds, String excludeClaimId) {
        List<BuildClaim> out = new ArrayList<>();
        if (bounds == null) {
            return out;
        }
        for (BuildClaim claim : claims.values()) {
            if (!claim.active() || claim.bounds == null) {
                continue;
            }
            if (excludeClaimId != null && excludeClaimId.equals(claim.id)) {
                continue;
            }
            if (claim.dimension != null && claim.dimension.equals(dimension)
                    && claim.bounds.intersects(bounds)) {
                out.add(claim);
            }
        }
        return out;
    }

    /**
     * 申请认领。空间空闲直接 ACTIVE；被占且 wait=true 则排队；否则拒绝并回报占用者。
     * 同范围续租。换区失败保留旧认领，成功后立即晋升原范围的排队者。
     */
    public Outcome claim(String agentId, String agentName, String taskId, String dimension,
                         Bounds bounds, long ttlMillis, boolean wait, long now) {
        Outcome outcome = new Outcome();
        if (agentId == null || agentId.isBlank() || taskId == null || taskId.isBlank()) {
            outcome.error = "认领需要 agentId 与 taskId";
            return outcome;
        }
        if (bounds == null) {
            outcome.error = "认领需要 bounds [x1,y1,z1,x2,y2,z2]";
            return outcome;
        }
        BuildClaim previous = byTask(taskId);
        if (previous != null && previous.agentId.equals(agentId) && previous.dimension.equals(dimension)
                && java.util.Arrays.equals(previous.bounds.toArray(), bounds.toArray()) && !previous.expired(now)) {
            outcome.claim = renew(previous.id, taskId, ttlMillis, now);
            outcome.queued = !previous.active();
            return outcome;
        }
        List<BuildClaim> conflicts = conflictsFor(dimension, bounds, previous == null ? null : previous.id);
        outcome.conflicts.addAll(conflicts);
        BuildClaim claim = new BuildClaim();
        claim.id = "clm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        claim.agentId = agentId;
        claim.agentName = agentName == null ? "" : agentName;
        claim.taskId = taskId;
        claim.dimension = dimension == null ? "" : dimension;
        claim.bounds = bounds.copy();
        claim.createdAt = now;
        claim.renewedAt = now;
        claim.expiresAt = ttlMillis > 0 ? now + ttlMillis : 0;
        if (conflicts.isEmpty()) {
            claim.state = BuildClaim.ACTIVE;
        } else if (wait) {
            claim.state = BuildClaim.WAITING;
            outcome.queued = true;
        } else {
            outcome.error = "空间已被 " + conflicts.size() + " 个认领占用；"
                    + "可传 wait=true 排队，或改用不重叠的 bounds";
            return outcome;
        }
        if (previous != null) remove(previous.id);
        claims.put(claim.id, claim);
        byTask.put(taskId, claim.id);
        if (previous != null) promote(now);
        outcome.claim = claim;
        return outcome;
    }

    /** 续租；排队中的认领同样续租，避免排队期间被判死。 */
    public BuildClaim renew(String claimId, String taskId, long ttlMillis, long now) {
        BuildClaim claim = claimId == null || claimId.isBlank() ? byTask(taskId) : get(claimId);
        if (claim == null || !claim.taskId.equals(taskId) || claim.expired(now)) return null;
        claim.renewedAt = now;
        claim.expiresAt = ttlMillis > 0 ? now + ttlMillis : 0;
        return claim;
    }

    /** 释放一条认领，并立即尝试晋升排队者。 */
    public BuildClaim release(String claimId, String taskId, String reason, long now) {
        return release(claimId, taskId, reason, now, null);
    }

    /** 同上，promotedOut 非空时回填本次被晋升的排队者，便于回执告知。 */
    public BuildClaim release(String claimId, String taskId, String reason, long now,
                              List<BuildClaim> promotedOut) {
        BuildClaim claim = claimId == null || claimId.isBlank() ? byTask(taskId) : get(claimId);
        if (claim == null || !claim.taskId.equals(taskId)) return null;
        claim.releasedReason = reason == null ? "released" : reason;
        remove(claim.id);
        List<BuildClaim> promoted = promote(now);
        if (promotedOut != null) {
            promotedOut.addAll(promoted);
        }
        return claim;
    }

    /** 释放某个 Agent 的全部认领（注销 / 掉线）。 */
    public List<BuildClaim> releaseAgent(String agentId, String reason, long now) {
        List<BuildClaim> released = new ArrayList<>();
        if (agentId == null || agentId.isBlank()) {
            return released;
        }
        Iterator<BuildClaim> iterator = claims.values().iterator();
        while (iterator.hasNext()) {
            BuildClaim claim = iterator.next();
            if (agentId.equals(claim.agentId)) {
                claim.releasedReason = reason == null ? "agent_left" : reason;
                byTask.remove(claim.taskId);
                iterator.remove();
                released.add(claim);
            }
        }
        if (!released.isEmpty()) {
            promote(now);
        }
        return released;
    }

    /** 租约到期的认领自动释放，腾出的空间立刻给排队者。 */
    public List<BuildClaim> expire(long now) {
        return expire(now, task -> false);
    }

    public List<BuildClaim> expire(long now, java.util.function.Predicate<String> reserved) {
        List<BuildClaim> expired = new ArrayList<>();
        Iterator<BuildClaim> iterator = claims.values().iterator();
        while (iterator.hasNext()) {
            BuildClaim claim = iterator.next();
            if (claim.expired(now) && !reserved.test(claim.taskId)) {
                claim.releasedReason = "lease_expired";
                byTask.remove(claim.taskId);
                iterator.remove();
                expired.add(claim);
            }
        }
        if (!expired.isEmpty()) {
            promote(now);
        }
        return expired;
    }

    /** 先到先得：按入队顺序把不再冲突的 WAITING 晋升为 ACTIVE。 */
    public List<BuildClaim> promote(long now) {
        List<BuildClaim> promoted = new ArrayList<>();
        for (BuildClaim claim : claims.values()) {
            if (claim.active() || claim.expired(now) || claim.bounds == null) {
                continue;
            }
            if (conflictsFor(claim.dimension, claim.bounds, claim.id).isEmpty()) {
                claim.state = BuildClaim.ACTIVE;
                claim.renewedAt = now;
                promoted.add(claim);
            }
        }
        return promoted;
    }

    /** 排队位次（1 起）；ACTIVE 返回 0。 */
    public int queuePosition(BuildClaim claim) {
        if (claim == null || claim.active()) {
            return 0;
        }
        int position = 0;
        for (BuildClaim other : claims.values()) {
            if (!other.active()) {
                position++;
            }
            if (other.id.equals(claim.id)) {
                return position;
            }
        }
        return position;
    }

    void restoreId(BuildClaim claim, String id) {
        if (claim.id.equals(id)) return;
        if (claims.containsKey(id)) throw new IllegalStateException("原租约仍被占用");
        remove(claim.id);
        claim.id = id;
        claims.put(id, claim);
        byTask.put(claim.taskId, id);
    }

    private void remove(String claimId) {
        BuildClaim claim = claims.remove(claimId);
        if (claim != null) {
            byTask.remove(claim.taskId);
        }
    }

    public void clear() {
        claims.clear();
        byTask.clear();
    }
}
