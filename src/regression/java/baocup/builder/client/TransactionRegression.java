package baocup.builder.client;

import baocup.builder.agent.*;
import baocup.builder.agent.CommitProtocol.*;
import baocup.builder.memory.*;
import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import com.google.gson.JsonObject;

import java.nio.file.*;
import java.util.*;

import static baocup.builder.client.BuilderRegression.check;

/** 使用真实文件系统和确定性内存世界，精确选择退出位置。 */
final class TransactionRegression implements CommitCoordinator.Environment, CommitCoordinator.World {
    private final Map<Long, String> blocks = new HashMap<>();
    private final MemoryStore store;
    private Map<String, BuildMemory> memories;
    private CommitCoordinator coordinator;
    private int writes;
    private JsonObject lastNotification;

    private TransactionRegression() throws Exception {
        store = new MemoryStore(Files.createTempDirectory(Path.of("."), "store-"));
        store.init();
        BuildMemory m = new BuildMemory();
        m.taskId = "pilot";
        m.worldId = store.worldId();
        m.resetRegions(new Bounds(0, 0, 0, 9999, 10, 9));
        store.save(m);
        restart();
    }

    private void restart() {
        memories = store.loadAll();
        coordinator = new CommitCoordinator(memories, store, this);
        coordinator.recover();
    }
    private BuildMemory task() { return memories.get("pilot"); }
    @Override public String denied(BuildMemory task, BuildJournal.Open open) {
        return WriteAccess.check(task, task, open.header(), open.bounds(), null, 0);
    }
    @Override public CommitCoordinator.World world(String dimension) { return this; }
    @Override public void notify(String player, JsonObject out) { lastNotification = out.deepCopy(); }
    @Override public String read(Entry pos) { return blocks.getOrDefault(pos.key(), "minecraft:air"); }
    @Override public String target(String state) { return state; }
    @Override public void write(Entry e) { writes++; blocks.put(e.key(), e.state()); }

    private Header header(List<Entry> blocks, List<Batch> batches) {
        BuildMemory m = task();
        return new Header(UUID.randomUUID().toString(), m.taskId, m.project(), m.worldId, m.dimension,
                "root", m.permissionVersion(), "", m.version, 1, batches.size(), blocks.size(),
                CommitProtocol.hash(blocks), "regression");
    }

    private JsonObject accept(Header header, Batch batch, boolean archive) {
        return coordinator.receive(task(), "owner", header, batch, 20_000, archive);
    }

    private void advance(int count) {
        for (int i = 0; i < count; i++) coordinator.tick(4096, 4096, Long.MAX_VALUE);
    }

    private String phase(Header h) {
        return Json.str(coordinator.status(task(), h.commitId()), "phase", "");
    }

    static void run() throws Exception {
        new TransactionRegression().recovery();
        new TransactionRegression().diskFailure();
        new TransactionRegression().disabled();
        new TransactionRegression().changedPermissions();
        new TransactionRegression().conflict();
        new TransactionRegression().receipts();
        new TransactionRegression().worldFingerprint();
        new TransactionRegression().ioRetry();
        new TransactionRegression().pointerFailure();
        for (String file : List.of("open.json", "before.json.gz", "part-0.json.gz", "tamper")) {
            new TransactionRegression().missingEvidence(file);
        }
        new TransactionRegression().delayedArchive();
        new TransactionRegression().corruptBase(false);
        new TransactionRegression().corruptBase(true);
        var p = new Placement(1,2,3,"minecraft:dirt");
        check(BlockStates.compare(p,"minecraft:grass_block",false,true) == BlockStates.Difference.NATURAL
                && BlockStates.compare(p,"minecraft:grass_block",true,true) == BlockStates.Difference.MATERIAL,
                "允许自然长草时单列，严格检查仍需一致");
        pages();
    }

    private void recovery() throws Exception {
        List<Entry> entries = new ArrayList<>();
        for (int n = 0; n < 4800; n++) entries.add(new Entry(n, 2, 0, "minecraft:stone"));
        List<Batch> batches = CommitProtocol.split(entries);
        Header h = header(entries, batches);
        for (var b : batches) {
            check(Json.GSON.toJson(b).getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 27000, "分片字节上限");
            if (b != batches.getLast()) accept(h, b, true);
        }
        restart();
        advance(2);
        check(phase(h).equals("RECEIVING") && writes == 0 && coordinator.status(task(), h.commitId())
                .getAsJsonArray("missingBatches").size() == 1, "缺尾不执行");
        accept(h, batches.getLast(), true);
        accept(h, batches.getLast(), true);
        check(phase(h).equals("ACCEPTED"), "重复尾包");
        advance(3);
        check(writes == 4096 && task().version == 0, "检查点后退出");
        // 模拟 Minecraft 自动存档只保存了前缀的子集。
        blocks.remove(entries.get(42).key());
        restart();
        advance(6);
        check(writes == 4801 && phase(h).equals("ARCHIVED") && task().version == 1, "恢复核对完整清单");
        check(store.loadPlacements("pilot", 1).size() == 4800, "归档不丢已消费前缀");
        var after = new BuildJournal(store.journalDir(), "pilot", h.commitId());
        after.open(new BuildJournal.Open(h, task().bounds.toArray(), "owner", true, ""));
        restart();
        accept(h, batches.getLast(), true);
        advance(2);
        check(task().version == 1 && writes == 4801, "指针发布后残留日志不重放");
        List<Entry> deletion = List.of(new Entry(1, 2, 0, "minecraft:air"));
        var parts = CommitProtocol.split(deletion);
        Header second = header(deletion, parts);
        accept(second, parts.getFirst(), true);
        advance(3);
        check(task().version == 2 && read(deletion.getFirst()).equals("minecraft:air"), "纯删除归档");
        JsonObject receipt = coordinator.status(task(), second.commitId());
        check(receipt.equals(lastNotification) && receipt.get("commitTicks").getAsLong() == 3
                && receipt.get("peakTickMicros").getAsLong() >= receipt.get("tickMicros").getAsLong()
                && receipt.get("totalTickMicros").getAsLong() >= receipt.get("peakTickMicros").getAsLong()
                && task().dirty && store.loadAll().get("pilot").receipts.get(second.commitId())
                .result().get("commitTicks").getAsLong() == 3, "终态通知、状态查询和版本指针均包含最后一帧");
        List<Placement> previous = store.loadPlacements("pilot", 1), current = store.loadPlacements("pilot", 2);
        check(current.stream().filter(Placement::air).count() == 1, "删除墓碑");
        var revert = ArchiveChecks.revert(current, previous, task().bounds, "scope", p -> blocks.get(p.key()));
        check(revert.delta().size() == 1 && revert.report().has("previewHash"), "预演回滚恢复删除");
        blocks.put(deletion.getFirst().key(), "minecraft:diamond_block");
        var conflict = ArchiveChecks.revert(current, previous, task().bounds, "scope", p -> blocks.get(p.key()));
        check(!conflict.report().has("previewHash") && conflict.delta().isEmpty(), "玩家改动阻止回滚");
        JsonObject args = new JsonObject();
        args.addProperty("repair", true);
        var report = ArchiveChecks.reconcile(current, new Bounds(1, 0, 0, 2, 5, 0), args, "scope", p -> blocks.get(p.key()));
        check(report.get("archiveBlocks").getAsInt() == 2 && report.get("clearanceConflicts").getAsInt() == 1
                && report.get("repairQueued").getAsInt() == 0, "区域对账与拒绝自动修复");
        args.addProperty("maxBlocks", 1);
        report = ArchiveChecks.reconcile(current, task().bounds, args, "scope", p -> null);
        check(report.get("truncated").getAsBoolean() && report.get("unloaded").getAsInt() == 1
                && report.get("result").getAsString().equals("INCOMPLETE"), "预算不足不能通过");
    }

    private Header single(boolean archive) {
        List<Entry> entries = List.of(new Entry(1, 2, 0, "minecraft:stone"));
        List<Batch> parts = CommitProtocol.split(entries);
        Header h = header(entries, parts);
        accept(h, parts.getFirst(), archive);
        return h;
    }

    private void diskFailure() throws Exception {
        Header h = single(true);
        advance(2);
        Path blocked = store.root().resolve("blocks/pilot-v1.json.gz");
        Files.createDirectory(blocked);
        advance(1);
        check(!coordinator.status(task(), h.commitId()).get("done").getAsBoolean() && task().version == 0
                && BuildJournal.pending(store.journalDir(), "pilot").contains(h.commitId()), "原子替换失败保留日志");
        Files.delete(blocked);
        restart();
        advance(3);
        check(writes == 1 && task().version == 1 && phase(h).equals("ARCHIVED"), "故障后不重复落块");
        Files.writeString(blocked, "damaged");
        try {
            store.loadPlacements("pilot", 1);
            throw new AssertionError("损坏归档被当成空版本");
        } catch (IllegalStateException expected) {
            check(true, "拒绝损坏归档");
        }
    }

    private void disabled() {
        Header h = single(false);
        advance(3);
        var status = coordinator.status(task(), h.commitId());
        check(phase(h).equals("APPLIED") && Json.bool(status, "done", false) && !Json.bool(status, "durable", true)
                && "DISABLED".equals(Json.str(status, "archive", "")), "禁用归档不报持久");
    }

    private void changedPermissions() {
        Header h = single(true);
        advance(1);
        task().permissionRevision++;
        advance(1);
        check(writes == 0 && !Json.bool(coordinator.status(task(), h.commitId()), "done", false), "动态禁建变化");
    }

    private void conflict() {
        Header h = single(true);
        advance(1);
        blocks.put(VoxelWorld.key(1, 2, 0), "minecraft:dirt");
        restart();
        advance(3);
        check(phase(h).equals("UNKNOWN") && writes == 0, "恢复不能覆盖玩家方块");
    }

    private void receipts() {
        List<Entry> entries = List.of(new Entry(1, 2, 0, "minecraft:stone"));
        Batch part = CommitProtocol.split(entries).getFirst();
        Header h = header(entries,List.of(part));
        JsonObject rejected = coordinator.receive(task(), "owner", h, part, 0, true);
        check(Json.str(rejected,"code","").equals("SPLIT_REQUIRED"), "容量拒收");
        restart();
        check(phase(h).equals("REJECTED") && writes == 0 && !coordinator.busy("pilot"), "重启可查拒收");
        check(accept(h,part,true).get("phase").getAsString().equals("REJECTED"), "拒收编号不可复用");
        Header next = single(true);
        Header busy = header(entries,List.of(part));
        check(Json.str(accept(busy,part,true),"code","").equals("BUSY"), "第二笔背压");
        advance(3);
        restart();
        check(phase(busy).equals("REJECTED") && phase(next).equals("ARCHIVED") && task().version == 1,
                "拒收记录不能覆盖同任务在途提交");
    }

    private void worldFingerprint() {
        List<Entry> entries = List.of(new Entry(1, 2, 0, "minecraft:stone"));
        Batch part = CommitProtocol.split(entries).getFirst();
        Header h = header(entries,List.of(part));
        Header guarded = new Header(h.commitId(), h.taskId(), h.projectId(), h.worldId(), h.dimension(),
                h.regionId(), h.permissionVersion(), "", h.baseVersion(), h.revision(), 1, 1, h.deltaHash(), "",
                CommitProtocol.hash(List.of(new Entry(1,2,0,"minecraft:air"))));
        accept(guarded,part,true);
        blocks.put(entries.getFirst().key(),"minecraft:diamond_block");
        advance(3);
        check(phase(guarded).equals("REJECTED") && writes == 0 && task().version == 0, "预检后玩家改建");
    }

    private void ioRetry() throws Exception {
        Header h = single(true);
        Path blocked = store.root().resolve("blocks/pilot-v1.json.gz");
        Files.createDirectory(blocked);
        advance(3);
        check(phase(h).equals("PARTIAL"), "模拟磁盘故障");
        Files.delete(blocked);
        coordinator.resolve(task(),h.commitId(),"retry");
        advance(3);
        check(phase(h).equals("ARCHIVED") && task().version == 1 && writes == 1,"恢复原事务不重复落块");
    }

    private void pointerFailure() throws Exception {
        Header h = single(true);
        Path file = store.root().resolve("tasks/pilot.json");
        Path backup = file.resolveSibling("pilot.saved");
        Files.move(file,backup);
        Files.createDirectory(file);
        advance(3);
        check(store.hasArchive("pilot",1) && task().version == 0 && !Json.bool(coordinator.status(task(),h.commitId()),
                "done",false),"已归档但指针未发布不能确认成功");
        Files.delete(file);
        Files.move(backup,file);
        restart();
        advance(3);
        check(task().version == 1 && writes == 1 && phase(h).equals("ARCHIVED"),"发布前退出恢复");
    }

    private void missingEvidence(String file) throws Exception {
        Header h = single(true);
        advance(2);
        Path dir = store.journalDir().resolve("pilot").resolve(h.commitId());
        if (file.equals("tamper")) {
            List<Entry> other = List.of(new Entry(1,2,0,"minecraft:dirt"));
            AtomicFiles.gzip(dir.resolve("before.json.gz"), new BuildJournal.Before(other,CommitProtocol.hash(other)));
        } else Files.delete(dir.resolve(file));
        restart();
        advance(5);
        JsonObject out = coordinator.status(task(),h.commitId());
        check(phase(h).equals("UNKNOWN") && "JOURNAL_DAMAGED".equals(Json.str(out,"code",""))
                && !Json.bool(out,"done",true) && coordinator.busy("pilot") && task().version == 0
                && writes == 1 && Files.isDirectory(dir), "不重采缺失或损坏的事务证据 " + file);
    }

    private void delayedArchive() {
        ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        coordinator = new CommitCoordinator(memories,store,this,tasks::add);
        Header h = single(true);
        advance(4);
        check(writes == 0 && phase(h).equals("RECEIVING"), "分片尚未持久化不准接收");
        while (!tasks.isEmpty()) tasks.remove().run();
        advance(2);
        check(phase(h).equals("ACCEPTED") && writes == 0 && !tasks.isEmpty(), "校验上版归档");
        tasks.remove().run();
        advance(2);
        check(writes == 0 && phase(h).equals("ACCEPTED") && !tasks.isEmpty(), "前镜像异步落盘时不修改世界");
        coordinator.resolve(task(),h.commitId(),"cancel");
        check(coordinator.busy("pilot"), "不能在异步写文件时清理日志");
        tasks.remove().run();
        advance(3);
        check(writes == 1 && phase(h).equals("APPLIED") && task().version == 0, "异步归档前不能发布指针");
        tasks.remove().run();
        check(store.hasArchive("pilot",1) && !store.confirmed(task(),1), "已存在文件不等于归档确认");
        task().notes = "保留主线程的新批注";
        blocks.put(VoxelWorld.key(1,2,0),"minecraft:diamond_block");
        advance(2);
        check(task().version == 0 && phase(h).equals("PARTIAL") && writes == 1, "后台归档后重查玩家改动");
        blocks.put(VoxelWorld.key(1,2,0),"minecraft:stone");
        coordinator.resolve(task(),h.commitId(),"retry");
        advance(1);
        check(!tasks.isEmpty() && task().version==0, "重试需重新读取并验证归档基线");
        tasks.remove().run();
        advance(2);
        check(!tasks.isEmpty() && task().version==0, "重试需重新生成完整归档");
        tasks.remove().run();
        advance(1);
        check(store.confirmed(task(),1) && phase(h).equals("ARCHIVED") && writes == 1
                && task().notes.equals(h.summary()), "复查完成后确认归档");
    }

    private void corruptBase(boolean wellFormed) throws Exception {
        single(true);
        advance(3);
        restart();
        String hash = store.archiveHash(task(),1);
        check(hash.length()==64 && store.loadPlacements("pilot",1,hash).size()==1,"重启后完整归档指纹");
        if (wellFormed) store.savePlacements("pilot",1,List.of(new Placement(3,2,0,"minecraft:stone")));
        else Files.writeString(store.root().resolve("blocks/pilot-v1.json.gz"), "broken");
        List<Entry> entries = List.of(new Entry(2, 2, 0, "minecraft:gold_block"));
        List<Batch> batches = CommitProtocol.split(entries);
        Header h = header(entries,batches);
        accept(h,batches.getFirst(),true);
        advance(4);
        check(phase(h).equals("UNKNOWN") && task().version == 1 && writes == 1
                && read(entries.getFirst()).equals("minecraft:air"), "旧版本损坏不能继续落块");
    }

    private static void pages() {
        ResumePages pages = new ResumePages();
        var bounds = new Bounds(0, 1, 2, 3, 4, 5);
        var a = new ResumePages.Scope("u", "w", "a", "root", 1, 1, "archive", "p", bounds.display());
        var b = new ResumePages.Scope("u", "w", "b", "root", 1, 1, "archive", "p", bounds.display());
        var changed = new ResumePages.Scope("u", "w", "b", "root", 2, 1, "archive", "p", bounds.display());
        JsonObject first = new JsonObject(), second = new JsonObject(), args = new JsonObject();
        args.addProperty("limit", 1);
        var snapshot = new ResumePages.Snapshot(List.of(new Placement(0, 1, 2, "stone"),
                new Placement(1, 1, 2, "dirt")), "archive", 0, 0, false);
        pages.read(a, bounds, args, first, () -> snapshot);
        pages.read(b, bounds, args, second, () -> snapshot);
        args.addProperty("offset", 1);
        args.add("cursor", first.get("nextCursor"));
        JsonObject last = new JsonObject();
        pages.read(a, bounds, args, last, () -> null);
        check(!Json.bool(last, "hasMore", true), "独立恢复快照");
        args.add("cursor", second.get("nextCursor"));
        try {
            pages.read(changed, bounds, args, last, () -> null);
            throw new AssertionError("版本变化未阻断");
        } catch (IllegalArgumentException expected) {
            check(true, "恢复游标绑定版本");
        }
        pages.read(b, bounds, args, last, () -> null);
        check(last.get("count").getAsInt() == 1, "中断尝试未改写旧页");
    }
}
