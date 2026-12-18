package baocup.builder.agent;

import baocup.builder.agent.CommitProtocol.*;
import baocup.builder.memory.*;
import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import com.google.gson.JsonObject;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

/** 服务端主线程驱动的事务状态机。网络接收、世界访问和归档各有明确的确认边界。 */
public final class CommitCoordinator {
    public interface World {
        /** 区块未加载返回 null，空气返回完整状态。 */
        String read(Entry position);
        String target(String state);
        void write(Entry entry);
        default boolean protectedBlock(Entry position) { return false; }
        default boolean hasConnections(Entry entry) { return false; }
        default String connected(Entry entry) { return target(entry.state()); }
        default boolean sameExceptConnections(Entry entry, String current) { return false; }
    }

    public interface Environment {
        String denied(BuildMemory task, BuildJournal.Open open);
        World world(String dimension);
        void notify(String player, JsonObject status);
    }

    private record Archive(String hash, Map<String,Long> counts) {}

    private static final class Job {
        final BuildJournal.Open open;
        final Header header;
        final Manifest manifest;
        final BuildJournal journal;
        final List<Entry> before = new ArrayList<>();
        List<Entry> entries;
        final Map<String,String> normalized = new HashMap<>();
        final List<Integer> connections = new ArrayList<>();
        final Map<Long,String> adjusted = new HashMap<>();
        int resolved;
        Entry blocked;
        final List<CompletableFuture<Void>> parts = new ArrayList<>();
        CompletableFuture<List<Entry>> accepting;
        CompletableFuture<Boolean> preparing;
        CompletableFuture<List<Placement>> base;
        CompletableFuture<Archive> archiving;

        boolean writingFiles() {
            return base != null && !base.isDone() || preparing != null && !preparing.isDone() || archiving != null && !archiving.isDone()
                    || accepting != null && !accepting.isDone()
                    || !parts.isEmpty() && parts.stream().anyMatch(f -> !f.isDone());
        }
        boolean prepared, recovered, paused;
        String phase = "RECEIVING", reason = "";
        int applied, verified;
        long tickNanos, peakNanos, totalNanos, ticks;
        Job(BuildJournal.Open open, Manifest manifest, BuildJournal journal) {
            this.open = open;
            this.header = open.header();
            this.manifest = manifest;
            this.journal = journal;
        }
        void accept() {
            entries = manifest.verify();
            if (prepared) new BuildJournal.Before(before, CommitProtocol.hash(before)).check(entries);
            phase = "ACCEPTED";
        }
    }

    private final Map<String, BuildMemory> memories;
    private final MemoryStore store;
    private final Environment env;
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final Map<String, String> damaged = new HashMap<>();
    private int turn;
    private final Executor io;

    public CommitCoordinator(Map<String, BuildMemory> memories, MemoryStore store, Environment env) {
        this(memories, store, env, Runnable::run);
    }

    public CommitCoordinator(Map<String, BuildMemory> memories, MemoryStore store, Environment env, Executor io) {
        this.io = io;
        this.memories = memories;
        this.store = store;
        this.env = env;
    }

    public void recover() {
        for (BuildMemory m : memories.values()) {
            for (String id : BuildJournal.pending(store.journalDir(), m.taskId)) {
                try {
                    BuildJournal journal = new BuildJournal(store.journalDir(), m.taskId, id);
                    if (m.receipts.containsKey(id)) {
                        if (!Json.bool(m.receipts.get(id).result(), "closed", false)) cleanup(journal);
                        continue;
                    }
                    if (jobs.containsKey(m.taskId)) throw new IllegalStateException("同任务多份未完成事务");
                    var r = journal.read();
                    Job job = new Job(r.open(), r.manifest(), journal);
                    if (job.header.baseVersion() != m.version || !job.header.worldId().equals(m.worldId)) {
                        throw new IllegalStateException("日志基准版本或世界已变化");
                    }
                    if (job.manifest.complete()) job.accept();
                    if (r.before() != null) {
                        job.before.addAll(r.before().entries());
                        job.prepared = true;
                    }
                    job.recovered = true;
                    jobs.put(m.taskId, job);
                    m.status = "BUILDING";
                    m.progress = snapshot(job);
                } catch (RuntimeException ex) {
                    damaged.put(m.taskId, id);
                    m.status = "UNKNOWN";
                    m.addLog("恢复", "ERROR", "日志不完整或损坏，保留现场 " + id + " " + ex.getMessage());
                }
            }
        }
    }

    public boolean busy(String task) { return jobs.containsKey(task) || damaged.containsKey(task); }
    public String reservedClaim(String task, Bounds box) {
        Job job = jobs.get(task);
        if (job == null || !box.contains(Bounds.fromArray(job.open.bounds()))) return "";
        BuildMemory m = memories.get(task);
        BuildRegion r = m.region(job.header.regionId());
        if (r != null && m.regionDepth(r.id) == 2) r = m.region(r.parentId);
        return r != null && Arrays.equals(box.toArray(), r.bounds) ? job.header.claimId() : "";
    }

    public int remaining(String task) {
        Job job = jobs.get(task);
        return job == null ? 0 : job.header.total() - job.applied;
    }

    /** 离线或租约失效的在途事务仍占有施工范围，禁止转交。 */
    public boolean reserved(String task, String dimension, Bounds bounds) {
        for (Job job : jobs.values()) {
            if (!job.header.taskId().equals(task) && job.header.dimension().equals(dimension)
                    && bounds.intersects(Bounds.fromArray(job.open.bounds()))) return true;
        }
        for (String other : damaged.keySet()) {
            BuildMemory m = memories.get(other);
            if (!task.equals(other) && dimension.equals(m.dimension) && bounds.intersects(m.bounds)) return true;
        }
        return false;
    }

    public static JsonObject failure(String task, String id, String phase, String code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("taskId", task);
        out.addProperty("commitId", id);
        out.addProperty("phase", phase);
        out.addProperty("status", phase);
        out.addProperty("code", code);
        out.addProperty("done", false);
        out.addProperty("durable", false);
        out.addProperty("retryable", "BUSY".equals(code));
        out.addProperty("error", message);
        if ("REJECTED".equals(phase)) out.addProperty("accepted", 0);
        return out;
    }

    public JsonObject status(BuildMemory m, String id) {
        Job job = jobs.get(m.taskId);
        if (id.isBlank()) id = damaged.getOrDefault(m.taskId, job != null ? job.header.commitId() : m.lastCommitId);
        if (damaged.containsKey(m.taskId) && (id.isBlank() || id.equals(damaged.get(m.taskId)))) {
            return failure(m.taskId, damaged.get(m.taskId), "UNKNOWN", "JOURNAL_DAMAGED", "需要检查事务日志");
        }
        if (job != null && job.header.commitId().equals(id)) return snapshot(job);
        BuildMemory.Receipt receipt = m.receipts.get(id);
        if (receipt != null) return receipt.result().deepCopy();
        if (!id.isBlank()) return failure(m.taskId, id, "UNKNOWN", "UNKNOWN_COMMIT", "找不到本次提交的确认记录");
        JsonObject out = new JsonObject();
        out.addProperty("version", m.version);
        out.addProperty("status", m.version > 0 ? "UNVERIFIED" : "IDLE");
        out.addProperty("done", false);
        out.addProperty("durable", false);
        out.addProperty("writing", false);
        out.addProperty("pendingWrites", 0);
        out.addProperty("blocksPlacedTotal", m.blocksPlacedTotal);
        return out;
    }

    private static void timing(Job job, JsonObject out) {
        out.addProperty("tickMicros", job.tickNanos / 1000);
        out.addProperty("peakTickMicros", job.peakNanos / 1000);
        out.addProperty("totalTickMicros", job.totalNanos / 1000);
        out.addProperty("commitTicks", job.ticks);
    }

    private JsonObject snapshot(Job job) {
        Header h = job.header;
        JsonObject out = new JsonObject();
        out.addProperty("taskId", h.taskId());
        out.addProperty("projectId", h.projectId());
        out.addProperty("regionId", h.regionId());
        out.addProperty("commitId", h.commitId());
        out.addProperty("revision", h.revision());
        out.addProperty("baseVersion", h.baseVersion());
        out.addProperty("deltaHash", h.deltaHash());
        out.addProperty("phase", job.phase);
        out.addProperty("version", h.baseVersion());
        out.addProperty("status", job.paused ? job.phase : "BUILDING");
        out.addProperty("done", false);
        out.addProperty("durable", false);
        out.addProperty("worldSaved", "UNKNOWN");
        out.addProperty("archive", job.open.archive() ? "PENDING" : "DISABLED");
        out.addProperty("received", job.manifest.received());
        out.addProperty("accepted", job.entries == null ? 0 : job.entries.size());
        out.addProperty("total", h.total());
        out.addProperty("written", job.applied);
        out.addProperty("verified", job.verified);
        out.addProperty("blocksPlacedTotal", memories.get(h.taskId()).blocksPlacedTotal);
        out.addProperty("pendingWrites", h.total() - job.applied);
        out.addProperty("writing", !job.paused && job.prepared && job.applied < h.total());
        out.addProperty("recoveredFromJournal", job.recovered);
        out.addProperty("journalPending", true);
        timing(job, out);
        if (job.preparing != null) out.addProperty("persisting", "BEFORE");
        else if (job.archiving != null && !job.archiving.isDone()) out.addProperty("persisting", "ARCHIVE");
        else if (job.accepting != null) out.addProperty("persisting", "MANIFEST");
        else if (job.base != null && !job.base.isDone()) out.addProperty("persisting", "BASE");
        if (!job.manifest.complete()) out.add("missingBatches", Json.GSON.toJsonTree(job.manifest.missing()));
        if (job.blocked != null) out.add("position", Json.GSON.toJsonTree(
                new int[]{job.blocked.x(), job.blocked.y(), job.blocked.z()}));
        if (!job.reason.isBlank()) {
            out.addProperty("code", job.reason);
            out.addProperty("error", "事务暂停，请核对权限、世界与日志后处理同一 commitId");
            out.addProperty("next", "inspect_commit");
        }
        return out;
    }

    /** 返回 null 代表收到了中间片。写前日志和整批校验完成后才回 ACCEPTED。 */
    public JsonObject receive(BuildMemory m, String player, Header h, Batch batch, int capacity, boolean archive) {
        return receive(m, player, h, batch, capacity, archive, h.expectedWorldHash());
    }

    JsonObject receive(BuildMemory m, String player, Header h, Batch batch, int capacity, boolean archive,
                       String beforeHash) {
        String task = m.taskId, id = h.commitId();
        BuildMemory.Receipt receipt = m.receipts.get(id);
        if (receipt != null) {
            if (receipt.header().equals(h) && ("REJECTED".equals(Json.str(receipt.result(), "phase", ""))
                    || batch.batchIndex() < receipt.hashes().size()
                    && receipt.hashes().get(batch.batchIndex()).equals(batch.batchHash()))) return receipt.result().deepCopy();
            return failure(task, id, "UNKNOWN", "CONFLICT", "同一标识已有不同清单或分片");
        }
        Job job = jobs.get(task);
        if (damaged.containsKey(task)) return failure(task, id, "UNKNOWN", "JOURNAL_DAMAGED", "任务日志待处理");
        if (job != null && !job.header.commitId().equals(id)) {
            return reject(m, h, "BUSY", "上批事务未结束");
        }
        if (job != null && (!job.header.equals(h) || !player.equals(job.open.player()))) {
            return failure(task, id, "UNKNOWN", "CONFLICT", "提交清单或访问者不一致");
        }
        try {
            if (job == null) {
                BuildRegion region = m.region(h.regionId());
                if (region == null || region.bounds() == null || !task.equals(h.taskId())
                        || h.baseVersion() != m.version) return reject(m, h, "STALE", "区域或基准版本无效");
                if (h.total() > capacity) return reject(m, h, "SPLIT_REQUIRED", "超过空队列容量");
                if (archive && m.version > 0 && !store.confirmed(m, m.version)) {
                    return reject(m, h, "ARCHIVE_GAP", "上版没有归档，不能构造完整新版本");
                }
                var open = new BuildJournal.Open(h, region.bounds().toArray(), player, archive, beforeHash);
                String denied = env.denied(m, open);
                if (denied != null) return reject(m, h, "PERMISSION_DENIED", denied);
                var journal = new BuildJournal(store.journalDir(), task, id);
                journal.open(open);
                job = new Job(open, new Manifest(h), journal);
                jobs.put(task, job);
                m.status = "BUILDING";
                m.stage = "接收提交分片";
            }
            if (job.paused) return snapshot(job);
            if (!job.manifest.add(batch)) return snapshot(job);
            BuildJournal journal = job.journal;
            job.parts.add(CompletableFuture.runAsync(() -> journal.batch(batch), io));
            if (job.manifest.complete()) {
                Manifest complete = job.manifest;
                job.accepting = CompletableFuture.allOf(job.parts.toArray(CompletableFuture[]::new))
                        .thenApplyAsync(ignored -> complete.verify(), io);
                if (job.accepting.isDone()) return acceptSaved(job);
            }
            return null;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            if (job == null) return reject(m, h, "INVALID_ARGUMENT", ex.getMessage());
            if (job.prepared || job.entries != null || job.writingFiles()) {
                return failure(task, id, "UNKNOWN", "CONFLICT", ex.getMessage());
            }
            return abort(job, "INVALID_MANIFEST", ex.getMessage());
        } catch (RuntimeException ex) {
            if (job == null) return failure(task, id, "UNKNOWN", "IO_ERROR", ex.getMessage());
            return pause(job, "IO_ERROR");
        }
    }

    private JsonObject acceptSaved(Job job) {
        try {
            job.entries = job.accepting.join();
        } catch (CompletionException ex) {
            if (ex.getCause() instanceof IllegalArgumentException || ex.getCause() instanceof IllegalStateException) {
                return abort(job, "INVALID_MANIFEST", ex.getCause().getMessage());
            }
            return pause(job, "IO_ERROR");
        } finally {
            job.accepting = null;
            job.parts.clear();
        }
        job.phase = "ACCEPTED";
        BuildMemory m = memories.get(job.header.taskId());
        m.progress = snapshot(job);
        return m.progress.deepCopy();
    }

    private JsonObject reject(BuildMemory m, Header h, String code, String reason) {
        JsonObject out = rejection(m, h, code, reason);
        String previous = m.lastCommitId;
        m.receipts.put(h.commitId(), new BuildMemory.Receipt(h, List.of(), out.deepCopy()));
        if (!busy(m.taskId)) m.lastCommitId = h.commitId();
        try {
            store.save(m);
            return out;
        } catch (RuntimeException failure) {
            m.receipts.remove(h.commitId());
            m.lastCommitId = previous;
            return failure(m.taskId, h.commitId(), "UNKNOWN", "IO_ERROR", "拒收回执未持久化");
        }
    }

    private static JsonObject rejection(BuildMemory m, Header h, String code, String reason) {
        JsonObject out = failure(m.taskId, h.commitId(), "REJECTED", code, reason);
        out.addProperty("projectId", h.projectId());
        out.addProperty("version", m.version);
        out.addProperty("revision", h.revision());
        out.addProperty("baseVersion", h.baseVersion());
        out.addProperty("deltaHash", h.deltaHash());
        out.addProperty("regionId", h.regionId());
        out.addProperty("total", h.total());
        out.addProperty("written", 0);
        out.addProperty("writing", false);
        out.addProperty("pendingWrites", 0);
        out.addProperty("worldSaved", "UNKNOWN");
        if (code.equals("BUSY")) out.addProperty("retryAfterMs", 1000);
        return out;
    }

    private JsonObject abort(Job job, String code, String reason) {
        BuildMemory m = memories.get(job.header.taskId());
        JsonObject out = rejection(m, job.header, code, reason);
        try {
            publish(job, copy(m), out);
            return out;
        } catch (RuntimeException failure) {
            return pause(job, "IO_ERROR");
        }
    }

    private JsonObject pause(Job job, String reason) {
        job.paused = true;
        job.reason = reason;
        job.phase = job.applied > 0 ? "PARTIAL" : "UNKNOWN";
        BuildMemory m = memories.get(job.header.taskId());
        m.status = job.phase;
        m.progress = snapshot(job);
        m.addLog("提交", "ERROR", job.header.commitId() + " " + reason);
        return m.progress.deepCopy();
    }

    public JsonObject resolve(BuildMemory m, String id, String action) {
        Job job = jobs.get(m.taskId);
        if (job == null || !job.header.commitId().equals(id)) return status(m, id);
        if (job.writingFiles()) return snapshot(job);
        if (action.equals("cancel") && !job.prepared && job.applied == 0) {
            return abort(job, "CANCELLED", "未开始写入，已取消");
        }
        if (action.equals("retry") && job.paused && job.reason.equals("IO_ERROR")) {
            // 在持久化失败后只信任重新读取的已校验分片。缺片必须经 resend_missing 补齐。
            try {
                var disk = job.journal.read();
                if (!disk.open().header().equals(job.header) || job.prepared && disk.before() == null) {
                    return pause(job, "IO_ERROR");
                }
                Job restored = new Job(disk.open(), disk.manifest(), job.journal);
                if (disk.manifest().complete()) restored.accept();
                if (disk.before() != null) {
                    restored.before.addAll(disk.before().entries());
                    restored.prepared = true;
                }
                restored.recovered = true;
                jobs.put(m.taskId, restored);
                job = restored;
                m.status = "BUILDING";
            } catch (RuntimeException failure) { return pause(job, "IO_ERROR"); }
        } else if (action.equals("retry") && job.paused) {
            String denied = env.denied(m, job.open);
            if (denied != null) return pause(job, denied);
            job.reason = "";
            job.paused = false;
            job.phase = job.entries == null ? "RECEIVING" : "ACCEPTED";
            job.verified = 0;
            job.applied = 0;
            job.resolved = 0;
            job.connections.clear();
            job.adjusted.clear();
            job.blocked = null;
            job.archiving = null;
            if (!job.prepared) job.before.clear();
            m.status = "BUILDING";
        } else if (action.equals("close_partial") && job.paused && job.prepared
                && !job.reason.equals("IO_ERROR")) {
            // 必须由操作者在核查世界后显式结束。保留原清单与前镜像，不自动回滚或晋升版本。
            JsonObject out = snapshot(job);
            out.addProperty("closed", true);
            out.addProperty("journalPending", false);
            try {
                publish(job, copy(m), out);
                return out;
            } catch (RuntimeException ex) { return pause(job, "IO_ERROR"); }
        }
        m.progress = snapshot(job);
        return m.progress.deepCopy();
    }

    public void tick(int global, int perTask, long deadline) {
        if (jobs.isEmpty()) return;
        List<Job> ready = jobs.values().stream().filter(j -> !j.paused
                && (j.entries != null || j.accepting != null && j.accepting.isDone()
                || j.parts.stream().anyMatch(CompletableFuture::isCompletedExceptionally))).toList();
        if (ready.isEmpty()) return;
        int budget = Math.min(perTask, Math.max(1, global / ready.size()));
        int start = Math.floorMod(turn++, ready.size());
        for (int i = 0; i < ready.size() && global > 0 && System.nanoTime() < deadline; i++) {
            Job job = ready.get((start + i) % ready.size());
            if (damaged.containsKey(job.header.taskId())) continue;
            long begin = System.nanoTime();
            job.ticks++; // 即使在发布版本指针后立即退出，持久回执也要包含本次调度。
            JsonObject result;
            try { result = advance(job, Math.min(budget, global), deadline); }
            catch (RuntimeException ex) {
                memories.get(job.header.taskId()).addLog("提交", "ERROR", ex.toString());
                result = pause(job, "IO_ERROR");
            }
            global -= budget;
            job.tickNanos = System.nanoTime() - begin;
            job.peakNanos = Math.max(job.peakNanos, job.tickNanos);
            job.totalNanos += job.tickNanos;
            // 发布版本会替换任务对象。计入指针落盘和日志清理时间，随常规脏数据刷新保存。
            BuildMemory current = memories.get(job.header.taskId());
            String id = job.header.commitId();
            BuildMemory.Receipt receipt = current.receipts.get(id);
            if (receipt != null) {
                timing(job, receipt.result());
                current.dirty = true;
            } else if (current.progress != null && id.equals(Json.str(current.progress, "commitId", ""))) {
                timing(job, current.progress);
            }
            if (result != null) {
                timing(job, result);
                env.notify(job.open.player(), result);
            }
        }
    }

    private JsonObject advance(Job job, int budget, long deadline) {
        Header h = job.header;
        BuildMemory m = memories.get(h.taskId());
        if (job.accepting != null) return job.accepting.isDone() ? acceptSaved(job) : null;
        if (job.entries == null) return pause(job, "IO_ERROR");
        if (job.preparing != null) {
            if (!job.preparing.isDone()) return null;
            JsonObject failure = prepared(job);
            if (failure != null) return failure;
        }
        if (job.archiving != null && !job.archiving.isDone()) return null;
        String denied = env.denied(m, job.open);
        if (denied != null) {
            if (!job.prepared && !job.recovered && !denied.equals("OFFLINE") && !denied.equals("LEASE_EXPIRED")) {
                return abort(job, "PERMISSION_DENIED", denied);
            }
            return pause(job, denied);
        }
        World world = env.world(h.dimension());
        if (world == null) return pause(job, "DIMENSION_UNAVAILABLE");
        if (job.open.archive() && job.base == null && job.archiving == null) {
            String hash = store.archiveHash(m, h.baseVersion());
            if (h.baseVersion() > 0 && hash.isEmpty()) return pause(job, "ARCHIVE_GAP");
            job.base = CompletableFuture.supplyAsync(() -> store.loadPlacements(h.taskId(), h.baseVersion(),hash), io);
        }
        if (job.base != null) {
            if (!job.base.isDone()) return null;
            job.base.join(); // 旧版归档损坏必须在第一格写入前停止。
        }
        if (job.applied == h.total() && job.resolved < job.connections.size()) {
            // 先落齐各批原始方块，再根据完整邻域计算栅栏、玻璃板、墙与楼梯的连接。
            for (int n = 0; n < budget && job.resolved < job.connections.size() && System.nanoTime()<deadline; n++) {
                Entry e = job.entries.get(job.connections.get(job.resolved));
                String target = world.target(e.state());
                String current = world.read(e);
                if (current == null) return blocked(job, e, "UNLOADED");
                if (!target.equals(current) && !world.sameExceptConnections(e, current)) {
                    return blocked(job, e, "WORLD_CONFLICT");
                }
                String finalState = world.connected(e);
                if (finalState == null) return blocked(job, e, "NEIGHBOR_UNAVAILABLE");
                if (!current.equals(finalState)) {
                    if (world.protectedBlock(e)) return blocked(job, e, "BLOCK_ENTITY_CONFLICT");
                    world.write(new Entry(e.x(),e.y(),e.z(),finalState));
                    if (!finalState.equals(world.read(e))) return blocked(job, e, "WRITE_FAILED");
                }
                if (!target.equals(finalState)) job.adjusted.put(e.key(), finalState);
                job.resolved++;
            }
            return null;
        }
        if (job.applied == h.total() && job.open.archive()) {
            if (job.archiving == null) {
                // 工作线程只读不可变坐标和预先解析的状态，绝不访问 ServerLevel 或活动任务。
                List<Entry> before = List.copyOf(job.before), entries = job.entries;
                Map<String,String> normalized = Map.copyOf(job.normalized);
                List<Placement> base = job.base.join();
                Map<Long,String> adjusted = Map.copyOf(job.adjusted);
                job.archiving = CompletableFuture.supplyAsync(() -> archive(h, before, entries, normalized, adjusted, base), io);
                job.base = null;
            }
            if (!job.archiving.isDone()) return null;
            job.archiving.join();
        }
        Bounds bounds = Bounds.fromArray(job.open.bounds());
        for (int n = 0; n < budget && (n % 64 != 0 || System.nanoTime() < deadline); n++) {
            boolean applying = job.prepared && job.applied < h.total();
            int index = !job.prepared ? job.before.size() : applying ? job.applied : job.verified;
            Entry e = job.entries.get(index);
            if (!bounds.contains(e.x(), e.y(), e.z()) || m.forbiddenAt(e.x(), e.y(), e.z()) != null) {
                return job.prepared ? pause(job, "PERMISSION_DENIED") : abort(job, "PERMISSION_DENIED", "坐标越界或禁建");
            }
            String target = world.target(e.state());
            if (target == null) return job.prepared ? pause(job, "INVALID_STATE")
                    : abort(job, "INVALID_STATE", "方块或属性无效 " + e.state());
            if (job.prepared && !applying) target = job.adjusted.getOrDefault(e.key(),target);
            String current = world.read(e);
            if (current == null) return blocked(job,e,"UNLOADED");
            if (!target.equals(current) && world.protectedBlock(e)) {
                return job.prepared ? pause(job, "BLOCK_ENTITY_CONFLICT")
                        : abort(job, "BLOCK_ENTITY_CONFLICT", "方块实体内容不在归档中，拒绝直接改写");
            }
            if (!job.prepared) {
                job.before.add(new Entry(e.x(), e.y(), e.z(), current));
                if (job.before.size() == h.total()) {
                    List<Entry> before = List.copyOf(job.before);
                    job.preparing = CompletableFuture.supplyAsync(() -> {
                        if (!job.open.beforeHash().isBlank()
                                && !job.open.beforeHash().equals(CommitProtocol.hash(before))) return false;
                        job.journal.before(before);
                        return true;
                    }, io);
                    if (job.preparing.isDone()) {
                        JsonObject failure = prepared(job);
                        if (failure != null) return failure;
                    }
                    break;
                }
            } else if (applying) {
                // 崩溃恢复时从零核对全部坐标。既非目标也非前镜像，说明存在外部改动。
                boolean derived = world.hasConnections(e);
                if (!current.equals(target) && !(derived && world.sameExceptConnections(e,current))) {
                    if (!job.before.get(index).state().equals(current)) return blocked(job,e,"WORLD_CONFLICT");
                    world.write(e);
                    if (!target.equals(world.read(e))) return blocked(job,e,"WRITE_FAILED");
                }
                if (derived) job.connections.add(index);
                job.normalized.put(e.state(), target);
                job.applied++;
                if ((job.applied % 4096) == 0) job.journal.checkpoint(job.applied);
                if (job.applied == h.total()) {
                    job.phase = "APPLIED";
                    break;
                }
            } else {
                if (!target.equals(current)) return blocked(job,e,"WORLD_CONFLICT");
                if (++job.verified == h.total()) return finish(job, m);
            }
        }
        m.progress = snapshot(job);
        return null;
    }

    private JsonObject blocked(Job job, Entry entry, String code) {
        job.blocked = entry;
        return pause(job, code);
    }

    private static BuildMemory copy(BuildMemory m) {
        return Json.GSON.fromJson(Json.GSON.toJson(m), BuildMemory.class);
    }

    private JsonObject prepared(Job job) {
        boolean matches = job.preparing.join();
        job.preparing = null;
        if (!matches) return abort(job, "WORLD_CONFLICT", "预演后世界已改变");
        job.prepared = true;
        job.phase = "APPLYING";
        return null;
    }

    /** 完整归档可先写入下一版本文件，主线程复核世界与权限后才发布版本指针。 */
    private Archive archive(Header h, List<Entry> before, List<Entry> entries,
                                     Map<String,String> normalized, Map<Long,String> adjusted, List<Placement> base) {
        Map<Long, Placement> merged = new LinkedHashMap<>();
        for (Placement p : base) merged.put(p.key(), p);
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            Placement p = new Entry(entry.x(), entry.y(), entry.z(),
                    adjusted.getOrDefault(entry.key(), normalized.get(entry.state()))).placement();
            Placement old = merged.get(entry.key());
            p.before = old == null ? before.get(i).state() : old.before;
            p.regionId = h.regionId();
            p.version = h.baseVersion() + 1;
            merged.put(p.key(), p);
        }
        Map<String,Long> counts = new HashMap<>();
        for (Placement p : merged.values()) if (!p.air()) counts.merge(p.regionId, 1L, Long::sum);
        String hash = store.savePlacements(h.taskId(), h.baseVersion() + 1, new ArrayList<>(merged.values()));
        return new Archive(hash,counts);
    }

    private JsonObject finish(Job job, BuildMemory m) {
        Header h = job.header;
        BuildMemory next = copy(m);
        next.version = h.baseVersion() + 1;
        next.blocksPlacedTotal += job.applied;
        BuildRegion region = next.region(h.regionId());
        region.blocksPlaced += job.applied;
        region.confirmedVersion = next.version;
        region.status = BuildRegion.IN_PROGRESS;
        region.progress = Math.min(99, region.progress);
        region.touch();
        if (!h.summary().isBlank()) {
            next.notes = h.summary();
            next.addInstruction("外部 Agent", h.summary());
        }
        var line = new BuildMemory.VersionLine();
        line.version = next.version;
        line.archived = job.open.archive();
        line.blocks = job.applied;
        line.instruction = h.summary();
        line.digest = h.deltaHash();
        line.ts = System.currentTimeMillis();
        next.versions.add(line);
        if (job.open.archive()) {
            Archive archive = job.archiving.join();
            line.archiveHash = archive.hash();
            Map<String,BuildRegion> regions = new HashMap<>();
            for (BuildRegion r : next.safeRegions()) {
                r.subtreeBlocks = 0;
                regions.put(r.id, r);
            }
            archive.counts().forEach((id, count) -> {
                BuildRegion r = regions.getOrDefault(id, regions.get(BuildRegion.ROOT_ID));
                for (int depth = 0; r != null && depth <= 2; depth++) {
                    r.subtreeBlocks += count;
                    r = regions.get(r.parentId);
                }
            });
        } else {
            for (BuildRegion r : next.safeRegions()) r.subtreeBlocks = -1;
        }
        JsonObject out = snapshot(job);
        out.addProperty("version", next.version);
        out.addProperty("blocksPlacedTotal", next.blocksPlacedTotal);
        out.addProperty("status", "DONE");
        out.addProperty("phase", job.open.archive() ? "ARCHIVED" : "APPLIED");
        out.addProperty("archive", job.open.archive() ? "CONFIRMED" : "DISABLED");
        out.addProperty("durable", job.open.archive());
        out.addProperty("done", true);
        out.addProperty("journalPending", false);
        publish(job, next, out);
        return out;
    }

    private void publish(Job job, BuildMemory next, JsonObject out) {
        Header h = job.header;
        next.lastCommitId = h.commitId();
        next.receipts.put(h.commitId(), new BuildMemory.Receipt(h, job.manifest.hashes(), out.deepCopy()));
        next.status = Json.str(out, "status", "UNKNOWN");
        next.addLog("提交", "DONE".equals(next.status) ? "INFO" : "WARN",
                h.commitId() + " " + next.status + " v" + next.version + " " + job.applied + "/" + h.total());
        next.touch();
        store.save(next);
        memories.put(next.taskId, next);
        jobs.remove(next.taskId);
        if (!Json.bool(out, "closed", false)) cleanup(job.journal);
    }

    private void cleanup(BuildJournal journal) {
        try { journal.done(); }
        catch (RuntimeException ex) {
            // 版本指针已发布，清理失败不回退，不允许重放。
            System.getLogger(CommitCoordinator.class.getName()).log(System.Logger.Level.WARNING, "事务清理待重试", ex);
        }
    }
}
