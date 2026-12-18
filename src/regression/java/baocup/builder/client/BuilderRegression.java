package baocup.builder.client;

import baocup.builder.agent.*;
import baocup.builder.agent.CommitProtocol.*;
import baocup.builder.memory.*;
import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import com.google.gson.JsonObject;
import java.nio.file.*;
import java.util.*;

public final class BuilderRegression {
    private static int checks;

    public static void main(String[] args) throws Exception {
        check(ToolCatalog.list().size() >= 40, "兼容工具定义");
        System.out.println(ToolCatalog.capabilities());
        queue();
        draft();
        leases();
        registry();
        var assembler = new StateAssembler();
        String large = "选区🏠".repeat(180000);
        check(assembler.accept("t1",large,0,false) == null && assembler.accept("t2","complete",0,true).equals("complete")
                && assembler.accept("t1","end",1,true).equals(large+"end"), "分片隔离及中文字符");
        assembler.accept("t1",large,0,false);
        try {
            assembler.accept("t1","partial",2,true);
            throw new AssertionError("漏片时不能发布");
        } catch (IllegalArgumentException expected) {
            check(assembler.accept("t1","next",0,true).equals("next"), "漏片后仍可接收新快照");
        }
        McpRegression.run();
        AtomicFilesRegression.run();
        TransactionRegression.run();
        System.out.println("AgentCraft regression checks passed: " + checks);
    }

    public static void check(boolean passed, String description) {
        if (!passed) throw new AssertionError(description);
        checks++;
    }

    private static void queue() {
        for (int count : new int[] {64, 65, 129}) {
            RequestQueue queue = new RequestQueue();
            List<Integer> ran = new ArrayList<>();
            for (int n = 0; n < count; n++) {
                int id = n;
                queue.add(() -> ran.add(id));
            }
            for (int n = 0; n < count; n += 64) {
                int drained = queue.drain(64, e -> { throw new AssertionError(e); });
                check(drained == Math.min(64, count - n), "队列逐帧预算");
            }
            check(ran.equals(java.util.stream.IntStream.range(0, count).boxed().toList()), "无重复和漏项");
            var expired = queue.submit("a", 0, f -> ran.add(-1));
            var started = queue.submit("b", 10, f -> ran.add(42));
            queue.drain(64, e -> { throw new AssertionError(e); });
            check(!ran.contains(-1) && "CANCELLED".equals(Json.str(expired.result(), "code", "")), "超时取消");
            check("UNKNOWN".equals(Json.str(started.timeout(), "code", "")), "在执行不重发");
            JsonObject args = new JsonObject();
            args.addProperty("requestId", started.id);
            args.addProperty("agentId", "a");
            started.future.complete(new JsonObject());
            check(queue.lookup(args).has("error"), "隔离结果");
            args.addProperty("agentId", "b");
            check(!queue.lookup(args).has("error"), "查询已完成结果");
        }
    }

    private static void draft() {
        ClientState state = new ClientState();
        state.worldId = "world";
        state.projectId = state.taskId = "task";
        state.permissionVersion = "permission";
        state.dimension = "overworld";
        Draft draft = new Draft(0);
        var stone = new VoxelWorld.Voxel(0, 0, 0, "minecraft:stone", "");
        long key = VoxelWorld.key(0, 0, 0);
        draft.baseline(Map.of(key, stone), 1, 0);
        var pending = draft.freeze(state, "", 2, "pure delete", Map.of());
        check(pending.batches().getFirst().blocks().getFirst().placement().air(), "纯删除");
        check(!draft.acknowledge(CommitCoordinator.failure("task", "old", "REJECTED", "test", "test")), "旧批不确认");
        var denied = CommitCoordinator.failure("task", pending.header().commitId(), "REJECTED", "PERMISSION_DENIED", "test");
        var mixed = denied.deepCopy();
        mixed.addProperty("revision", pending.header().revision() - 1);
        check(!draft.acknowledge(mixed) && draft.pending == pending, "不完整或错版拒收不能清空在途批次");
        mixed = denied.deepCopy();
        mixed.addProperty("writing", true);
        check(!draft.acknowledge(mixed) && draft.pending == pending, "拒收与正在写入矛盾，不能释放在途批次");
        check(draft.acknowledge(denied), "提交头解析前明确拒收保留草稿");
        var retry = draft.freeze(state, "", 2, "retry", Map.of());
        check(retry.header().deltaHash().equals(pending.header().deltaHash()), "拒收保留纯删除基线");
        var newer = Map.of(key, new VoxelWorld.Voxel(0, 0, 0, "minecraft:dirt", ""));
        JsonObject ok = new JsonObject();
        ok.addProperty("commitId", retry.header().commitId());
        ok.addProperty("taskId", state.taskId);
        ok.addProperty("projectId", state.projectId);
        ok.addProperty("regionId", retry.header().regionId());
        ok.addProperty("baseVersion", retry.header().baseVersion());
        ok.addProperty("revision", retry.header().revision());
        ok.addProperty("total", 1);
        ok.addProperty("accepted", 1);
        ok.addProperty("verified", 1);
        ok.addProperty("archive", "CONFIRMED");
        ok.addProperty("writing", false);
        ok.addProperty("journalPending", false);
        ok.addProperty("done", true);
        ok.addProperty("version", 1);
        ok.addProperty("durable", true);
        ok.addProperty("written", 1);
        ok.addProperty("phase", "ARCHIVED");
        ok.addProperty("pendingWrites", 1);
        ok.addProperty("deltaHash", retry.header().deltaHash());
        check(!draft.acknowledge(ok), "旧 DONE 不能确认");
        ok.addProperty("pendingWrites", 0);
        for (String field : List.of("regionId", "projectId", "revision", "baseVersion", "accepted",
                "total", "verified", "writing", "journalPending", "archive")) {
            var wrong = ok.deepCopy();
            switch (field) {
                case "regionId", "projectId", "archive" -> wrong.addProperty(field, "other");
                case "writing", "journalPending" -> wrong.addProperty(field, true);
                default -> wrong.addProperty(field, 99);
            }
            check(!draft.acknowledge(wrong) && draft.pending == retry && draft.baseline.get(key) == stone,
                    "同号回执字段错位保留纯删除基线 " + field);
        }
        var shortForm = ToolResults.summary("get_build_status", ok);
        check(!draft.acknowledge(shortForm), "不可用精简摘要替代完整确认回执");
        check(draft.acknowledge(ok) && Draft.diff(draft.baseline, newer).size() == 1, "在途编辑完整");
        check(Draft.diff(Map.of(key, stone), newer).size() == 1, "同数量换材质");
        state.version = 1;
        var next = draft.freeze(state, "", 3, "archive disabled", newer);
        ok.addProperty("commitId", next.header().commitId());
        ok.addProperty("baseVersion", 1);
        ok.addProperty("version", 2);
        ok.addProperty("revision", 3);
        ok.addProperty("deltaHash", next.header().deltaHash());
        ok.addProperty("archive", "DISABLED");
        ok.addProperty("phase", "APPLIED");
        check(!draft.acknowledge(ok), "归档禁用与 durable=true 矛盾");
        ok.addProperty("durable", false);
        check(draft.acknowledge(ok) && draft.version == 2 && draft.baseline.equals(newer), "完整 APPLIED 回执可以推进关闭归档的基线");
    }

    private static void registry() throws Exception {
        Path game = Files.createTempDirectory(Path.of("."), "agents-");
        AgentRegistry registry = new AgentRegistry(game, () -> 1);
        registry.bind("first","owner");
        var a = registry.register("worker","",false);
        check(registry.register("another","",false)==null, "遵守动态并发上限");
        a.claimId = "claim";
        a.claimState = "ACTIVE";
        registry.persist();
        registry.bind("second","owner");
        check(registry.size() == 0, "新世界不占用旧槽位");
        var b = registry.register("worker","",false);
        check(!b.taskId.equals(a.taskId), "不同世界的注册独立");
        registry.bind("first","guest");
        check(registry.size() == 0, "同世界不同玩家的注册独立");
        registry.bind("first","owner");
        var restored = registry.register("worker","",false);
        check(a.agentId.equals(restored.agentId) && restored.claimState.equals("UNKNOWN")
                && restored.claimId.equals("claim"), "恢复身份不视为恢复租约");
        Path dir = game.resolve("config/agentcraft/agents-v2/first");
        Files.writeString(dir.resolve("guest.json"),"broken");
        try {
            registry.bind("first","guest");
            throw new AssertionError("损坏的身份误用");
        } catch (IllegalStateException expected) {
            check(registry.size()==0 && !registry.bound(), "损坏的身份拒绝覆盖");
        }
    }

    private static void leases() {
        ClaimBoard board = new ClaimBoard();
        Bounds box = new Bounds(1, 0, 0, 5, 5, 5);
        var a = board.claim("a", "a", "task1", "world", box, 50, false, 0).claim;
        var b = board.claim("b", "b", "task2", "world", box, 100, true, 0).claim;
        check(!b.active() && board.renew(a.id, "task2", 100, 10) == null, "不能续租其它任务");
        check(board.release(a.id, "task2", "", 20) == null, "不能释放其它任务");
        board.expire(51, "task1"::equals);
        check(!b.active() && board.renew(a.id, "task1", 100, 51) == null, "在途保留，不准过期续租");
        board.expire(52);
        check(b.active(), "处置后转交");
        var c = board.claim("c","c","task3","world",box,100,true,53).claim;
        var newBox = new Bounds(6,0,0,10,5,5);
        var d = board.claim("d","d","task4","world",newBox,100,false,54).claim;
        check(board.claim("b","b","task2","world",newBox,100,false,55).claim == null
                && board.byTask("task2") == b && !c.active(), "换区被拒保留原占用");
        board.release(d.id,"task4","",56);
        check(board.claim("b","b","task2","world",newBox,100,false,57).claim.active()
                && c.active() && board.get(b.id) == null, "成功换区晋升旧范围排队者");
        check("SPLIT_REQUIRED".equals(Json.str(CommitProtocol.admission(11, 0, 10, false, 5), "code", "")), "拆批");
        check(Json.bool(CommitProtocol.admission(10, 1, 10, true, 5), "retryable", false), "暂时背压");
    }
}
