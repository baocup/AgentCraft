package baocup.builder.client;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import baocup.builder.BuilderConfig;
import baocup.builder.BuilderMod;
import baocup.builder.agent.AgentTools;
import baocup.builder.agent.CommitProtocol;
import baocup.builder.memory.AtomicFiles;
import baocup.builder.agent.McpServer;
import baocup.builder.agent.Placement;
import baocup.builder.agent.ShapeLanguage;
import baocup.builder.agent.StructureCheck;
import baocup.builder.agent.TerrainSurvey;
import baocup.builder.agent.ToolExecutor;
import baocup.builder.agent.ToolResults;
import baocup.builder.agent.VoxelWorld;
import baocup.builder.agent.component.ComponentContext;
import baocup.builder.agent.component.Components;
import baocup.builder.item.ExternalBuildWandItem;
import baocup.builder.item.ItemData;
import baocup.builder.net.ModPackets;
import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * 客户端本地建造宿主：外部 Agent 的 MCP 接口、几何编译、VoxelWorld 与拍照渲染都在这里，
 * 服务端只接收最终方块（{@link ModPackets.C2SCommit}）。
 *
 * 这样每个玩家 / 每个客户端都有自己独立的端口与体素世界，多 Agent 并行不会互相覆盖，
 * 也不会占用服务端主线程去渲染图片。
 */
public final class ClientBuildHost {
    public static final ClientBuildHost INSTANCE = new ClientBuildHost();
    /**
     * 按 taskId 分槽的串行执行器：同一任务恒定落在同一槽（严格串行，杜绝并发乱序覆盖），
     * 不同任务可并行，线程数固定不随任务数增长。
     */
    private static final int POOL_SLOTS = 4;
    private final ExecutorService[] pools = new ExecutorService[POOL_SLOTS];

    private ExecutorService poolFor(String taskId) {
        int slot = Math.floorMod(taskId == null ? 0 : taskId.hashCode(), POOL_SLOTS);
        synchronized (pools) {
            if (pools[slot] == null) {
                pools[slot] = Executors.newSingleThreadExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "builder-client-slot-" + slot);
                    thread.setDaemon(true);
                    return thread;
                });
            }
            return pools[slot];
        }
    }

    private record HeldItem(String taskId, Bounds bounds, String dimension) {
    }

    /** 多 Agent 会并发读写会话表，必须并发安全；每个 taskId 一份独立局部世界。 */
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    /** 多 Agent 身份表：agentId → 专属 taskId；一个 Agent 独占一个任务，互不踩踏。 */
    private AgentRegistry agents = new AgentRegistry(null);
    private final Map<String, ClientState> states = new ConcurrentHashMap<>();
    private final ToolResults.Reports reports = new ToolResults.Reports();
    private final RequestQueue mainQueue = new RequestQueue();
    private final Set<String> editing = ConcurrentHashMap.newKeySet();
    private final ArrayDeque<Runnable> terrainJobs = new ArrayDeque<>();
    /** 动作日志按 taskId 分组：不同手杖对应不同任务，日志不能互相串。 */
    private final Map<String, ConcurrentLinkedDeque<ClientState.LogItem>> logsByTask =
            new ConcurrentHashMap<>();
    private McpServer server;
    private int callSeq;
    /** 等待服务端回包的世界查询；key 是 requestId。 */
    private final Map<String, CompletableFuture<JsonObject>> pendingQueries = new ConcurrentHashMap<>();
    private final Map<String, String> queryTasks = new ConcurrentHashMap<>();
    /** 超大查询结果的分块重组缓冲：requestId → 已收到的前序块（last 块到达后拼接并移除）。 */
    private final Map<String, StringBuilder> partialQueryResults = new ConcurrentHashMap<>();
    private final Map<String, Integer> expectedSeq = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger querySeq =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 外部 Agent 请求设定范围后，等服务端把坐标写回物品 NBT 再回执。 */
    private PendingBounds pendingBounds;
    private long lastSync;

    private ClientBuildHost() {
    }

    public void init() {
        // 身份持久化：重启后同名 Agent 复用原 agentId / taskId / claimId，
        // 服务端认领可以直接续租，不会留下死 Agent 把后来者挡在队列里。
        var mc = net.minecraft.client.Minecraft.getInstance();
        agents = new AgentRegistry(mc.gameDirectory.toPath());
        if (!BuilderConfig.mcpEnabled()) {
            BuilderMod.LOGGER.info("[建造] 客户端 MCP 已关闭（mcpEnabled=false）");
            return;
        }
        server = new McpServer(BuilderConfig.mcpToken(), baocup.builder.agent.ToolCatalog::list, this::callTool);
        try {
            server.start(BuilderConfig.mcpHost(), BuilderConfig.mcpPort());
            BuilderMod.LOGGER.info("[建造] 本地 MCP 已监听 http://{}:{}/mcp"
                            + "（客户端建模与渲染，只向服务端提交方块）",
                    BuilderConfig.mcpHost(), BuilderConfig.mcpPort());
        } catch (Exception e) {
            BuilderMod.LOGGER.warn("[建造] 本地 MCP 启动失败（{}:{} 可能被占用，改 mcpPort）：{}",
                    BuilderConfig.mcpHost(), BuilderConfig.mcpPort(), e.toString());
            server = null;
        }
    }

    public void shutdown() {
        if (server != null) {
            server.stop();
            server = null;
        }
        disconnect();
        synchronized (pools) {
            for (int i = 0; i < pools.length; i++) {
                if (pools[i] != null) {
                    pools[i].shutdownNow();
                    pools[i] = null;
                }
            }
        }
    }

    /** 登出时保留磁盘快照，清除上个世界的视图、队列、分片和租约状态。 */
    public void disconnect() {
        agents.suspend();
        sessions.forEach((task, session) -> {
            if (editing.contains(task)) return; // 修改操作完成回调仍会保存其原世界的快照。
            try { persistDraft(session); }
            catch (RuntimeException ex) { BuilderMod.LOGGER.error("保存离线草稿失败 {}", task, ex); }
        });
        sessions.clear();
        states.clear();
        editing.clear();
        if (pendingBounds != null) pendingBounds.future.complete(error("客户端已断开"));
        pendingBounds = null;
        pendingQueries.values().forEach(q -> q.complete(error("客户端已断开，事务请按编号查询")));
        pendingQueries.clear();
        queryTasks.clear();
        expectedSeq.clear();
        partialQueryResults.clear();
        RegionPreviewRenderer.clear();
        while (!terrainJobs.isEmpty()) terrainJobs.removeFirst().run();
        mainQueue.clear();
        logsByTask.clear();
        reports.clear();
    }

    public void onState(ClientState state) {
        if (state == null || state.taskId == null || state.taskId.isBlank()) {
            return;
        }
        states.put(state.taskId, state);
        if (state.commit != null) acknowledge(state.commit);
        Session current = sessions.get(state.taskId);
        if (current != null && !current.matches(state)) {
            if (editing.contains(state.taskId) || hasUnsubmitted(current)) {
                current.draft.frozen = true;
                logLine(state.taskId, "选区或权限已变化，已保留并冻结草稿，可 export_draft");
            } else sessions.remove(state.taskId, current);
        } else if (current != null && current.draft.pending == null && state.version > current.draft.version) {
            if (editing.contains(state.taskId) || hasUnsubmitted(current)) current.draft.frozen = true;
            else sessions.remove(state.taskId, current);
        }
    }

    private static int forbiddenSignature(ClientState state) {
        int hash = 1;
        for (ClientState.ForbiddenItem zone : state.safeForbiddenZones()) {
            hash = 31 * hash + java.util.Arrays.hashCode(zone.bounds);
        }
        return hash;
    }

    /** 客户端每 tick 驱动：主线程队列 + 日志裁剪。 */
    public void tick() {
        mainQueue.drain(64, ex -> BuilderMod.LOGGER.warn("[建造] 客户端 MCP 任务异常", ex));
        checkPendingBounds();
        if (!terrainJobs.isEmpty()) terrainJobs.removeFirst().run();
        HeldItem wand = held();
        long now = System.currentTimeMillis();
        if (wand != null && wand.taskId() != null && !wand.taskId().isBlank()
                && !states.containsKey(wand.taskId()) && now-lastSync > 2000) {
            lastSync = now;
            PacketDistributor.sendToServer(new ModPackets.C2SAction(wand.taskId(), "sync", "{}"));
        }
    }

    /** 服务端应用坐标后会同步物品 NBT；每 tick 检查一次，成功就立刻回执给 Agent。 */
    private void checkPendingBounds() {
        PendingBounds pending = pendingBounds;
        if (pending == null) {
            return;
        }
        if (--pending.remainingTicks <= 0) {
            pendingBounds = null;
            JsonObject out = new JsonObject();
            out.addProperty("status", "pending");
            out.add("requestedBounds", Json.GSON.toJsonTree(pending.target));
            out.addProperty("hint", "已提交给服务端，但没等到物品同步；"
                    + "稍后用 get_context 复查 bounds 是否生效，生效前不要按该范围建模");
            pending.future.complete(out);
            return;
        }
        HeldItem held = held();
        if (held == null) {
            return;
        }
        if (!pending.taskId.equals(held.taskId())) {
            // 手杖被切换：不能拿别的任务的范围当成本任务的确认，直接回 pending 让 Agent 复查
            pendingBounds = null;
            JsonObject out = new JsonObject();
            out.addProperty("status", "pending");
            out.add("requestedBounds", Json.GSON.toJsonTree(pending.target));
            out.addProperty("hint", "手杖已切换到其它任务，无法在本地确认范围；"
                    + "切回该任务的手杖后用 get_context 复查 bounds");
            pending.future.complete(out);
            return;
        }
        if (held.bounds() == null) {
            return;
        }
        ClientState confirmed = states.get(pending.taskId);
        if (confirmed == null || confirmed.rootBounds()==null || !dimension().equals(confirmed.dimension)
                || !sameBounds(confirmed.rootBounds().toArray(),pending.target)
                || !sameBounds(held.bounds().toArray(), pending.target)) {
            return;
        }
        pendingBounds = null;
        JsonObject out = new JsonObject();
        out.addProperty("approved", true);
        out.add("bounds", Json.GSON.toJsonTree(pending.target));
        out.addProperty("volume", Bounds.fromArray(pending.target).volume());
        out.addProperty("note", "根区已同步，请用 get_context 核对当前聚焦区");
        pending.future.complete(out);
        logLine(pending.taskId, "范围已生效 " + describe(pending.target)
                + (pending.reason.isBlank() ? "" : "：" + pending.reason));
    }

    /** 只返回该任务自己的动作日志，避免不同 taskId 的日志串在一起。 */
    public List<ClientState.LogItem> snapshotLogs(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return new ArrayList<>();
        }
        ConcurrentLinkedDeque<ClientState.LogItem> queue = logsByTask.get(taskId);
        return queue == null ? new ArrayList<>() : new ArrayList<>(queue);
    }

    private void logLine(String taskId, String text) {
        if (taskId == null || taskId.isBlank()) {
            BuilderMod.LOGGER.info("[建造][本地 MCP] {}", text);
            return;
        }
        ClientState.LogItem item = new ClientState.LogItem();
        item.ts = System.currentTimeMillis();
        item.stage = "外部 Agent";
        item.level = "INFO";
        item.text = text;
        ConcurrentLinkedDeque<ClientState.LogItem> queue =
                logsByTask.computeIfAbsent(taskId, id -> new ConcurrentLinkedDeque<>());
        queue.addLast(item);
        while (queue.size() > 400) {
            queue.pollFirst();
        }
        BuilderMod.LOGGER.info("[建造][本地 MCP][{}] {}", shortId(taskId), text);
    }

    private static String shortId(String taskId) {
        return taskId.length() <= 8 ? taskId : taskId.substring(0, 8);
    }

    // ------------------------------------------------------------------
    // MCP 工具
    // ------------------------------------------------------------------

    private JsonObject callTool(String name, JsonObject args) {
        JsonObject invalid = baocup.builder.agent.ToolCatalog.validate(name, args);
        if (invalid != null) return invalid;
        if ("get_tool_help".equals(name)) return baocup.builder.agent.ToolCatalog.help(Json.str(args, "name", ""));
        if ("get_request_result".equals(name)) return mainQueue.lookup(args);
        boolean query = switch (name) {
            case "read_world", "survey_terrain", "get_build_status", "resume", "list_versions", "revert",
                    "list_regions", "create_region", "update_region", "delete_region", "focus_region",
                    "list_forbidden_zones", "create_forbidden", "delete_forbidden", "request_bounds",
                    "claim_bounds", "release_claim", "renew_claim", "list_claims" -> true;
            default -> false;
        };
        int timeout = "resume".equals(name) ? Math.max(60, BuilderConfig.mcpToolTimeoutSeconds())
                : query ? 20 : Math.max(30, BuilderConfig.mcpToolTimeoutSeconds());
        var ticket = mainQueue.submit(Json.str(args, "agentId", ""), timeout, future -> callWithDetail(name, args, future));
        try {
            JsonObject result = ticket.future.get(timeout, TimeUnit.SECONDS);
            mainQueue.forget(ticket);
            if (result != null) result.addProperty("_queueMicros",ticket.queueMicros);
            return result;
        } catch (TimeoutException e) {
            return ticket.timeout();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ticket.timeout();
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException e) {
            return ticket.result();
        }
    }

    /** 物品 UI 的局部预览：必要时先按当前区域分页恢复，再离屏渲染，不加载整个根工程。 */
    public void previewActiveRegion(String view, Consumer<JsonObject> callback) {
        Consumer<JsonObject> safe = result -> mainQueue.add(() -> callback.accept(result));
        mainQueue.add(() -> {
            HeldItem held = held();
            if (held == null) {
                safe.accept(error("请手持外部建造手杖再预览"));
                return;
            }
            Session session = sessionFor(held);
            if (session == null) {
                safe.accept(error("没有可预览的已同步区域"));
                return;
            }
            JsonObject captureArgs = new JsonObject();
            captureArgs.addProperty("view", view == null || view.isBlank() ? "ortho" : view);
            captureArgs.addProperty("reason", "物品 UI 局部预览");
            if (session.world.size() > 0) {
                CompletableFuture<JsonObject> capture = new CompletableFuture<>();
                submitTool("capture", captureArgs, capture);
                capture.whenComplete((result, throwable) -> safe.accept(throwable != null
                        ? error(throwable.getMessage()) : result));
                return;
            }
            JsonObject resumeArgs = new JsonObject();
            resumeArgs.addProperty("regionId", session.regionId);
            CompletableFuture<JsonObject> resumeFuture = new CompletableFuture<>();
            dispatch("resume", resumeArgs, resumeFuture);
            resumeFuture.whenComplete((result, throwable) -> {
                if (throwable != null) {
                    safe.accept(error(throwable.getMessage()));
                    return;
                }
                if (result.has("error")) {
                    safe.accept(result);
                    return;
                }
                Session loaded = sessions.get(held.taskId());
                if (loaded == null || !loaded.regionId.equals(session.regionId) || loaded.world.size() == 0) {
                    safe.accept(error("当前区域暂无可预览方块；请先由外部 Agent 建模或提交"));
                    return;
                }
                CompletableFuture<JsonObject> capture = new CompletableFuture<>();
                submitTool("capture", captureArgs, capture);
                capture.whenComplete((captured, captureError) -> safe.accept(captureError != null
                        ? error(captureError.getMessage()) : captured));
            });
        });
    }

    /** 物品 UI 的地形检测首页：完整扫描仍由外部 Agent 通过 nextCursor 分页推进。 */
    public CompletableFuture<JsonObject> scanActiveRegion(boolean root) {
        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        mainQueue.add(() -> {
            HeldItem held = held();
            if (held == null) {
                future.complete(error("请手持外部建造手杖再检测地形"));
                return;
            }
            JsonObject args = new JsonObject();
            if (root) {
                args.addProperty("root", true);
            } else {
                ClientState snapshot = states.get(held.taskId());
                args.addProperty("regionId", snapshot == null ? "root" : snapshot.activeRegionId);
            }
            args.addProperty("limit", 512);
            args.addProperty("scanBudget", 32768);
            sendQuery("read_world", args, future);
        });
        return future;
    }

    private void callWithDetail(String name, JsonObject args, CompletableFuture<JsonObject> future) {
        if (!agents.bound() && (args.has("agentId") || name.equals("agent_register")
                || name.equals("list_agents") || name.equals("list_claims"))) {
            if (Minecraft.getInstance().player == null || Minecraft.getInstance().level == null) {
                future.complete(error("请先进入玩家世界"));
                return;
            }
            CompletableFuture<JsonObject> identity = new CompletableFuture<>();
            identity.whenComplete((out, ex) -> {
                if (out == null || out.has("error")) {
                    future.complete(out == null ? error("无法同步世界身份 " + ex) : out);
                    return;
                }
                try {
                    boolean newSession = !agents.bound();
                    agents.bind(Json.str(out,"worldId",""), Json.str(out,"playerId",""));
                    if (newSession) for (String id : agents.taskIds()) {
                        PacketDistributor.sendToServer(new ModPackets.C2SAction(id, "sync", "{}"));
                    }
                    callWithDetail(name, args, future);
                } catch (RuntimeException failure) { future.complete(error("恢复代理身份失败 " + failure.getMessage())); }
            });
            sendQuery("session_info", new JsonObject(), identity);
            return;
        }
        String task = targetTask(args);
        ClientState state = task == null ? null : states.get(task);
        String owner = Json.str(args, "agentId", "") + "|" + task + "|"
                + (state == null ? "" : state.worldId + "|" + state.version + "|" + state.permissionVersion);
        if ("get_report".equals(name)) {
            future.complete(reports.page(owner, args));
            return;
        }
        String detail = Json.str(args, "detail", Json.bool(args, "compact", false) ? "summary" : "full");
        if (!Set.of("summary", "compact").contains(detail)) {
            dispatch(name, args, future);
            return;
        }
        CompletableFuture<JsonObject> original = new CompletableFuture<>();
        original.whenComplete((payload, ex) -> {
            try {
                if (ex != null || payload == null) { future.complete(error("无有效回执 " + ex)); return; }
                future.complete(reports.project(name, owner, payload));
            } catch (RuntimeException e) { future.complete(error(e.toString())); }
        });
        dispatch(name, args, original);
    }

    private void dispatch(String name, JsonObject args, CompletableFuture<JsonObject> future) {
        String task = targetTask(args);
        if (!"agent_register".equals(name) && unknownAgent(args, future)) return;
        if (pendingBounds!=null && pendingBounds.taskId.equals(task)
                && (MUTATING_TOOLS.contains(name) || Set.of("submit_build","resume","revert","clear_local").contains(name))) {
            JsonObject busy = error("正在同步根区，请等 get_context 确认后再操作");
            busy.addProperty("code","BUSY");
            busy.addProperty("retryAfterMs",500);
            future.complete(busy);
            return;
        }
        Session current = task == null ? null : sessions.get(task);
        if (current == null && task != null && states.containsKey(task) && !Set.of("get_capabilities",
                "agent_register", "agent_heartbeat", "renew_claim", "list_claims", "list_agents").contains(name)) {
            sessionFor(sessionHandle(task));
            current = sessions.get(task);
        }
        if (task != null && editing.contains(task) && !Set.of("agent_heartbeat", "renew_claim",
                "get_build_status", "list_claims", "list_agents").contains(name)) {
            JsonObject busy = error("本任务正在编辑或恢复，请稍后重试");
            busy.addProperty("code", "BUSY");
            busy.addProperty("retryAfterMs", 100);
            future.complete(busy);
            return;
        }
        boolean reclaim = false;
        if ("claim_bounds".equals(name) && current != null && hasUnsubmitted(current)) {
            ClientState state = states.get(task);
            ClientState.RegionItem area = state == null ? null : state.activeRegion();
            if (area != null && !"root".equals(area.parentId)) {
                String parent = area.parentId;
                area = state.safeRegions().stream().filter(r -> r.id.equals(parent)).findFirst().orElse(null);
            }
            reclaim = area != null && "root".equals(area.parentId)
                    && sameBounds(area.bounds, Json.GSON.fromJson(args.get("bounds"), int[].class));
            if (reclaim) args.addProperty("preserveFocus", true);
        }
        if (current != null && current.draft.pending != null && Set.of("focus_region", "create_region",
                "delete_region", "clear_local", "agent_leave", "request_bounds",
                "release_claim", "revert", "resume").contains(name)) {
            future.complete(error("存在未确认事务 " + current.draft.pending.header().commitId()));
            return;
        }
        if (task != null && (MUTATING_TOOLS.contains(name) || "submit_build".equals(name) || "resume".equals(name))) {
            if (current == null && states.containsKey(task)) current = sessionFor(sessionHandle(task));
            ClientState state = states.get(task);
            AgentRegistry.Slot agent = agents.byTask(task);
            if (state == null || !state.dimension.equals(dimension()) || current == null || current.draft.frozen
                    || !"resume".equals(name) && agent != null && !"ACTIVE".equals(agent.claimState)) {
                future.complete(error("请先同步选区、维度和认领，冻结草稿可用 export_draft 导出"));
                return;
            }
            editing.add(task);
            Session original = current;
            CompletableFuture<JsonObject> operation = new CompletableFuture<>();
            long revision = original.world.revision();
            operation.whenComplete((result, ex) -> {
                try {
                    if (ex != null || result == null) result = error("执行未完成 " + ex);
                    if (MUTATING_TOOLS.contains(name)) {
                        if (revision != original.world.revision()) persistDraft(original);
                        result.addProperty("revision", original.world.revision());
                    }
                } catch (RuntimeException failure) {
                    result = error("本地修改仍在内存，保存草稿失败 " + failure.getMessage());
                } finally {
                    editing.remove(task);
                }
                future.complete(result);
            });
            runTool(name, args, operation);
            return;
        }
        if (current != null && hasUnsubmitted(current) && ("claim_bounds".equals(name) && !reclaim
                || "release_claim".equals(name) || "update_region".equals(name) && args.has("bounds")
                || "revert".equals(name) && Json.bool(args, "confirm", false))) {
            future.complete(error("存在未提交改动，请先提交或导出后 clear_local"));
            return;
        }
        runTool(name, args, future);
    }

    private void advanceRoute(Session session, long revision, baocup.builder.agent.Walkability search,
                              CompletableFuture<JsonObject> future) {
        try {
            if (sessions.get(session.taskId) != session || session.draft.frozen || revision != session.world.revision()
                    || !dimension().equals(session.dimension)) {
                future.complete(error("通行检查期间草稿已变化"));
            } else if (search.advance(System.nanoTime() + 2_000_000)) {
                JsonObject result = search.report();
                result.addProperty("source", "draft");
                result.addProperty("revision", revision);
                future.complete(result);
            } else terrainJobs.addLast(() -> advanceRoute(session, revision, search, future));
        } catch (RuntimeException ex) { future.complete(error(ex.toString())); }
    }

    private void runTool(String name, JsonObject args, CompletableFuture<JsonObject> future) {
        try {
            switch (name) {
                case "get_capabilities" -> {
                    var info = baocup.builder.agent.ToolCatalog.capabilities();
                    String task = targetTask(args);
                    ClientState state = task == null ? null : states.get(task);
                    info.addProperty("maxConcurrentAgents", BuilderConfig.maxConcurrentAgents());
                    info.addProperty("maxLocalVoxelsPerAgent", BuilderConfig.maxLocalVoxelsPerAgent());
                    info.addProperty("agentMaxBlocksPerCall", BuilderConfig.agentMaxBlocksPerCall());
                    info.addProperty("agentMaxCellsPerCall", BuilderConfig.agentMaxCellsPerCall());
                    info.addProperty("agentMaxReadBlocks", BuilderConfig.agentMaxReadBlocks());
                    info.addProperty("visionMaxImages", BuilderConfig.visionMaxImages());
                    info.addProperty("claimLeaseSeconds",BuilderConfig.claimLeaseSeconds());
                    info.addProperty("maxLoadedWorldBlocks", BuilderConfig.maxLoadedWorldBlocks());
                    info.addProperty("serverConfirmed", state != null);
                    info.addProperty("pendingCapacity", state == null ? BuilderConfig.maxPendingSubmitBlocks() : state.pendingCapacity);
                    if (state != null) info.addProperty("archiveEnabled", state.archiveEnabled);
                    future.complete(info);
                }
                case "agent_register" -> agentRegister(args, future);
                case "agent_heartbeat" -> agentHeartbeat(args, future);
                case "agent_leave" -> agentLeave(args, future);
                case "list_agents" -> future.complete(listAgents());
                case "get_context" -> future.complete(context(args));
                case "request_bounds" -> requestBounds(args, future);
                case "submit_build" -> submitBuild(args, future);
                case "resume" -> resume(args, future);
                case "export_draft" -> future.complete(exportDraft(args));
                case "resend_missing" -> resendMissing(args, future);
                case "submit_admission" -> {
                    if (!args.has("requestedBlocks") && !args.has("blocks")) {
                        String task = targetTask(args);
                        Session local = task == null ? null : sessions.get(task);
                        if (local != null) args.addProperty("requestedBlocks", Draft.diff(
                                local.draft.baseline, local.world.snapshot()).size());
                    }
                    sendQuery(name, args, future);
                }
                case "focus_region", "create_region", "delete_region" -> {
                    // 这三个动作都可能切换聚焦并卸载旧局部会话，未提交的建模不能静默丢掉
                    if (!focusSwitchBlocked(name, args, future)) {
                        sendQuery(name, args, future);
                    }
                }
                case "claim_bounds" -> {
                    // 认领成功后把 claimId 记进身份表，后续续租/释放不必再传
                    CompletableFuture<JsonObject> relay = new CompletableFuture<>();
                    relay.whenComplete((result, err) -> {
                        if (result != null && result.has("claimId")) {
                            AgentRegistry.Slot slot = agents.get(Json.str(args, "agentId", ""));
                            if (slot != null) {
                                slot.claimId = Json.str(result, "claimId", "");
                            }
                        }
                        future.complete(result == null ? error("认领没有回执") : result);
                    });
                    sendQuery("claim_bounds", args, relay);
                }
                case "list_claims" -> {
                    // 认领板是全局的：没带 agentId 又没拿手杖时，借任一在线 Agent 的任务路由
                    if (targetTask(args) == null && !agents.all().isEmpty()) {
                        args.addProperty("agentId", agents.all().iterator().next().agentId);
                    }
                    sendQuery("list_claims", args, future);
                }
                case "release_claim", "renew_claim",
                        "read_world", "survey_terrain", "ground_columns", "load_world", "resolve_commit",
                        "review_build", "set_project_plan",
                        "get_build_status", "reconcile", "list_versions", "revert",
                        "list_regions", "update_region",
                        "list_forbidden_zones", "create_forbidden", "delete_forbidden"
                        -> sendQuery(name, args, future);
                case "build_component" -> buildComponent(args, future);
                case "replay_intents" -> replayIntents(args, future);
                case "clear_local" -> clearLocal(args, future);
                case "capture" -> {
                    if ("world".equalsIgnoreCase(Json.str(args, "mode", "session"))) {
                        captureWorld(args, future);
                    } else {
                        submitTool(name, args, future);
                    }
                }
                case "remove_blocks" -> {
                    if ("world".equalsIgnoreCase(Json.str(args, "scope", "session"))) {
                        removeWorld(args, future);
                    } else {
                        submitTool(name, args, future);
                    }
                }
                case "check_access" -> {
                    if ("world".equals(Json.str(args, "mode", "world"))) {
                        sendQuery(name, args, future);
                    } else {
                        String task = targetTask(args);
                        Session session = task == null ? null : sessions.get(task);
                        if (session == null || session.draft.frozen || !dimension().equals(session.dimension)) {
                            future.complete(error("没有可检查的草稿"));
                            return;
                        }
                        var overlay = new HashMap<>(session.world.snapshot());
                        for (var v : Draft.diff(session.draft.baseline, overlay)) {
                            overlay.put(VoxelWorld.key(v.x(), v.y(), v.z()), v);
                        }
                        var search = new baocup.builder.agent.Walkability(Minecraft.getInstance().level,
                                states.get(task).rootBounds(), overlay, args);
                        advanceRoute(session, session.world.revision(), search, future);
                    }
                }
                case "validate_build" -> {
                    String task = targetTask(args);
                    Session session = task == null ? null : sessions.get(task);
                    if (session == null || session.draft.frozen || !dimension().equals(session.dimension)) {
                        future.complete(error("当前区域没有可验证的草稿，或权限已变化"));
                        return;
                    }
                    Map<Long, VoxelWorld.Voxel> touched = new LinkedHashMap<>(session.world.snapshot());
                    var delta = Draft.diff(session.draft.baseline, touched);
                    // 被 erase 移出稀疏表的已确认坐标也属于显式清除，仍须做权限校验。
                    for (var voxel : delta) touched.put(VoxelWorld.key(voxel.x(), voxel.y(), voxel.z()), voxel);
                    long revision = session.world.revision();
                    var context = new DraftValidation(task,session.regionId,session.bounds,session.forbiddenZones,
                            List.copyOf(session.intents),revision,session.draft.version,session.permissionVersion,delta.size());
                    var scan = new StructureCheck.AnchorScan(touched, StructureCheck.live(Minecraft.getInstance().level));
                    terrainJobs.addLast(new Runnable() {
                        private boolean stale() {
                            return sessions.get(task) != session || session.draft.frozen
                                    || session.world.revision() != revision || session.draft.version != context.baseVersion();
                        }
                        @Override public void run() {
                            try {
                                if (stale() || !dimension().equals(session.dimension)) {
                                    future.complete(error("采集支撑时草稿或维度发生变化，请重新检查"));
                                } else if (!scan.advance(System.nanoTime() + 2_000_000L)) {
                                    terrainJobs.addLast(this);
                                } else {
                                    var anchors = scan.result();
                                    poolFor(task).execute(() -> {
                                        try {
                                            var result = context.evaluate(args, touched, anchors);
                                            if (stale()) {
                                                result.addProperty("valid", false);
                                                result.addProperty("error", "校验期间草稿发生变化，请重新检查");
                                            }
                                            future.complete(result);
                                        } catch (Exception e) { future.complete(error("几何校验异常 " + e)); }
                                    });
                                }
                            } catch (Exception e) { future.complete(error("支撑采集异常 " + e)); }
                        }
                    });
                }
                default -> submitTool(name, args, future);
            }
        } catch (Exception e) {
            future.complete(error(e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }

    /**
     * 切换聚焦会卸载旧的局部体素会话，未提交的建模会静默丢失。与 request_bounds 一致：
     * 有未提交增量且本次动作确实会改变聚焦时先拒绝，force=true 切换会先保存原草稿。
     * 返回 true 表示已拦下并回执，调用方不要再发查询。
     */
    private boolean focusSwitchBlocked(String name, JsonObject args, CompletableFuture<JsonObject> future) {
        String taskId = targetTask(args);
        if (taskId == null) {
            return false;
        }
        Session session = sessions.get(taskId);
        if (session == null) {
            return false;
        }
        if (!hasUnsubmitted(session)) {
            return false;
        }
        ClientState state = states.get(taskId);
        String current = state == null ? session.regionId : state.activeRegionId;
        boolean switches;
        if ("create_region".equals(name)) {
            switches = Json.bool(args, "focus", true);
        } else if ("delete_region".equals(name)) {
            // 删掉当前聚焦区或它的任一祖先，都会让聚焦回退到父级
            String target = Json.str(args, "id", current);
            switches = target.equals(current) || isAncestor(state, target, current);
        } else {
            String target = Json.bool(args, "root", false) ? "root" : Json.str(args, "id", current);
            switches = !target.equals(current);
        }
        if (!switches) {
            return false;
        }
        if (Json.bool(args, "force", false) && !name.equals("delete_region")) {
            // 先确保快照可找回，切回原区域时仍可继续编辑；清空必须显式 clear_local。
            persistDraft(session);
            sessions.remove(taskId, session);
            return false;
        }
        future.complete(error("当前聚焦区还有未提交的建模改动（本地 " + session.world.size()
                + " 格，上次提交 " + session.draft.baseline.size() + " 格）；请先处置当前草稿。"
                + "正确顺序：submit_build 并核对事务终态 → get_build_status 等到 done → update_region 标记 DONE/100"
                + " → 再 focus_region 切下一区。确实要放弃请先 clear_local(force=true)"));
        return true;
    }

    /** ancestor 是否为 regionId 的祖先（沿 parentId 上溯）。 */
    private boolean isAncestor(ClientState state, String ancestor, String regionId) {
        if (state == null || ancestor == null || ancestor.isBlank()) {
            return false;
        }
        String cursor = regionId;
        for (int guard = 0; guard < 256 && cursor != null && !cursor.isBlank(); guard++) {
            String parent = null;
            for (ClientState.RegionItem region : state.safeRegions()) {
                if (region.id.equals(cursor)) {
                    parent = region.parentId;
                    break;
                }
            }
            if (parent == null || parent.isBlank()) {
                return false;
            }
            if (parent.equals(ancestor)) {
                return true;
            }
            cursor = parent;
        }
        return false;
    }

    /**
     * 解析本次调用作用于哪个建造任务：显式 agentId 优先（多 Agent 并行），
     * 否则回退到玩家手持手杖（单人旧链路，保持兼容）。
     */
    private String targetTask(JsonObject args) {
        String agentId = Json.str(args, "agentId", "");
        if (!agentId.isBlank()) {
            AgentRegistry.Slot slot = agents.get(agentId);
            if (slot != null) {
                agents.touch(agentId);
                return slot.taskId;
            }
            return null;
        }
        HeldItem held = held();
        return held == null ? null : held.taskId();
    }

    /** agentId 写了但查不到时统一报错，避免静默落到手杖任务上。 */
    private boolean unknownAgent(JsonObject args, CompletableFuture<JsonObject> future) {
        String agentId = Json.str(args, "agentId", "");
        if (!agentId.isBlank() && agents.get(agentId) == null) {
            future.complete(error("未知 agentId：" + agentId + "；先调用 agent_register 注册，"
                    + "或用 list_agents 查看在线 Agent"));
            return true;
        }
        return false;
    }

    /**
     * 注册一个 Agent，按配置限制新身份数量。
     * 留空 taskId 新建专属任务；传 taskId 则独占复用手杖已建立的任务（已被占用则拒绝）。
     */
    private void agentRegister(JsonObject args, CompletableFuture<JsonObject> future) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            future.complete(error("请先进入一个世界再注册 Agent"));
            return;
        }
        String attachTask = Json.str(args, "taskId", "");
        boolean attached = !attachTask.isBlank();
        String rawName = Json.str(args, "name", "").trim();
        String agentName = rawName.isBlank() ? "agent" : rawName;
        boolean existed = agents.all().stream().anyMatch(a -> a.name.equals(agentName)
                && a.attached == attached && (!attached || a.taskId.equals(attachTask)));
        if (!existed && attached && agents.taskTaken(attachTask)) {
            future.complete(error("该任务已被其它代理占用"));
            return;
        }
        AgentRegistry.Slot slot = agents.register(agentName, attachTask, attached);
        if (slot == null) {
            future.complete(error(agents.size() >= BuilderConfig.maxConcurrentAgents()
                    ? "并发 Agent 已达上限 " + BuilderConfig.maxConcurrentAgents()
                            + "（准入控制，防止多路大体量本地世界压崩客户端）。"
                            + "请等其它 Agent agent_leave 后再注册，或调高 limits.maxConcurrentAgents"
                    : "该任务刚被其它 Agent 抢占，请重试或留空 taskId 新建"));
            return;
        }
        JsonObject request = new JsonObject();
        request.addProperty("agentId", slot.agentId);
        request.addProperty("attached", slot.attached);
        HeldItem held = held();
        if (!attached && held != null && held.bounds() != null) request.addProperty("sourceTaskId", held.taskId());
        CompletableFuture<JsonObject> registration = new CompletableFuture<>();
        registration.whenComplete((out, ex) -> {
            if (out == null || out.has("error")) {
                if (!existed && out != null && "PERMISSION_DENIED".equals(Json.str(out,"code",""))) {
                    try { agents.leave(slot.agentId); }
                    catch (RuntimeException failure) { future.complete(error("回退身份失败 " + failure.getMessage())); return; }
                }
                future.complete(out == null ? error("注册状态未知 " + ex) : out);
                return;
            }
            out.addProperty("agentId", slot.agentId);
            out.addProperty("agentName", slot.name);
            out.addProperty("attached", slot.attached);
            out.addProperty("onlineAgents", agents.size());
            out.addProperty("next", "claim_bounds");
            future.complete(out);
        });
        sendQuery("register_agent", request, registration);
    }

    /** 心跳：刷新本地活跃时间，并顺带续租认领（有认领时）。 */
    private void agentHeartbeat(JsonObject args, CompletableFuture<JsonObject> future) {
        String agentId = Json.str(args, "agentId", "");
        AgentRegistry.Slot slot = agents.get(agentId);
        if (slot == null) {
            future.complete(error("未知 agentId：" + agentId + "；先调用 agent_register"));
            return;
        }
        agents.touch(agentId);
        if (slot.claimId.isBlank()) {
            JsonObject out = new JsonObject();
            out.addProperty("agentId", agentId);
            out.addProperty("alive", true);
            out.addProperty("hint", "还没有认领选区；调用 claim_bounds 后才需要续租");
            future.complete(out);
            return;
        }
        sendQuery("renew_claim", args, future);
    }

    /** 注销：释放该 Agent 的全部认领，腾出空间给排队者，并清掉本地会话。 */
    private void agentLeave(JsonObject args, CompletableFuture<JsonObject> future) {
        String agentId = Json.str(args, "agentId", "");
        AgentRegistry.Slot slot = agents.get(agentId);
        if (slot == null) {
            future.complete(error("未知 agentId：" + agentId));
            return;
        }
        if (hasUnsubmitted(sessions.get(slot.taskId)) && !Json.bool(args, "force", false)) {
            future.complete(error("该 Agent 还有未提交的建模改动；先 submit_build 并核对事务终态，"
                    + "或传 force=true 明确放弃后再注销"));
            return;
        }
        CompletableFuture<JsonObject> relay = new CompletableFuture<>();
        relay.whenComplete((result, err) -> {
            if (result == null || result.has("error")) {
                future.complete(result == null ? error("释放未确认") : result);
                return;
            }
            try {
                Session current = sessions.get(slot.taskId);
                if (current != null && Json.bool(args, "force", false)) {
                    // 删除失败时仍保留会话与身份，允许导出或再次处理。
                    java.nio.file.Files.deleteIfExists(dataPath(current, "drafts", ".json.gz"));
                }
                agents.leave(agentId);
                sessions.remove(slot.taskId);
            } catch (RuntimeException | java.io.IOException failure) {
                future.complete(error("服务端已释放，本地注销失败 " + failure.getMessage()));
                return;
            }
            JsonObject out = new JsonObject();
            out.addProperty("left", true);
            out.addProperty("agentId", agentId);
            out.addProperty("taskId", slot.taskId);
            out.addProperty("onlineAgents", agents.size());
            if (result != null) {
                out.add("claimRelease", result);
            }
            out.addProperty("hint", "已注销并释放认领；已提交的方块留在世界里，"
                    + "接手的 Agent 用 resume 载入继续建");
            future.complete(out);
        });
        args.addProperty("leaving", true);
        sendQuery("release_claim", args, relay);
    }

    private JsonObject listAgents() {
        JsonObject out = new JsonObject();
        JsonArray array = new JsonArray();
        long now = System.currentTimeMillis();
        for (AgentRegistry.Slot slot : agents.all()) {
            JsonObject one = new JsonObject();
            one.addProperty("agentId", slot.agentId);
            one.addProperty("agentName", slot.name);
            one.addProperty("taskId", slot.taskId);
            one.addProperty("attached", slot.attached);
            one.addProperty("claimId", slot.claimId);
            one.addProperty("idleSeconds", Math.max(0, (now - slot.lastSeen) / 1000));
            Session session = sessions.get(slot.taskId);
            one.addProperty("localBlocks", session == null ? 0 : session.world.size());
            one.addProperty("pendingChanges", hasUnsubmitted(session));
            array.add(one);
        }
        out.add("agents", array);
        out.addProperty("total", agents.size());
        out.addProperty("maxConcurrentAgents", BuilderConfig.maxConcurrentAgents());
        out.addProperty("note", "每个代理使用独立任务与本地草稿，提交需要有效认领");
        return out;
    }

    private JsonObject context(JsonObject args) {
        String taskId = targetTask(args);
        JsonObject out = new JsonObject();
        AgentRegistry.Slot slot = agents.byTask(taskId);
        if (slot != null) {
            out.addProperty("agentId", slot.agentId);
            out.addProperty("agentName", slot.name);
            out.addProperty("claimId", slot.claimId);
            out.addProperty("claimState", slot.claimState);
        }
        out.addProperty("onlineAgents", agents.size());
        if (taskId == null) {
            out.addProperty("held", false);
            out.addProperty("hint", "多 Agent：先 agent_register 取得 agentId，再 claim_bounds 认领选区；"
                    + "单人旧链路：让玩家手持「外部建造手杖」后再调用");
            return out;
        }
        out.addProperty("held", held() != null && taskId.equals(held().taskId()));
        out.addProperty("taskId", taskId);
        ClientState state = states.get(taskId);
        HeldItem held = held();
        Bounds bounds = state != null ? state.activeBounds()
                : (held != null && taskId.equals(held.taskId()) ? held.bounds() : null);
        if (state != null) {
            out.addProperty("worldId", state.worldId);
            out.addProperty("projectId", state.projectId);
            out.addProperty("permissionVersion", state.permissionVersion);
            out.addProperty("version", state.version);
            out.addProperty("dimension", state.dimension);
            out.addProperty("archiveEnabled", state.archiveEnabled);
            out.addProperty("pendingCapacity", state.pendingCapacity);
            out.addProperty("activeRegionId", state.activeRegionId);
            out.addProperty("regionCount", state.safeRegions().size());
            out.addProperty("forbiddenZoneCount", state.safeForbiddenZones().size());
            ClientState.RegionItem active = state.activeRegion();
            if (active != null) {
                out.add("activeRegion", Json.GSON.toJsonTree(active));
            }
            if (state.rootBounds() != null) {
                out.add("rootBounds", Json.GSON.toJsonTree(state.rootBounds().toArray()));
            }
        }
        if (bounds != null) {
            out.add("bounds", Json.GSON.toJsonTree(bounds.toArray()));
            out.addProperty("scope", "activeRegion");
            out.addProperty("volume", bounds.volume());
            // 聚焦区域中心与四角的真实地表高度：贴地建筑不要再靠猜
            int[] xs = {(int) (((long) bounds.x1 + bounds.x2) / 2), bounds.x1, bounds.x2};
            int[] zs = {(int) (((long) bounds.z1 + bounds.z2) / 2), bounds.z1, bounds.z2};
            JsonArray samples = new JsonArray();
            int lowest = Integer.MAX_VALUE;
            for (int x : xs) {
                for (int z : zs) {
                    int y = state != null && !state.dimension.equals(dimension()) ? Integer.MIN_VALUE : sampleGroundY(x, z);
                    if (y == Integer.MIN_VALUE) {
                        samples.add(com.google.gson.JsonNull.INSTANCE);
                    } else {
                        samples.add(y);
                        lowest = Math.min(lowest, y);
                    }
                }
            }
            out.add("groundSamples", samples);
            if (lowest != Integer.MAX_VALUE) {
                out.addProperty("groundY", lowest);
            }
            out.addProperty("terrainHint", "groundSamples 只是几个采样点，不足以据此规划："
                    + "动工前先调 survey_terrain 拿高度图 / 坡度 / 水域植被 / 可建台地，"
                    + "再决定建筑如何与地形结合（分层落地、台阶地基、嵌岩或悬挑）");
        } else {
            out.addProperty("hint", slot != null
                    ? "还没有选区：调用 claim_bounds 认领一块空间（被占可 wait=true 排队）"
                    : "还没有选区：可让玩家左键两次 / GUI 手动输入，或调用 request_bounds 由你设定");
        }
        Session session = sessions.get(taskId);
        out.addProperty("localBlocks", session == null ? 0 : session.world.size());
        out.addProperty("localCaptures", session == null ? 0 : session.captures.size());
        out.addProperty("submitCount", session == null ? 0 : session.draft.confirmed);
        out.addProperty("pendingDelta", session == null ? 0
                : Draft.diff(session.draft.baseline, session.world.snapshot()).size());
        if (session != null) {
            out.addProperty("revision", session.world.revision());
            out.addProperty("frozen", session.draft.frozen);
            if (!session.intentProblem.isBlank()) out.addProperty("intentProblem",session.intentProblem);
            if (session.draft.pending != null) out.addProperty("commitId", session.draft.pending.header().commitId());
        }
        out.addProperty("pendingChanges", hasUnsubmitted(session));
        out.addProperty("note", "几何编译与渲染都在本地且只针对当前区域；submit_build 只提交相对上次的变化，"
                + "本地删除会以 minecraft:air 传播，提交后可在当前区域继续加建");
        return out;
    }

    /** 向服务端发一次查询，等待 S2CQueryResult 回包；超时由 callTool 统一处理。 */
    private void sendQuery(String query, JsonObject args, CompletableFuture<JsonObject> future) {
        String taskId = query.equals("session_info") ? "session" : targetTask(args);
        if (taskId == null) {
            String agentId = Json.str(args, "agentId", "");
            future.complete(error(agentId.isBlank()
                    ? "请让玩家手持「外部建造手杖」，或先 agent_register 取得 agentId 后再查询"
                    : "未知 agentId：" + agentId + "；先调用 agent_register 注册"));
            return;
        }
        // 认领类查询要带 Agent 名字，从身份表补齐，省得每个调用方重复传
        AgentRegistry.Slot slot = agents.byTask(taskId);
        if (slot != null && !args.has("agentName")) {
            args.addProperty("agentName", slot.name);
        }
        String requestId = "q" + querySeq.incrementAndGet();
        String body = Json.GSON.toJson(args);
        if (body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 30_000) {
            future.complete(error("单次查询超过传输上限，请缩小参数或分页"));
            return;
        }
        pendingQueries.put(requestId, future);
        queryTasks.put(requestId,taskId);
        future.orTimeout(Math.max(60, BuilderConfig.mcpToolTimeoutSeconds()), TimeUnit.SECONDS);
        future.whenComplete((result, error) -> {
            pendingQueries.remove(requestId);
            queryTasks.remove(requestId);
            partialQueryResults.remove(requestId);
            expectedSeq.remove(requestId);
            // 跟踪认领状态：排队时客户端就拦下提交，避免服务端静默拒收而回执却报 submitted
            if (slot != null && "renew_claim".equals(query) && (result == null || result.has("error"))) {
                slot.claimState = "UNKNOWN";
            }
        });
        PacketDistributor.sendToServer(new ModPackets.C2SQuery(
                taskId, requestId, query, body));
    }

    /** 分块结果按 requestId 和序号校验，缺块、乱码、任务不符均不能作为成功回执。 */
    public void onQueryResult(ModPackets.S2CQueryResult payload) {
        if (payload == null) return;
        mainQueue.add(() -> receiveResult(payload));
    }

    private void receiveResult(ModPackets.S2CQueryResult payload) {
        String id = payload.requestId();
        CompletableFuture<JsonObject> future = pendingQueries.get(id);
        if (future == null && id.startsWith("q")) return;
        try {
            if (payload.seq() != expectedSeq.getOrDefault(id, 0)) throw new IllegalStateException("查询回包缺片");
            if (!payload.last()) {
                partialQueryResults.computeIfAbsent(id, k -> new StringBuilder()).append(payload.json());
                expectedSeq.put(id, payload.seq() + 1);
                return;
            }
            StringBuilder prefix = partialQueryResults.remove(id);
            expectedSeq.remove(id);
            String full = prefix == null ? payload.json() : prefix.append(payload.json()).toString();
            JsonObject json = Json.GSON.fromJson(full, JsonObject.class);
            if (json == null) throw new IllegalArgumentException("空回包");
            String query = Json.str(json, "query", "");
            if (query.equals("commit_receipt")) {
                if (!id.equals(Json.str(json, "commitId", ""))) throw new IllegalArgumentException("回执事务标识错位");
                acknowledge(json);
                return;
            }
            if (future == null) return;
            if (!id.equals(Json.str(json, "requestId", ""))
                    || !Json.str(json, "taskId", "").equals(queryTasks.get(id))) {
                throw new IllegalArgumentException("请求或任务标识错位");
            }
            if (query.equals("get_build_status") || query.equals("resolve_commit")) acknowledge(json);
            AgentRegistry.Slot slot = agents.byTask(queryTasks.get(id));
            if (slot != null && !json.has("error") && (query.equals("release_claim")
                    || (query.equals("claim_bounds") || query.equals("renew_claim")) && json.has("state"))) {
                String claim = query.equals("release_claim") ? "" : Json.str(json, "claimId", "");
                String state = query.equals("release_claim") ? "" : Json.str(json, "state", "UNKNOWN");
                if (!claim.equals(slot.claimId) || !state.equals(slot.claimState)) {
                    slot.claimId = claim;
                    slot.claimState = state;
                    try { agents.persist(); }
                    catch (RuntimeException failure) {
                        slot.claimState = "UNKNOWN";
                        json.addProperty("error", "服务端操作已完成，本地租约记录未保存，请复核 " + failure.getMessage());
                        json.addProperty("code", "IO_ERROR");
                    }
                }
            }
            future.complete(json);
        } catch (RuntimeException ex) {
            partialQueryResults.remove(id);
            expectedSeq.remove(id);
            if (future != null) future.complete(error("无效响应 " + ex.getMessage()));
        }
    }

    private void acknowledge(JsonObject result) {
        String task = Json.str(result, "taskId", "");
        Session session = sessions.get(task);
        if (session == null || !session.draft.acknowledge(result)) return;
        ClientState state = states.get(task);
        if (state != null && Json.bool(result, "done", false)) {
            state.version = Math.max(state.version, session.draft.version);
        }
        if (!editing.contains(task)) {
            try { persistDraft(session); }
            catch (RuntimeException ex) {
                session.draft.frozen = true;
                logLine(task, "确认后草稿同步失败，已冻结 " + ex.getMessage());
            }
        }
        logLine(task, "提交 " + Json.str(result, "commitId", "") + " " + Json.str(result, "phase", ""));
    }

    private void resume(JsonObject args, CompletableFuture<JsonObject> future) {
        String task = targetTask(args);
        Session original = sessionFor(sessionHandle(task));
        ClientState state = task == null ? null : states.get(task);
        if (original == null || state == null || hasUnsubmitted(original) || original.draft.frozen) {
            future.complete(error("恢复需要当前区域的干净会话，请先导出或处置未确认的改动"));
            return;
        }
        if (args.has("cursor") || Json.integer(args, "offset", 0) != 0
                || !Json.str(args, "regionId", original.regionId).equals(original.regionId)) {
            future.complete(error("请先聚焦目标区域。resume 从首页自动验证并装入全部页"));
            return;
        }
        Session temporary = new Session(task, original.regionId, original.bounds, state);
        temporary.intents.addAll(original.intents);
        temporary.intentProblem = original.intentProblem;
        JsonObject request = args.deepCopy();
        request.addProperty("regionId", original.regionId);
        request.addProperty("version", Json.integer(args, "version", state.version));
        request.addProperty("mode", Json.str(args, "mode", "archive"));
        resumePage(original, temporary, request, future, -1, "", original.world.revision(), state.version);
    }

    private void resumePage(Session original, Session temporary, JsonObject request, CompletableFuture<JsonObject> future,
                            int expectedTotal, String expectedSource, long revision, int head) {
        String task = original.taskId;
        CompletableFuture<JsonObject> page = new CompletableFuture<>();
        page.whenComplete((json, err) -> {
            try {
                if (err != null || json == null) throw new IllegalStateException("恢复请求中断");
                if (json.has("error")) { future.complete(json); return; }
                ClientState current = states.get(task);
                int total = Json.integer(json, "total", -1);
                String source = Json.str(json, "source", "");
                if (!task.equals(targetTask(request)) || sessions.get(task) != original || current == null
                        || current.version != head || original.world.revision() != revision || hasUnsubmitted(original)
                        || original.draft.frozen || !task.equals(Json.str(json, "taskId", ""))
                        || !original.regionId.equals(Json.str(json, "regionId", ""))
                        || !current.worldId.equals(Json.str(json, "worldId", ""))
                        || !current.permissionVersion.equals(Json.str(json, "permissionVersion", ""))
                        || !sameBounds(original.bounds.toArray(), Json.GSON.fromJson(json.get("bounds"), int[].class))
                        || head != Json.integer(json, "headVersion", -1)
                        || Json.integer(request, "version", -1) != Json.integer(json, "version", -2)
                        || !Json.str(request, "mode", "").equals(Json.str(json, "mode", ""))
                        || source.isBlank() || total < 0 || total > BuilderConfig.maxLocalVoxelsPerAgent()
                        || expectedTotal >= 0 && (expectedTotal != total || !expectedSource.equals(source))
                        || temporary.world.size() != Json.integer(json, "offset", -1)) {
                    throw new IllegalStateException("恢复期间身份、范围、版本、来源或数量不一致");
                }
                if (Json.bool(json, "truncated", true) || Json.integer(json, "unloadedColumns", -1) != 0) {
                    json.remove("blocks");
                    json.addProperty("error", "恢复覆盖不完整，原草稿未改变");
                    future.complete(json);
                    return;
                }
                var write = new VoxelWorld.WriteResult();
                JsonArray blocks = json.getAsJsonArray("blocks");
                for (JsonElement element : blocks) {
                    JsonArray row = element.getAsJsonArray();
                    Placement p = new CommitProtocol.Entry(row.get(0).getAsInt(), row.get(1).getAsInt(),
                            row.get(2).getAsInt(), row.get(3).getAsString()).placement();
                    temporary.world.write(write, p.x, p.y, p.z, p.block, p.state, false);
                }
                if (!write.rejections.isEmpty() || write.placed != blocks.size()
                        || temporary.world.size() != Json.integer(json, "nextOffset", -1)) {
                    throw new IllegalStateException("存在拒收或重复坐标");
                }
                if (Json.bool(json, "hasMore", false)) {
                    if (blocks.isEmpty() || !json.has("nextCursor")) throw new IllegalStateException("分页无进展");
                    JsonObject next = request.deepCopy();
                    next.addProperty("offset", temporary.world.size());
                    next.add("cursor", json.get("nextCursor"));
                    resumePage(original, temporary, next, future, total, source, revision, head);
                    return;
                }
                if (temporary.world.size() != total) throw new IllegalStateException("末页不完整");
                int version = Json.integer(json, "version", -1);
                temporary.draft.baseline(temporary.world.snapshot(), temporary.world.revision(), version);
                temporary.draft.frozen = version != head;
                if (!sessions.replace(task, original, temporary)) throw new IllegalStateException("原会话已变化");
                json.remove("blocks");
                json.addProperty("resumed", total);
                json.addProperty("readOnly", temporary.draft.frozen);
                future.complete(json);
            } catch (RuntimeException ex) {
                future.complete(error("停止恢复，原草稿未改变 " + ex.getMessage()));
            }
        });
        if (!task.equals(targetTask(request))) page.complete(error("恢复身份已改变"));
        else sendQuery("resume", request, page);
    }

    /**
     * 为目标任务构造会话入口。Agent 任务没有手杖物品，范围取服务端同步下来的聚焦区；
     * 手杖任务仍走原路径，保持旧行为不变。
     */
    private HeldItem sessionHandle(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return null;
        }
        HeldItem held = held();
        if (held != null && taskId.equals(held.taskId())) {
            return held;
        }
        ClientState state = states.get(taskId);
        return new HeldItem(taskId, state == null ? null : state.activeBounds(), dimension());
    }

    private Session sessionFor(HeldItem held) {
        if (held == null || held.taskId() == null) {
            return null;
        }
        ClientState state = states.get(held.taskId());
        Bounds bounds = state == null ? held.bounds() : state.activeBounds();
        if (bounds == null) {
            return null;
        }
        String regionId = state == null ? "root" : state.activeRegionId;
        Session current = sessions.get(held.taskId());
        if (current != null && (current.draft.frozen || state != null && !current.matches(state)
                || !current.dimension.equals(dimension()))) return null;
        if (current == null) {
            current = new Session(held.taskId(), regionId, bounds, state);
            if (state != null) {
                restoreDraft(current, state);
                current.intents.addAll(loadIntents(current));
            }
            sessions.put(held.taskId(), current);
            logLine(held.taskId(), "建立局部会话 " + regionId + "，范围 " + bounds.display()
                    + (current.intents.isEmpty() ? "" : "，恢复意图 " + current.intents.size() + " 条"));
        }
        return current;
    }

    private record Backup(String world, String task, String project, String region, String dimension, String permission, int[] bounds,
                          int version, long revision, Map<Long, VoxelWorld.Voxel> baseline,
                          Map<Long, VoxelWorld.Voxel> current, Draft.Pending pending) {}

    private static Path dataPath(Session session, String kind, String suffix) {
        return Minecraft.getInstance().gameDirectory.toPath().resolve("config/agentcraft").resolve(kind)
                .resolve(AtomicFiles.id(session.worldId)).resolve(AtomicFiles.id(session.projectId))
                .resolve(AtomicFiles.id(session.taskId)).resolve(AtomicFiles.id(session.regionId) + suffix);
    }

    private static void persistDraft(Session session) {
        if (session.worldId.isBlank()) return;
        Path file = dataPath(session, "drafts", ".json.gz");
        synchronized (session.draft) {
            if (!session.draft.dirty(session.world)) {
                try { java.nio.file.Files.deleteIfExists(file); }
                catch (java.io.IOException ex) { throw new java.io.UncheckedIOException(ex); }
                return;
            }
            AtomicFiles.gzip(file, new Backup(session.worldId, session.taskId, session.projectId,
                    session.regionId, session.dimension, session.permissionVersion, session.bounds.toArray(), session.draft.version,
                    session.world.revision(), session.draft.baseline, session.world.snapshot(), session.draft.pending));
        }
    }

    private static void restoreDraft(Session session, ClientState state) {
        Path file = dataPath(session, "drafts", ".json.gz");
        if (java.nio.file.Files.notExists(file)) return;
        Backup saved = AtomicFiles.read(file, Backup.class);
        if (!state.worldId.equals(saved.world()) || !state.projectId.equals(saved.project())
                || !state.taskId.equals(saved.task()) || !session.regionId.equals(saved.region())) {
            throw new IllegalStateException("草稿身份不一致，已保留原文件");
        }
        session.world.restore(saved.current(), saved.revision());
        Draft draft = session.draft;
        draft.baseline(saved.baseline(), -1, saved.version());
        draft.pending = saved.pending();
        boolean acknowledged = state.commit != null && draft.acknowledge(state.commit);
        draft.frozen |= !state.dimension.equals(saved.dimension()) || state.version != draft.version && draft.pending == null
                || !state.permissionVersion.equals(saved.permission()) || !sameBounds(saved.bounds(), session.bounds.toArray());
        // 断线期间已完成的事务只消费一次。否则再换区升版后，旧备份会被误恢复成在途。
        if (acknowledged && !draft.frozen) persistDraft(session);
    }

    private JsonObject exportDraft(JsonObject args) {
        String task = targetTask(args);
        Session session = task == null ? null : sessions.get(task);
        if (session == null) return error("没有本地草稿");
        var changes = Draft.diff(session.draft.baseline, session.world.snapshot());
        JsonObject out = new JsonObject();
        out.addProperty("taskId", task);
        out.addProperty("worldId", session.worldId);
        out.addProperty("dimension", session.dimension);
        out.addProperty("projectId", session.projectId);
        out.addProperty("regionId", session.regionId);
        out.addProperty("revision", session.world.revision());
        out.addProperty("baseVersion", session.draft.version);
        out.addProperty("frozen", session.draft.frozen);
        if (session.draft.pending != null) out.addProperty("commitId", session.draft.pending.header().commitId());
        int start = Math.max(0, Math.min(changes.size(), Json.integer(args, "offset", 0)));
        int end = Math.min(changes.size(), start + Math.max(1, Math.min(8192, Json.integer(args, "limit", 4096))));
        out.add("blocks", Json.GSON.toJsonTree(changes.subList(start, end)));
        out.addProperty("total", changes.size());
        out.addProperty("hasMore", end < changes.size());
        out.addProperty("nextOffset", end);
        return out;
    }

    private static Components.Scope intentScope(Session session) {
        return new Components.Scope(session.worldId,session.dimension,session.projectId,session.taskId,session.regionId,
                session.permissionVersion,java.util.Arrays.stream(session.bounds.toArray()).boxed().toList());
    }

    private static Path intentFile(Session session) {
        String hash = baocup.builder.agent.CommitProtocol.fingerprint(Json.GSON.toJson(intentScope(session)));
        return dataPath(session,"intents","-"+hash+".json");
    }

    private static List<Components.Intent> loadIntents(Session session) {
        var file = intentFile(session);
        if (java.nio.file.Files.notExists(file)) return List.of();
        try {
            return Components.decode(java.nio.file.Files.readString(file), intentScope(session),session.draft.version);
        } catch (Exception ex) {
            session.intentProblem = "无法校验构件日志，保留原文件 " + file.getFileName();
            BuilderMod.LOGGER.warn(session.intentProblem,ex);
            return List.of();
        }
    }

    private static void persistIntents(Session session) {
        if (!session.intentProblem.isBlank()) throw new IllegalStateException(session.intentProblem);
        AtomicFiles.text(intentFile(session), Components.encode(intentScope(session),session.intents));
    }

    /** 会改动本地体素世界的工具；其余（read_state/capture/validate_build 等）只读。 */
    private static final Set<String> MUTATING_TOOLS =
            Set.of("place_blocks", "draw_shape", "remove_blocks", "build_component", "replay_intents");

    /** 多 Agent 时必须先划子区才能建模的工具（删除 / 提交 / 校验不受限，便于清理与落盘）。 */
    private static final Set<String> PARTITION_REQUIRED_TOOLS =
            Set.of("place_blocks", "draw_shape", "build_component", "replay_intents");

    /**
     * 多 Agent 强制分区守卫：≥2 个注册 Agent 并行时，外部 Agent 不得直接在根区（root）建模，
     * 必须先 create_region 划出互不重叠的子区并 focus_region 聚焦。根区只作工程总范围，
     * 由主 Agent 统筹分区与验收（review_build）。单 Agent / 魔杖路径不受影响；force 不影响权限校验。
     * 返回 true 表示已拦截并回执错误，调用方应立即 return。
     */
    private boolean multiAgentRootBlocked(String name, JsonObject args, String taskId,
                                          Session session, CompletableFuture<JsonObject> future) {
        if (!BuilderConfig.requireSubregionsMultiAgent() || !PARTITION_REQUIRED_TOOLS.contains(name)) {
            return false;
        }
        if (agents.size() < 2 || agents.byTask(taskId) == null) {
            return false;
        }
        if (session == null || !"root".equals(session.regionId)) {
            return false;
        }
        future.complete(error("多 Agent 并行建造必须先划分子区域：当前聚焦在根区（root），不允许直接在根区建模。"
                + "请 create_region 在根区内划出你负责的子区（各 Agent 子区边界互不重叠、按结构缝切分），"
                + "再 focus_region 聚焦该子区后重试。根区只作工程总范围，由主 Agent 统筹分区，"
                + "建造完成后主 Agent 用 review_build 检查邻区衔接 / 错位 / 质量。"
                + "force 不绕过空间限制。"));
        return true;
    }

    private boolean hasUnsubmitted(Session session) {
        return session != null && session.draft.dirty(session.world);
    }

    private void submitTool(String name, JsonObject args, CompletableFuture<JsonObject> future) {
        String taskId = targetTask(args);
        if (taskId == null) {
            future.complete(error(Json.str(args, "agentId", "").isBlank()
                    ? "请让玩家手持「外部建造手杖」并选好范围，或先 agent_register + claim_bounds"
                    : "未知 agentId；先调用 agent_register 注册"));
            return;
        }
        HeldItem held = sessionHandle(taskId);
        Session session = sessionFor(held);
        if (session == null) {
            future.complete(error(agents.byTask(taskId) != null
                    ? "本 Agent 还没有选区：先调用 claim_bounds 认领一块空间（被占可 wait=true 排队）"
                    : "当前区域还没有选区：可调用 request_bounds 设定根区，"
                    + "或让玩家左键两次 / 在 GUI 里手动输入坐标"));
            return;
        }
        // Agent 任务必须先认领空间才能建模，避免写进别人认领的区域或继承来的玩家选区
        AgentRegistry.Slot slot = agents.byTask(taskId);
        if (slot != null && slot.claimId.isBlank()) {
            future.complete(error("本 Agent 还没有认领选区：先调用 claim_bounds"
                    + "（空间被占可 wait=true 排队，晋升为 ACTIVE 后再建模）"));
            return;
        }
        if (multiAgentRootBlocked(name, args, taskId, session, future)) {
            return;
        }
        // 每次新增位置均由 VoxelWorld 校验容量，满额后仍允许删除或同坐标换材质。
        poolFor(taskId).submit(() -> {
            try {
                ToolExecutor.Outcome outcome = session.executor.execute(
                        new ToolExecutor.ToolCall("local_" + (++callSeq), name, Json.GSON.toJson(args)));
                session.collect(outcome);
                JsonElement parsed;
                try {
                    parsed = Json.GSON.fromJson(outcome.result, JsonElement.class);
                } catch (Exception e) {
                    parsed = Json.GSON.toJsonTree(outcome.result);
                }
                // 回执统一为扁平结构：placed / rejected / actualBounds 等直接放顶层，
                // 不再套一层 result（否则按文档读 res["placed"] 恒为 0）
                JsonObject out = new JsonObject();
                if (parsed != null && parsed.isJsonObject()) {
                    for (Map.Entry<String, JsonElement> entry
                            : parsed.getAsJsonObject().entrySet()) {
                        out.add(entry.getKey(), entry.getValue());
                    }
                } else {
                    out.add("result", parsed == null ? new JsonObject() : parsed);
                }
                if (MUTATING_TOOLS.contains(name)) {
                    out.addProperty("localOnly", true);
                    if (hasUnsubmitted(session)) out.addProperty("next", "validate_build");
                }
                future.complete(out);
                logLine(held.taskId(), name + " 完成，本地累计 " + session.world.size()
                        + " 格（尚未写入世界）");
            } catch (Exception e) {
                future.complete(error(name + " 执行异常：" + e));
            }
        });
    }

    /**
     * 语义构件：默认建造路径。地形在主线程预采样成快照，构件在工作线程只查表生成几何，
     * 不读 ClientLevel（避免跨线程读客户端世界）。意图逐次落盘，支持崩溃后幂等重放。
     */
    private void buildComponent(JsonObject args, CompletableFuture<JsonObject> future) {
        String taskId = targetTask(args);
        if (taskId == null) {
            future.complete(error("请先 agent_register + claim_bounds，或手持建造手杖选好范围"));
            return;
        }
        HeldItem held = sessionHandle(taskId);
        Session session = sessionFor(held);
        if (session == null) {
            future.complete(error("还没有选区：先 claim_bounds 认领一块空间"));
            return;
        }
        AgentRegistry.Slot slot = agents.byTask(taskId);
        if (slot != null && slot.claimId.isBlank()) {
            future.complete(error("本 Agent 还没有认领选区：先 claim_bounds"));
            return;
        }
        if (multiAgentRootBlocked("build_component", args, taskId, session, future)) {
            return;
        }
        String type = Json.str(args, "type", "");
        String kind = type == null ? "" : type.trim().toLowerCase();
        if (!Components.TYPES.contains(kind)) {
            future.complete(error("未知构件类型：" + type + "；可用：" + String.join(" / ", Components.TYPES)));
            return;
        }
        if (!session.intentProblem.isBlank()) {
            future.complete(error(session.intentProblem));
            return;
        }
        boolean needsGround = !Set.of("roof","arch","stair").contains(kind)
                && !(kind.equals("floor") && args.has("y") && !Json.bool(args,"foundation",true));
        Bounds extent = needsGround ? componentExtent(Components.normalize(args),session.bounds) : null;
        long columns = extent == null ? 0 : extent.sizeXLong()*extent.sizeZLong();
        if (columns > 100000 || columns < 0) {
            future.complete(error("构件占地超过 100000 列，请分段生成"));
            return;
        }
        final int baseVersion = session.draft.version;
        final long revision = session.world.revision();
        final Map<Long,TerrainSurvey.Column> ground = new HashMap<>();
        terrainJobs.addLast(new Runnable() {
            int index;
            @Override public void run() {
                try {
                    var mc = Minecraft.getInstance();
                    if (sessions.get(taskId)!=session || mc.level==null || session.draft.frozen
                            || !session.dimension.equals(dimension()) || session.draft.version != baseVersion
                            || session.world.revision()!=revision) {
                        future.complete(error("构件采样期间任务或草稿已变化"));
                        return;
                    }
                    long deadline = System.nanoTime()+2_000_000L;
                    while (index<columns) {
                        int x = extent.x1 + index % extent.sizeX(), z = extent.z1 + index / extent.sizeX();
                        index++;
                        var column = TerrainSurvey.column(mc.level,x,z,session.bounds.y1,session.bounds.y2);
                        ground.put(ComponentContext.columnKey(x,z),column);
                        if (System.nanoTime()>=deadline) {
                            terrainJobs.addLast(this);
                            return;
                        }
                    }
                    poolFor(taskId).submit(() -> {
                        try {
                            if (session.draft.frozen || session.draft.version!=baseVersion || sessions.get(taskId)!=session) {
                                future.complete(error("构件生成前任务已变化"));
                                return;
                            }
                            JsonObject out = Components.build(kind, args, session.world, session.bounds,
                                    needsGround ? ComponentContext.snapshot(ground) : null,
                                    BuilderConfig.agentMaxCellsPerCall(),session.intents,baseVersion);
                            if (!out.has("error")) {
                                persistIntents(session);
                                out.addProperty("next","validate_build");
                            }
                            out.addProperty("localOnly",true);
                            future.complete(out);
                        } catch (Exception e) { future.complete(error("构件生成或保存失败 " + e.getMessage())); }
                    });
                } catch (RuntimeException ex) { future.complete(error("构件采样失败 " + ex.getMessage())); }
            }
        });
    }

    /** 幂等重放意图日志：崩溃 / 重启后按参数化意图重建几何，而不是靠 Agent 记忆。 */
    private void replayIntents(JsonObject args, CompletableFuture<JsonObject> future) {
        String taskId = targetTask(args);
        if (taskId == null) {
            future.complete(error("请先 agent_register + claim_bounds"));
            return;
        }
        HeldItem held = sessionHandle(taskId);
        Session session = sessionFor(held);
        if (session == null) {
            future.complete(error("还没有选区：先 claim_bounds"));
            return;
        }
        if (multiAgentRootBlocked("replay_intents", args, taskId, session, future)) {
            return;
        }
        if (!session.intentProblem.isBlank()) {
            future.complete(error(session.intentProblem));
            return;
        }
        if (session.intents.isEmpty()) {
            future.complete(error("没有可重放的意图日志：先用 build_component 建造"));
            return;
        }
        if (session.draft.pending!=null || Json.lng(args,"expectedRevision",session.world.revision())!=session.world.revision()
                || Json.integer(args,"expectedVersion",session.draft.version)!=session.draft.version
                || !args.has("expectedVersion") && session.intents.stream().anyMatch(i -> i.baseVersion()!=session.draft.version)) {
            future.complete(error("请先确认在途事务，核对旧意图后传当前 expectedVersion 和 expectedRevision"));
            return;
        }
        List<Components.Intent> snapshot = new ArrayList<>(session.intents);
        poolFor(taskId).submit(() -> {
            try {
                JsonObject out = Components.replay(snapshot, session.world, session.bounds,
                        BuilderConfig.agentMaxCellsPerCall());
                out.addProperty("localOnly", true);
                if (!out.has("error")) out.addProperty("next","validate_build");
                future.complete(out);
                logLine(taskId, "replay_intents 重放 " + snapshot.size() + " 条意图");
            } catch (Exception e) {
                future.complete(error("replay_intents 执行异常：" + e));
            }
        });
    }

    /** 清空局部体素世界（先提交再清空）：把本地体量归零，继续下一段建造。 */
    private void clearLocal(JsonObject args, CompletableFuture<JsonObject> future) {
        String taskId = targetTask(args);
        if (taskId == null) {
            future.complete(error("请先 agent_register + claim_bounds"));
            return;
        }
        HeldItem held = sessionHandle(taskId);
        Session session = sessions.get(taskId);
        if (session == null) session = sessionFor(held);
        if (session == null) {
            future.complete(error("还没有选区：先 claim_bounds"));
            return;
        }
        boolean force = Json.bool(args, "force", false);
        if (hasUnsubmitted(session) && !force) {
            future.complete(error("还有未提交的改动（本地 " + session.world.size() + " 格）；"
                    + "先 submit_build 并核对事务终态再 clear_local，确要丢弃传 force=true"));
            return;
        }
        int before = session.world.size();
        // 先清理旧快照，失败时保持草稿可导出，避免重启后意外复活。
        if (!session.worldId.isBlank()) {
            try { java.nio.file.Files.deleteIfExists(dataPath(session,"drafts",".json.gz")); }
            catch (java.io.IOException ex) {
                future.complete(error("清理本地快照失败，草稿已保留 " + ex.getMessage()));
                return;
            }
        }
        sessions.remove(taskId, session);
        JsonObject out = new JsonObject();
        out.addProperty("cleared", before);
        out.addProperty("localSize", 0);
        out.addProperty("note", "局部世界已清空；服务端世界与已提交版本不受影响");
        future.complete(out);
        logLine(taskId, "clear_local 清空 " + before + " 格");
    }

    /** capture(mode=world)：主线程采样建筑周边真实地形，渲染「建筑 + 地形」合并视图。 */
    private void captureWorld(JsonObject args, CompletableFuture<JsonObject> future) {
        String taskId = targetTask(args);
        if (taskId == null) {
            future.complete(error("缺少 taskId"));
            return;
        }
        HeldItem held = sessionHandle(taskId);
        Session session = sessionFor(held);
        if (session == null) {
            future.complete(error("还没有选区：先 claim_bounds 再拍照"));
            return;
        }
        int margin = Math.max(0, Math.min(64, Json.integer(args, "margin", 12)));
        int budget = Math.max(10000, Math.min(300000, Json.integer(args, "terrainBudget", 150000)));
        ClientState state = states.get(taskId);
        if (state == null || state.rootBounds() == null || !session.matches(state)) {
            future.complete(error("需要已同步的项目范围"));
            return;
        }
        Bounds root = state.rootBounds();
        Bounds b = session.bounds.copy();
        for (ClientState related : states.values()) {
            if (!state.worldId.equals(related.worldId) || !state.projectId.equals(related.projectId)
                    || !state.dimension.equals(related.dimension)) continue;
            for (ClientState.RegionItem region : related.safeRegions()) {
                if (region.confirmedVersion > 0 && region.bounds() != null && root.contains(region.bounds()))
                    b = unionXZ(b,region.bounds(),root);
            }
        }
        if (args.has("cameras")) for (var element : args.getAsJsonArray("cameras")) {
            if (!element.isJsonObject()) continue;
            JsonObject camera = element.getAsJsonObject();
            int x = (int)Math.floor(Json.dbl(camera,"x",b.x1));
            int z = (int)Math.floor(Json.dbl(camera,"z",b.z1));
            x = Math.max(root.x1, Math.min(root.x2,x));
            z = Math.max(root.z1, Math.min(root.z2,z));
            b.x1 = Math.min(x,b.x1); b.x2 = Math.max(x,b.x2);
            b.z1 = Math.min(z,b.z1); b.z2 = Math.max(z,b.z2);
        }
        Bounds terrainBox = new Bounds(Math.max(root.x1,b.x1-margin),root.y1,Math.max(root.z1,b.z1-margin),
                Math.min(root.x2,b.x2+margin),root.y2,Math.min(root.z2,b.z2+margin));
        TerrainCapture scan = new TerrainCapture(Minecraft.getInstance().level,terrainBox,budget);
        int version = state.version;
        long revision = session.world.revision();
        JsonObject request = new JsonObject();
        request.addProperty("agentId", Json.str(args,"agentId",""));
        request.addProperty("version",version);
        request.addProperty("permissionVersion",state.permissionVersion);
        request.addProperty("limit",budget);
        request.add("region", Json.GSON.toJsonTree(terrainBox.toArray()));
        var index = new CompletableFuture<JsonObject>();
        sendQuery("preview_index",request,index);
        terrainJobs.addLast(new Runnable() {
            private boolean indexed;
            @Override public void run() {
                try {
                    ClientState latest = states.get(taskId);
                    if (latest == null || sessions.get(taskId) != session || !session.matches(latest)
                            || latest.version != version || session.world.revision() != revision
                            || !session.dimension.equals(dimension())) {
                        future.complete(error("预览采样期间任务或草稿已变化"));
                        return;
                    }
                    if (!indexed) {
                        if (!index.isDone()) { terrainJobs.addLast(this); return; }
                        JsonObject answer = index.join();
                        if (answer.has("error")) { future.complete(answer); return; }
                        scan.project(answer);
                        indexed = true;
                    }
                    if (!scan.advance(System.nanoTime()+3_000_000L)) {
                        terrainJobs.addLast(this);
                        return;
                    }
                    // 删除已确认坐标时可能从稀疏表移除，仍需从背景中抹去。
                    if (Json.bool(args,"includeDraft",true)) {
                        var overlay = session.world.snapshot();
                        scan.blocks.removeIf(p -> !overlay.containsKey(p.key()) && session.draft.baseline.containsKey(p.key()));
                    }
                    poolFor(taskId).submit(() -> {
                        try {
                            ToolExecutor.Outcome outcome = session.executor.captureWithTerrain(
                                    args,scan.blocks,terrainBox,scan.unloaded());
                            if (sessions.get(taskId) != session || session.world.revision() != revision
                                    || session.draft.frozen || session.draft.version != version) {
                                future.complete(error("渲染期间草稿已变化，请重新预览"));
                                return;
                            }
                            session.collect(outcome);
                            JsonObject out = JsonParser.parseString(outcome.result).getAsJsonObject();
                            scan.describe(out);
                            out.addProperty("revision",revision);
                            out.addProperty("baseVersion",version);
                            request.add("projectSnapshot",out.get("projectSnapshot"));
                            mainQueue.add(() -> verifyCapture(taskId,session,revision,version,request,out,future));
                            logLine(taskId,outcome.log);
                        } catch (Exception e) { future.complete(error("渲染失败 " + e.getMessage())); }
                    });
                } catch (Exception e) { future.complete(error("预览采样失败 " + e.getMessage())); }
            }
        });
    }

    private void verifyCapture(String taskId, Session session, long revision, int version, JsonObject request,
                               JsonObject result, CompletableFuture<JsonObject> future) {
        if (sessions.get(taskId)!=session || !taskId.equals(targetTask(request))) {
            future.complete(error("预览任务已变化"));
            return;
        }
        CompletableFuture<JsonObject> check = new CompletableFuture<>();
        check.whenComplete((reply, failure) -> {
            if (failure!=null || reply==null) future.complete(error("预览版本未确认 "+failure));
            else if (reply.has("error")) future.complete(reply);
            else if (!request.get("projectSnapshot").equals(reply.get("projectSnapshot"))
                    || sessions.get(taskId)!=session || session.world.revision()!=revision
                    || session.draft.frozen || session.draft.version!=version) {
                future.complete(error("预览期间项目发生变化，请重新取景"));
            } else future.complete(result);
        });
        try { sendQuery("preview_index",request,check); }
        catch (RuntimeException failure) { check.completeExceptionally(failure); }
    }

    /**
     * remove_blocks(scope=world)：把目标位置的真实方块写成空气墓碑，再自动 submit_build 推到服务端清除。
     * 支持 blocks 显式坐标 / region(+where/shape/all)；受单次上限约束。all=true 需 confirm=true。
     */
    private void removeWorld(JsonObject args, CompletableFuture<JsonObject> future) {
        String taskId = targetTask(args);
        if (taskId == null) {
            future.complete(error("缺少 taskId"));
            return;
        }
        HeldItem held = sessionHandle(taskId);
        Session session = sessionFor(held);
        if (session == null) {
            future.complete(error("还没有选区：先 claim_bounds"));
            return;
        }
        AgentRegistry.Slot slot = agents.byTask(taskId);
        if (slot != null && slot.claimId.isBlank()) {
            future.complete(error("本 Agent 还没有认领选区：先 claim_bounds 再删世界方块"));
            return;
        }
        if (hasUnsubmitted(session)) {
            future.complete(error("真实世界删除不能与其它草稿或在途提交合并"));
            return;
        }
        boolean all = Json.bool(args, "all", false);
        boolean confirm = Json.bool(args, "confirm", false);
        if (all && !confirm) {
            future.complete(error("scope=world + all=true 会清空整个 region 的真实方块（含自然地形），"
                    + "确要执行请再传 confirm=true；建议先 read_state(detail=region) 核对范围"));
            return;
        }
        int cap = BuilderConfig.agentMaxBlocksPerCall();
        java.util.Set<String> filter = worldBlockFilter(args);
        // 1) 收集目标坐标（主线程外即可，纯几何）
        List<int[]> targets = new ArrayList<>();
        JsonArray blocks = args.getAsJsonArray("blocks");
        if (blocks != null) {
            for (JsonElement el : blocks) {
                JsonArray it = el.getAsJsonArray();
                if (it.size() != 3) throw new IllegalArgumentException("删除坐标需为三元组");
                targets.add(new int[]{Json.exactInteger(it.get(0)),Json.exactInteger(it.get(1)),Json.exactInteger(it.get(2))});
            }
        }
        if (args.has("region")) {
            boolean hasCondition = args.has("where") || args.has("shape") || !filter.isEmpty();
            if (!hasCondition && !all) {
                future.complete(error("scope=world 的 region 必须配 where / shape / block，或显式 all=true"));
                return;
            }
            JsonObject spec = new JsonObject();
            spec.add("region", args.get("region"));
            if (args.has("where")) {
                spec.add("where", args.get("where"));
            }
            if (args.has("shape")) {
                spec.add("shape", args.get("shape"));
            }
            if (args.has("params")) {
                spec.add("params", args.get("params"));
            }
            if (!args.has("where") && !args.has("shape")) {
                spec.addProperty("where", "1");
            }
            try {
                ShapeLanguage.Compiled compiled = ShapeLanguage.compile(spec, session.bounds,
                        BuilderConfig.agentMaxCellsPerCall());
                targets.addAll(compiled.cells());
            } catch (ShapeLanguage.ShapeException e) {
                future.complete(error("region/shape 解析失败：" + e.getMessage()));
                return;
            }
        }
        if (targets.isEmpty()) {
            future.complete(error("remove_blocks(world) 需要 blocks 或 region 之一"));
            return;
        }
        // 2) 主线程读真实世界，挑出非空气且命中过滤的格子
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            future.complete(error("世界尚未加载"));
            return;
        }
        if (targets.size() > cap) {
            future.complete(CommitProtocol.admission(targets.size(),0,cap,false,0));
            return;
        }
        Map<Long, CommitProtocol.Entry> previous = new LinkedHashMap<>();
        List<int[]> toAir = new ArrayList<>();
        for (int[] c : targets) {
            BlockPos at = new BlockPos(c[0],c[1],c[2]);
            String denied = session.world.validate(c[0], c[1], c[2], "minecraft:air");
            if (denied != null || !level.isLoaded(at)) {
                future.complete(error((denied == null ? "区块未加载" : denied) + " " + at));
                return;
            }
            BlockState st = level.getBlockState(at);
            if (st.isAir()) {
                continue;
            }
            String id = BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
            if (!filter.isEmpty() && !filter.contains(id)) {
                continue;
            }
            if (level.getBlockEntity(at) != null || VoxelWorld.isAir(session.world.get(c[0],c[1],c[2]))) {
                future.complete(error("存在方块实体或与已确认净空冲突 " + at));
                return;
            }
            var snapshot = new CommitProtocol.Entry(c[0],c[1],c[2],baocup.builder.agent.BlockStates.full(st));
            if (previous.putIfAbsent(snapshot.key(), snapshot) == null) toAir.add(c);
        }
        // 3) 写空气墓碑到本地世界（覆盖既有本地体素），revision++
        VoxelWorld.WriteResult wr = new VoxelWorld.WriteResult();
        for (int[] c : toAir) {
            session.world.write(wr, c[0], c[1], c[2], "minecraft:air", "", false);
        }
        if (!wr.rejections.isEmpty()) {
            JsonObject partial = error("删除暂存不完整，未提交。请核对 export_draft");
            partial.addProperty("code","PARTIAL");
            partial.addProperty("accepted",wr.placed);
            partial.addProperty("rejected",wr.rejections.size());
            future.complete(partial);
            return;
        }
        int removed = wr.placed;
        logLine(taskId, "remove_blocks(world) 标记 " + removed + " 格真实方块为空气，自动提交");
        // 4) 自动提交把空气推到服务端清除；完成后把删除计数补进回执
        JsonObject submitArgs = args.deepCopy();
        submitArgs.addProperty("auto", true);
        submitArgs.addProperty("expectedWorldHash", CommitProtocol.hash(previous.values().stream().sorted(
                java.util.Comparator.comparingInt(CommitProtocol.Entry::y).thenComparingInt(CommitProtocol.Entry::x)
                        .thenComparingInt(CommitProtocol.Entry::z)).toList()));
        CompletableFuture<JsonObject> submitFuture = new CompletableFuture<>();
        submitBuild(submitArgs, submitFuture);
        submitFuture.whenComplete((res, err) -> {
            if (err != null) {
                future.complete(error("remove_blocks(world) 提交失败：" + err.getMessage()));
                return;
            }
            if (res != null) {
                res.addProperty("scope", "world");
                res.addProperty("requestedWorldRemovals", removed);
                res.addProperty("removedWorldBlocks", 0); // 异步提交，完成量只从同号终态读取。
            }
            future.complete(res);
        });
    }

    /** block / blockIds 过滤集合（补命名空间），与 ToolExecutor.blockFilter 同义。 */
    private static java.util.Set<String> worldBlockFilter(JsonObject args) {
        java.util.Set<String> set = new java.util.HashSet<>();
        if (args.has("block")) {
            String b = args.get("block").getAsString().trim();
            if (!b.isEmpty()) {
                set.add(b.contains(":") ? b : "minecraft:" + b);
            }
        }
        JsonArray ids = args.getAsJsonArray("blockIds");
        if (ids != null) {
            for (JsonElement el : ids) {
                String b = el.getAsString().trim();
                if (!b.isEmpty()) {
                    set.add(b.contains(":") ? b : "minecraft:" + b);
                }
            }
        }
        return set;
    }

    /** 从构件参数推断占地 XZ 范围（footprint/path/center+radius/from+to/bounds），外扩 3 格供地基采样。 */
    private static Bounds componentExtent(JsonObject args, Bounds fallback) {
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        boolean found = false;
        if (args.has("footprint") && args.get("footprint").isJsonArray()) {
            JsonArray fp = args.getAsJsonArray("footprint");
            if (fp.size() == 4) {
                int x1 = fp.get(0).getAsInt(), z1 = fp.get(1).getAsInt();
                int x2 = fp.get(2).getAsInt(), z2 = fp.get(3).getAsInt();
                minX = Math.min(minX, Math.min(x1, x2)); maxX = Math.max(maxX, Math.max(x1, x2));
                minZ = Math.min(minZ, Math.min(z1, z2)); maxZ = Math.max(maxZ, Math.max(z1, z2));
                found = true;
            }
        }
        if (args.has("path") && args.get("path").isJsonArray()) {
            for (JsonElement el : args.getAsJsonArray("path")) {
                if (el.isJsonArray() && el.getAsJsonArray().size() == 2) {
                    int x = el.getAsJsonArray().get(0).getAsInt(), z = el.getAsJsonArray().get(1).getAsInt();
                    minX = Math.min(minX, x); maxX = Math.max(maxX, x);
                    minZ = Math.min(minZ, z); maxZ = Math.max(maxZ, z);
                    found = true;
                }
                if (el.isJsonObject() && el.getAsJsonObject().has("x") && el.getAsJsonObject().has("z")) {
                    int x = el.getAsJsonObject().get("x").getAsInt();
                    int z = el.getAsJsonObject().get("z").getAsInt();
                    minX = Math.min(minX, x); maxX = Math.max(maxX, x);
                    minZ = Math.min(minZ, z); maxZ = Math.max(maxZ, z);
                    found = true;
                }
            }
        }
        if (args.has("center") && args.get("center").isJsonObject()) {
            JsonObject c = args.getAsJsonObject("center");
            if (c.has("x") && c.has("z")) {
                int cx = c.get("x").getAsInt(), cz = c.get("z").getAsInt();
                int reach = Math.max(Json.integer(args, "radius", 0),
                        Json.integer(args, "span", 0) / 2 + Json.integer(args, "pier", 0)
                                + Json.integer(args, "depth", 0));
                reach = Math.max(reach, 1);
                minX = Math.min(minX, cx - reach); maxX = Math.max(maxX, cx + reach);
                minZ = Math.min(minZ, cz - reach); maxZ = Math.max(maxZ, cz + reach);
                found = true;
            }
        }
        for (String key : new String[]{"from", "to"}) {
            if (args.has(key) && args.get(key).isJsonObject()) {
                JsonObject p = args.getAsJsonObject(key);
                if (p.has("x") && p.has("z")) {
                    int x = p.get("x").getAsInt(), z = p.get("z").getAsInt();
                    minX = Math.min(minX, x); maxX = Math.max(maxX, x);
                    minZ = Math.min(minZ, z); maxZ = Math.max(maxZ, z);
                    found = true;
                }
            }
        }
        if (args.has("bounds") && args.get("bounds").isJsonArray()) {
            JsonArray b = args.getAsJsonArray("bounds");
            if (b.size() == 6) {
                minX = Math.min(minX, Math.min(b.get(0).getAsInt(), b.get(3).getAsInt()));
                maxX = Math.max(maxX, Math.max(b.get(0).getAsInt(), b.get(3).getAsInt()));
                minZ = Math.min(minZ, Math.min(b.get(2).getAsInt(), b.get(5).getAsInt()));
                maxZ = Math.max(maxZ, Math.max(b.get(2).getAsInt(), b.get(5).getAsInt()));
                found = true;
            }
        }
        if (!found) {
            return fallback;
        }
        int margin = Math.max(3,Json.integer(args,"thick",1)/2+1);
        if (minX < fallback.x1 || minZ < fallback.z1 || maxX > fallback.x2 || maxZ > fallback.z2)
            throw new IllegalArgumentException("构件足迹越出聚焦区");
        return new Bounds(Math.max(minX-margin,fallback.x1),fallback.y1,Math.max(minZ-margin,fallback.z1),
                Math.min(maxX+margin,fallback.x2),fallback.y2,Math.min(maxZ+margin,fallback.z2));
    }

    private static Bounds unionXZ(Bounds a, Bounds b, Bounds ySource) {
        return new Bounds(Math.min(a.x1, b.x1), ySource.y1, Math.min(a.z1, b.z1),
                Math.max(a.x2, b.x2), ySource.y2, Math.max(a.z2, b.z2));
    }

    /**
     * 外部 Agent 自主设定选区：走与 GUI「应用坐标」完全相同的服务端通道
     * （{@code C2SAction("bounds")}），由服务端改任务记忆并把坐标写回物品 NBT，
     * 客户端在 tick 里等到同步完成再回执。
     */
    private void requestBounds(JsonObject args, CompletableFuture<JsonObject> future) {
        String agentId = Json.str(args, "agentId", "");
        if (!agentId.isBlank()) {
            // Agent 任务没有手杖 NBT 可写：设定范围走认领链路，顺带拿到空间隔离与排队
            AgentRegistry.Slot slot = agents.get(agentId);
            if (slot == null) {
                future.complete(error("未知 agentId：" + agentId + "；先调用 agent_register"));
                return;
            }
            if (hasUnsubmitted(sessions.get(slot.taskId))) {
                future.complete(error("还有未提交的建模改动；改选区会重置本地世界，请先 submit_build"));
                return;
            }
            sendQuery("claim_bounds", args, future);
            return;
        }
        HeldItem held = held();
        if (held == null || held.taskId() == null) {
            future.complete(error("请让玩家手持「外部建造手杖」后再设定范围"));
            return;
        }
        if (pendingBounds != null) {
            future.complete(error("任务 " + shortId(pendingBounds.taskId)
                    + " 的范围请求还在等服务端确认，稍后再试"));
            return;
        }
        // 改选区会移除本地 Session，不能静默丢掉已经建好的东西（纯删除也算改动）
        Session existing = sessions.get(held.taskId());
        if (hasUnsubmitted(existing)) {
            future.complete(error("还有未提交的建模改动（本地 " + existing.world.size()
                    + " 格，上次提交 " + existing.draft.baseline.size() + " 格）；改选区会重置本地 VoxelWorld，"
                    + "请先调用 submit_build 并核对事务终态，再调用 request_bounds"));
            return;
        }
        JsonArray box = args.getAsJsonArray("bounds");
        if (box == null || box.size() != 6) {
            future.complete(error("bounds 必须是 [x1,y1,z1,x2,y2,z2] 六个整数"));
            return;
        }
        int[] values = new int[6];
        try {
            for (int i = 0; i < 6; i++) {
                values[i] = box.get(i).getAsInt();
            }
        } catch (Exception e) {
            future.complete(error("bounds 必须是整数"));
            return;
        }
        Bounds bounds = Bounds.fromArray(values);
        bounds.normalize();
        int[] target = bounds.toArray();
        String reason = Json.str(args, "reason", "").trim();
        JsonObject payload = new JsonObject();
        payload.add("bounds", Json.GSON.toJsonTree(target));
        PacketDistributor.sendToServer(new ModPackets.C2SAction(
                held.taskId(), "bounds", Json.GSON.toJson(payload)));
        // 5 秒（100 tick）足够服务端处理 + 物品同步；超时只回 pending，请求本身仍然生效
        pendingBounds = new PendingBounds(future, target, held.taskId(), reason, 100);
        logLine(held.taskId(), "提交范围 " + describe(target) + "（" + bounds.volume() + " 格）"
                + (reason.isBlank() ? "" : "：" + reason));
    }

    static List<VoxelWorld.Voxel> computeChanges(Map<Long, VoxelWorld.Voxel> previous,
                                                   Map<Long, VoxelWorld.Voxel> current) {
        return Draft.diff(previous, current);
    }

    private void submitBuild(JsonObject args, CompletableFuture<JsonObject> future) {
        String task = targetTask(args);
        Session session = task == null ? null : sessions.get(task);
        ClientState state = task == null ? null : states.get(task);
        if (session == null || state == null || state.worldId.isBlank() || session.draft.frozen
                || !state.dimension.equals(dimension())) {
            future.complete(error("草稿未同步、已冻结或维度已改变，请先核对 get_context"));
            return;
        }
        AgentRegistry.Slot slot = agents.byTask(task);
        if (slot != null && (!"ACTIVE".equals(slot.claimState) || slot.claimId.isBlank())) {
            future.complete(error("需要有效的 ACTIVE 认领"));
            return;
        }
        if (session.draft.pending != null) {
            JsonObject busy = error("上批尚未确认，先查该事务");
            busy.addProperty("code", "BUSY");
            busy.addProperty("commitId", session.draft.pending.header().commitId());
            busy.addProperty("retryAfterMs", 1000);
            future.complete(busy);
            return;
        }
        if (args.has("expectedRevision") && args.get("expectedRevision").getAsLong() != session.world.revision()
                || args.has("expectedVersion") && Json.integer(args, "expectedVersion", -1) != state.version) {
            JsonObject out = error("待提交草稿或基准版本与校验结果不一致");
            out.addProperty("code", "STALE");
            future.complete(out);
            return;
        }
        var pending = session.draft.freeze(state, slot == null ? "" : slot.claimId, session.world.revision(),
                Json.str(args, "summary", ""), session.world.snapshot(), Json.str(args, "expectedWorldHash", ""),
                Json.str(args, "commitId", java.util.UUID.randomUUID().toString()), Json.str(args, "expectedDeltaHash", ""));
        if (pending == null) {
            JsonObject out = new JsonObject();
            out.addProperty("submitted", 0);
            out.addProperty("code", "NO_CHANGE");
            out.addProperty("version", state.version);
            out.addProperty("revision", session.world.revision());
            future.complete(out);
            return;
        }
        var h = pending.header();
        JsonObject request = new JsonObject();
        request.addProperty("agentId", Json.str(args, "agentId", ""));
        request.addProperty("requestedBlocks", h.total());
        CompletableFuture<JsonObject> admission = new CompletableFuture<>();
        admission.whenComplete((adm, err) -> {
            boolean sent = false;
            try {
                if (adm == null || err != null || !Json.bool(adm, "allowed", false)) {
                    session.draft.pending = null;
                    future.complete(adm == null ? error("提交准入查询失败") : adm);
                    return;
                }
                if (!task.equals(targetTask(request)) || sessions.get(task) != session || session.draft.frozen
                        || !h.dimension().equals(dimension()) || Json.integer(adm, "version", -1) != h.baseVersion()
                        || !h.worldId().equals(Json.str(adm, "worldId", ""))
                        || !h.permissionVersion().equals(Json.str(adm, "permissionVersion", ""))) {
                    session.draft.pending = null;
                    session.draft.frozen = true;
                    future.complete(error("提交基线或权限发生变化，已冻结草稿"));
                    return;
                }
                persistDraft(session);
                sent = true;
                sendBatches(pending, null);
                int removed = (int) pending.batches().stream().flatMap(b -> b.blocks().stream())
                        .filter(e -> e.placement().air()).count();
                JsonObject out = new JsonObject();
                out.addProperty("taskId", task);
                out.addProperty("commitId", h.commitId());
                out.addProperty("baseVersion", h.baseVersion());
                out.addProperty("revision", h.revision());
                out.addProperty("submitted", h.total());
                out.addProperty("regionId", h.regionId());
                out.addProperty("deltaHash", h.deltaHash());
                out.addProperty("changed", h.total() - removed);
                out.addProperty("removed", removed);
                out.addProperty("batches", h.batchCount());
                out.addProperty("phase", "RECEIVING");
                out.addProperty("done", false);
                out.addProperty("archiveEnabled", Json.bool(adm, "archiveEnabled", true));
                future.complete(out);
            } catch (RuntimeException ex) {
                if (!sent) session.draft.pending = null;
                JsonObject out = error("提交中断 " + ex.getMessage());
                out.addProperty("commitId", h.commitId());
                out.addProperty("code", sent ? "UNKNOWN" : "NOT_SENT");
                future.complete(out);
            }
        });
        sendQuery("submit_admission", request, admission);
    }

    private static void sendBatches(Draft.Pending pending, JsonArray missing) {
        var h = pending.header();
        String header = Json.GSON.toJson(h);
        if (header.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 4096) {
            throw new IllegalArgumentException("提交说明过长");
        }
        Set<Integer> requested = new HashSet<>();
        if (missing != null) for (var item : missing) requested.add(item.getAsInt());
        for (var batch : pending.batches()) {
            if (missing != null && !requested.contains(batch.batchIndex())) continue;
            PacketDistributor.sendToServer(new ModPackets.C2SCommit(h.taskId(), h.commitId(), header,
                    Json.GSON.toJson(batch)));
        }
    }

    private void resendMissing(JsonObject args, CompletableFuture<JsonObject> future) {
        String task = targetTask(args);
        Session session = task == null ? null : sessions.get(task);
        Draft.Pending pending = session == null ? null : session.draft.pending;
        if (pending == null || session.draft.frozen || !pending.header().commitId().equals(Json.str(args, "commitId", ""))) {
            future.complete(error("没有匹配的在途事务"));
            return;
        }
        CompletableFuture<JsonObject> status = new CompletableFuture<>();
        status.whenComplete((out, err) -> {
            try {
                if (err != null || out == null) throw new IllegalStateException("无法查询事务");
                if (!out.has("error") && pending == session.draft.pending && task.equals(targetTask(args))
                        && pending.header().commitId().equals(Json.str(out, "commitId", ""))
                        && "RECEIVING".equals(Json.str(out, "phase", "")) && out.has("missingBatches")) {
                    sendBatches(pending, out.getAsJsonArray("missingBatches"));
                    out.addProperty("resent", out.getAsJsonArray("missingBatches").size());
                }
                future.complete(out);
            } catch (Exception ex) { future.complete(error(ex.toString())); }
        });
        sendQuery("get_build_status", args, status);
    }

    // ------------------------------------------------------------------
    // 手持物品与本地区块世界
    // ------------------------------------------------------------------

    private HeldItem held() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return null;
        }
        for (InteractionHand hand : InteractionHand.values()) {
            ItemStack stack = mc.player.getItemInHand(hand);
            if (!(stack.getItem() instanceof ExternalBuildWandItem)) {
                continue;
            }
            CompoundTag tag = ItemData.read(stack);
            var p1 = ItemData.point(tag, ItemData.P1);
            var p2 = ItemData.point(tag, ItemData.P2);
            Bounds bounds = p1 != null && p2 != null ? Bounds.of(p1, p2) : null;
            return new HeldItem(ItemData.taskId(stack), bounds, dimension());
        }
        return null;
    }

    /** 从客户端已同步的世界里读某列的最高非空气方块，避免 Agent 猜地面高度。 */
    private static int sampleGroundY(int x, int z) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return Integer.MIN_VALUE;
        }
        if (!mc.level.isLoaded(new BlockPos(x, mc.level.getMinBuildHeight(), z))) return Integer.MIN_VALUE;
        int y = mc.level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
        return y < mc.level.getMinBuildHeight() ? Integer.MIN_VALUE : y;
    }

    private static String dimension() {
        Minecraft mc = Minecraft.getInstance();
        return mc.level == null ? "minecraft:overworld"
                : mc.level.dimension().location().toString();
    }

    private Path captureDir(String taskId) {
        Minecraft mc = Minecraft.getInstance();
        // 用完整 taskId 做目录：只取前 8 位理论上可能碰撞，会让两个任务共用照片目录
        return mc.gameDirectory.toPath().resolve("agentcraft-captures").resolve(taskId);
    }

    private static boolean sameBounds(int[] a, int[] b) {
        if (a == null || b == null || a.length < 6 || b.length < 6) {
            return false;
        }
        for (int i = 0; i < 6; i++) {
            if (a[i] != b[i]) {
                return false;
            }
        }
        return true;
    }

    private static String describe(int[] b) {
        if (b == null || b.length < 6) {
            return "—";
        }
        return "[" + b[0] + "," + b[1] + "," + b[2] + " → " + b[3] + "," + b[4] + "," + b[5] + "]";
    }

    /** 等服务端把新范围写回物品后回执；remainingTicks 用完就只回 pending。 */
    private static final class PendingBounds {
        final CompletableFuture<JsonObject> future;
        final int[] target;
        final String taskId;
        final String reason;
        int remainingTicks;

        PendingBounds(CompletableFuture<JsonObject> future, int[] target, String taskId,
                      String reason, int remainingTicks) {
            this.future = future;
            this.target = target;
            this.taskId = taskId;
            this.reason = reason;
            this.remainingTicks = remainingTicks;
        }
    }

    private static JsonObject error(String message) {
        JsonObject out = new JsonObject();
        out.addProperty("error", message == null ? "未知错误" : message);
        out.addProperty("isError", true);
        return out;
    }

    /** 一个任务当前聚焦区域的局部体素世界；切换区域时卸载，提交后保留以继续增量建造。 */
    private final class Session {
        final String taskId;
        final String regionId;
        final Bounds bounds;
        final int forbiddenSignature;
        final List<Bounds> forbiddenZones;
        final VoxelWorld world;
        final ToolExecutor executor;
        final List<String> captures = new ArrayList<>();
        /** 参数化意图日志：build_component 逐次追加，落盘后可幂等重放（事务层）。 */
        final List<baocup.builder.agent.component.Components.Intent> intents = new ArrayList<>();
        String intentProblem = "";
        final Draft draft;
        final String worldId, projectId, permissionVersion, dimension;

        boolean matches(ClientState state) {
            return worldId.equals(state.worldId) && projectId.equals(state.projectId)
                    && regionId.equals(state.activeRegionId) && permissionVersion.equals(state.permissionVersion)
                    && dimension.equals(state.dimension) && state.activeBounds() != null
                    && sameBounds(bounds.toArray(), state.activeBounds().toArray());
        }

        Session(String taskId, String regionId, Bounds bounds, ClientState state) {
            this.taskId = taskId;
            this.worldId = state == null ? "" : state.worldId;
            this.projectId = state == null ? "" : state.projectId;
            this.permissionVersion = state == null ? "" : state.permissionVersion;
            this.dimension = state == null ? dimension() : state.dimension;
            this.draft = new Draft(state == null ? 0 : state.version);
            this.regionId = regionId;
            this.bounds = bounds.copy();
            this.forbiddenSignature = state == null ? 1 : ClientBuildHost.forbiddenSignature(state);
            List<Bounds> forbidden = new ArrayList<>();
            if (state != null) {
                for (ClientState.ForbiddenItem zone : state.safeForbiddenZones()) {
                    if (zone.bounds() != null) {
                        forbidden.add(zone.bounds());
                    }
                }
            }
            int minY = -64;
            int maxY = 319;
            if (Minecraft.getInstance().level != null) {
                minY = Minecraft.getInstance().level.getMinBuildHeight();
                maxY = Minecraft.getInstance().level.getMaxBuildHeight() - 1;
            }
            this.forbiddenZones = List.copyOf(forbidden);
            this.world = new VoxelWorld(bounds, minY, maxY, forbidden);
            this.world.capacity(BuilderConfig.maxLocalVoxelsPerAgent());
            this.executor = new ToolExecutor(taskId, bounds, world, captureDir(taskId + "/" + regionId), 0);
        }

        void collect(ToolExecutor.Outcome outcome) {
            for (var line : outcome.captures) {
                if (line != null && line.path != null && !line.path.isBlank()) {
                    captures.add(line.path);
                }
            }
        }
    }
}
