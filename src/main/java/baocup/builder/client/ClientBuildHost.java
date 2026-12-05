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
import baocup.builder.agent.McpServer;
import baocup.builder.agent.Placement;
import baocup.builder.agent.ShapeLanguage;
import baocup.builder.agent.TerrainSurvey;
import baocup.builder.agent.ToolExecutor;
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
    /** 单包最多多少格方块，留足余量给 1 MiB 协议上限。 */
    private static final int BATCH_BLOCKS = 4096;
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
    private final Queue<Runnable> mainQueue = new ConcurrentLinkedQueue<>();
    /** 动作日志按 taskId 分组：不同手杖对应不同任务，日志不能互相串。 */
    private final Map<String, ConcurrentLinkedDeque<ClientState.LogItem>> logsByTask =
            new ConcurrentHashMap<>();
    private McpServer server;
    private int callSeq;
    /** 等待服务端回包的世界查询；key 是 requestId。 */
    private final Map<String, CompletableFuture<JsonObject>> pendingQueries = new ConcurrentHashMap<>();
    /** 超大查询结果的分块重组缓冲：requestId → 已收到的前序块（last 块到达后拼接并移除）。 */
    private final Map<String, StringBuilder> partialQueryResults = new ConcurrentHashMap<>();
    private final Map<String, Integer> resumeTotals = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger querySeq =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 外部 Agent 请求设定范围后，等服务端把坐标写回物品 NBT 再回执。 */
    private PendingBounds pendingBounds;

    private ClientBuildHost() {
    }

    public void init() {
        // 身份持久化：重启后同名 Agent 复用原 agentId / taskId / claimId，
        // 服务端认领可以直接续租，不会留下死 Agent 把后来者挡在队列里。
        var mc = net.minecraft.client.Minecraft.getInstance();
        agents = new AgentRegistry(mc.gameDirectory.toPath());
        AgentRegistry.Slot previous = agents.latest();
        if (previous != null && !previous.taskId.isBlank()) {
            BuilderMod.LOGGER.info("[建造] 已恢复 {} 个外部 Agent 身份，最近一个是 {} / 任务 {} / 认领 {}",
                    agents.size(), previous.agentId, previous.taskId,
                    previous.claimId.isBlank() ? "无" : previous.claimId);
        }
        if (!BuilderConfig.mcpEnabled()) {
            BuilderMod.LOGGER.info("[建造] 客户端 MCP 已关闭（mcpEnabled=false）");
            return;
        }
        server = new McpServer(BuilderConfig.mcpToken(), this::tools, this::callTool);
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
        sessions.clear();
        states.clear();
        // 客户端退出即所有 Agent 掉线；服务端认领靠租约到期自动回收，不会永久占空间
        agents.clear();
        RegionPreviewRenderer.clear();
        mainQueue.clear();
        logsByTask.clear();
        synchronized (pools) {
            for (int i = 0; i < pools.length; i++) {
                if (pools[i] != null) {
                    pools[i].shutdownNow();
                    pools[i] = null;
                }
            }
        }
    }

    public void onState(ClientState state) {
        if (state == null || state.taskId == null || state.taskId.isBlank()) {
            return;
        }
        states.put(state.taskId, state);
        Session current = sessions.get(state.taskId);
        if (current != null && (!current.regionId.equals(state.activeRegionId)
                || current.forbiddenSignature != forbiddenSignature(state))) {
            sessions.remove(state.taskId);
            logLine(state.taskId, "区域或禁建区已变化，旧局部会话已卸载");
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
        Runnable task;
        int guard = 0;
        while ((task = mainQueue.poll()) != null && guard++ < 64) {
            try {
                task.run();
            } catch (Exception e) {
                BuilderMod.LOGGER.warn("[建造] 客户端 MCP 任务异常：{}", e.toString());
            }
        }
        checkPendingBounds();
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
        if (!sameBounds(held.bounds().toArray(), pending.target)) {
            return;
        }
        pendingBounds = null;
        sessions.remove(pending.taskId);
        JsonObject out = new JsonObject();
        out.addProperty("approved", true);
        out.add("bounds", Json.GSON.toJsonTree(pending.target));
        out.addProperty("volume", Bounds.fromArray(pending.target).volume());
        out.addProperty("note", "范围已生效，本地 VoxelWorld 已重置为新范围");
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

    private JsonArray tools() {
        JsonArray array = new JsonArray();
        // 本地建模工具（read_state / list_materials / place_blocks / draw_shape / remove_blocks / capture）
        // 已是 MCP 原生形式，直接并入；agentId 由下方统一注入。
        array.addAll(AgentTools.definitions());
        array.add(tool("agent_register",
                "注册一个 Agent，取得 agentId 与专属 taskId。多个 Agent 可并行建造，数量不设上限："
                        + "每个 Agent 独占一个任务，因此各有独立的局部世界、区域树、聚焦区与提交队列，互不踩踏。"
                        + "留空 taskId 新建专属任务，并继承玩家手杖当前选定的总根区（对 agent 只读）——"
                        + "玩家须先手持手杖左键两点选好总根区；注册任务建模前要 claim_bounds。"
                        + "单 Agent 简单建造无需注册：手持手杖并省略 agentId 即可直接使用当前任务。"
                        + "传 taskId 可独占复用手杖已建立的任务，已被别的 Agent 占用则拒绝。"
                        + "注册后每个工具调用都带上 agentId；不带 agentId 则回退到玩家手持手杖的单人链路。",
                """
                        {"type":"object","properties":{
                          "name":{"type":"string","description":"Agent 名字，便于日志与 list_agents 区分"},
                          "taskId":{"type":"string","description":"可选：独占复用已有任务；留空则新建专属任务"}
                        }}"""));
        array.add(tool("agent_heartbeat",
                "Agent 心跳：刷新活跃时间，并在已认领时顺带续租（等价 renew_claim）。"
                        + "建议每 30~60 秒调用一次；租约到期未续租，认领会被自动释放、空间让给排队者。",
                """
                        {"type":"object","properties":{
                          "agentId":{"type":"string"},
                          "leaseSeconds":{"type":"integer","description":"续租秒数，默认取配置 claimLeaseSeconds"}
                        },"required":["agentId"]}"""));
        array.add(tool("agent_leave",
                "注销 Agent：释放它的全部认领并晋升排队者，清掉本地会话。"
                        + "已提交到世界的方块保留，接手的 Agent 用 resume 载入继续建。"
                        + "还有未提交改动时会被拒绝，确要放弃传 force=true。",
                """
                        {"type":"object","properties":{
                          "agentId":{"type":"string"},
                          "force":{"type":"boolean","description":"true=放弃未提交改动强行注销"}
                        },"required":["agentId"]}"""));
        array.add(tool("list_agents",
                "列出全部在线 Agent：agentId / 名字 / taskId / claimId / 空闲秒数 / 本地格数 / 是否有未提交改动。"
                        + "用于多 Agent 协作时查看谁在建哪块、谁还占着空间。",
                "{\"type\":\"object\",\"properties\":{}}"));
        array.add(tool("claim_bounds",
                "在玩家总根区下认领一块建造空间，自动创建（或复用）一个一级子区（L1）并聚焦——根区保持不变。"
                        + "根区由玩家手杖选定、对 agent 只读；认领范围必须完整落在总根区内。"
                        + "同维度内 ACTIVE 认领的包围盒互不相交，这是「两个 Agent 不会写同一格」的硬保证。"
                        + "空间被占时传 wait=true 排队（先到先得），排队期间不能 submit_build；"
                        + "轮询 renew_claim / list_claims 看 state 变 ACTIVE 后即可建模。"
                        + "认领带租约，必须周期性 renew_claim 或 agent_heartbeat 续租。回执带 regionId（聚焦的一级子区）。",
                """
                        {"type":"object","properties":{
                          "agentId":{"type":"string"},
                          "bounds":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6,
                                    "description":"绝对坐标 [x1,y1,z1,x2,y2,z2]"},
                          "wait":{"type":"boolean","description":"true=空间被占时排队而不是直接失败"},
                          "leaseSeconds":{"type":"integer","description":"租约秒数，默认取配置 claimLeaseSeconds"}
                        },"required":["agentId","bounds"]}"""));
        array.add(tool("renew_claim",
                "续租认领（心跳）。返回 state / queuePosition / leaseSecondsLeft；"
                        + "排队中的认领同样要续租，否则会被判死释放。认领已被回收时报错，需重新 claim_bounds。",
                """
                        {"type":"object","properties":{
                          "agentId":{"type":"string"},
                          "claimId":{"type":"string","description":"可选，默认本任务的认领"},
                          "leaseSeconds":{"type":"integer"}
                        },"required":["agentId"]}"""));
        array.add(tool("release_claim",
                "释放认领，把空间让给排队者（立即晋升）。已提交的方块留在世界里；"
                        + "建完一个区域务必释放，否则别的 Agent 只能一直排队。",
                """
                        {"type":"object","properties":{
                          "agentId":{"type":"string"},
                          "claimId":{"type":"string","description":"可选，默认本任务的认领"},
                          "reason":{"type":"string"}
                        },"required":["agentId"]}"""));
        array.add(tool("list_claims",
                "列出全部认领与排队情况：claimId / agentId / taskId / bounds / state(ACTIVE|WAITING) / "
                        + "queuePosition / 租约剩余秒数。用于判断空间是否空闲、前面排了几个人。",
                """
                        {"type":"object","properties":{
                          "agentId":{"type":"string","description":"可选，仅用于路由到某个任务"}
                        }}"""));
        array.add(tool("get_context",
                "读取目标任务 id、选区与本地建模状态。开始建造前先调它。"
                        + "多 Agent：带 agentId 读自己的任务；不带则读玩家手持「外部建造手杖」的任务，"
                        + "返回 held=false 说明既没带 agentId 也没拿手杖。",
                """
                        {"type":"object","properties":{
                          "agentId":{"type":"string","description":"可选：指定要读取的 Agent 任务"}
                        }}"""));
        array.add(tool("list_regions",
                "列出根建造区与所有递归细分区（名称、描述、parentId、状态、进度、边界），并返回 activeRegionId。",
                "{\"type\":\"object\",\"properties\":{}}"));
        array.add(tool("create_region",
                "在父区域内创建细分区；bounds 必须完整位于父区域。默认聚焦新区域，后续建模只载入它。"
                        + "嵌套最多 2 层：根区→一级子区（L1）→二级子区（L2），二级子区不能再创建子区（会被拒绝）。"
                        + "claim_bounds 已自动建好一级子区，通常只需在其下再划二级子区。"
                        + "focus=true 会切换聚焦并卸载旧区本地会话：有未提交增量时会被拒绝，"
                        + "先 submit_build 落盘再建下一区；只想登记区域不切聚焦就传 focus=false。",
                """
                        {"type":"object","properties":{
                          "parentId":{"type":"string"},"name":{"type":"string"},
                          "description":{"type":"string"},"focus":{"type":"boolean"},
                          "force":{"type":"boolean","description":"true=明知有未提交增量仍强行切区（会丢弃这些改动）"},
                          "bounds":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6}
                        },"required":["name","bounds"]}"""));
        array.add(tool("update_region",
                "更新区域名称、描述、PLANNED/IN_PROGRESS/DONE 状态、0..100 进度；也可调整非根区域 bounds。"
                        + "根区（root）玩家专属：agent 不能修改根区的任何字段，只能改一级/二级子区。",
                """
                        {"type":"object","properties":{
                          "id":{"type":"string"},"name":{"type":"string"},"description":{"type":"string"},
                          "status":{"type":"string","enum":["PLANNED","IN_PROGRESS","DONE"]},
                          "progress":{"type":"integer"},"bounds":{"type":"array","items":{"type":"integer"}}
                        }}"""));
        array.add(tool("focus_region",
                "聚焦一个区域并建立独立局部体素会话；不会加载整个根工程。可直接从 A 区切到 B 区，不必先退出。"
                        + "退出聚焦回根建造区：传 id=\"root\" 或 root=true。"
                        + "切换会卸载旧区的本地会话：有未提交增量时会被拒绝，正确顺序是"
                        + "submit_build 落盘 → get_build_status 等到 done → update_region 标 DONE/100 → 再切下一区；"
                        + "确实要放弃未提交改动才传 force=true。回执带 previousRegionId 与 commitBusy 提示。",
                """
                        {"type":"object","properties":{
                          "id":{"type":"string","description":"目标区域 id；root 表示退出聚焦回根建造区"},
                          "root":{"type":"boolean","description":"true 等价于 id=root"},
                          "force":{"type":"boolean","description":"true=明知有未提交增量仍强行切区（会丢弃这些改动）"}
                        }}"""));
        array.add(tool("delete_region",
                "删除一个非根区域及其全部后代；不会删除已经放入世界的方块。"
                        + "若删的是当前聚焦区或其祖先，聚焦会回退到父级并卸载本地会话："
                        + "有未提交增量时会被拒绝，先 submit_build 或传 force=true 放弃。",
                """
                        {"type":"object","properties":{
                          "id":{"type":"string"},
                          "force":{"type":"boolean","description":"true=明知有未提交增量仍强行删除（会丢弃这些改动）"}
                        },"required":["id"]}"""));
        array.add(tool("list_forbidden_zones",
                "列出所有独立禁建区；禁建区可以超出根建造区。",
                "{\"type\":\"object\",\"properties\":{}}"));
        array.add(tool("create_forbidden",
                "创建独立禁建区。建模时过滤，服务端实际放置时再次强制拦截。",
                """
                        {"type":"object","properties":{
                          "name":{"type":"string"},"description":{"type":"string"},
                          "bounds":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6}
                        },"required":["bounds"]}"""));
        array.add(tool("delete_forbidden",
                "按 id 删除禁建区。",
                "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"}},\"required\":[\"id\"]}"));
        array.add(tool("validate_build",
                "提交前确定性校验局部体素：区域/禁建区、预期包围盒、X/Z 镜像对称、连通分量与孤立方块；"
                        + "建筑学校验额外查悬空（floatingBlocks + floatingSamples 给出可修坐标）；"
                        + "度量层返回 development（土地开发率 developmentRate/regionDevelopmentRate + 构件完整度 "
                        + "componentCounts/hasWall/hasRoof/hasFloor），取代裸覆盖率。"
                        + "发现错位、悬空或方向问题时先按可修坐标修正，不要直接提交。",
                """
                        {"type":"object","properties":{
                          "expectedBounds":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6},
                          "symmetry":{"type":"string","enum":["NONE","X","Z","BOTH"]},
                          "maxComponents":{"type":"integer","description":"允许的 6 邻接连通分量数，默认不限制"}
                        }}"""));
        array.add(tool("request_bounds",
                "带 agentId 时等价于 claim_bounds：在玩家总根区下认领一块空间并自动建一级子区聚焦（根区玩家专属、agent 不能改）。"
                        + "不带 agentId 是玩家单人手杖链路：设定手杖根建造范围（绝对世界坐标），写回物品并刷新选区，"
                        + "成功返回 approved=true 与生效 bounds；status=pending 说明还没同步完，稍后用 get_context 复查。"
                        + "agent 要施工请用 claim_bounds 认领总根区内的一级子区，不要试图改根区。",
                """
                        {"type":"object","properties":{
                          "bounds":{"type":"array","items":{"type":"integer"},
                            "description":"[x1,y1,z1,x2,y2,z2] 六个绝对坐标"},
                          "reason":{"type":"string","description":"为什么需要这个范围，仅写进日志"}
                        },"required":["bounds"]}"""));
        array.add(tool("survey_terrain",
                "一次调用读懂选区原始地形，规划建造前先用它（不要靠 groundSamples 几个点猜地面）。返回："
                        + "heightmap 每列地表 Y（最高自然地形或既有建筑表面，水/树不计入）、cover 俯瞰覆盖码、"
                        + "ascii 地形图（海拔色带 + 水域~ / 岩浆! / 树T / 既有建筑#）、elevation 起伏统计、"
                        + "slope 坡度分布、water/lava/vegetation/structures 分布与范围、sections 两条剖面、"
                        + "platform 最大近似平整台地（建议基准面 Y、水平范围、挖填土方估算）与 advice 落地建议。"
                        + "默认读当前聚焦区；root=true 读根区；regionId 读任意已存在区域（无需聚焦）；region 传绝对坐标子范围。"
                        + "大区域自动按 step 降采样（每格代表 step×step），需要逐格原始方块时再用 read_world。",
                """
                        {"type":"object","properties":{
                          "regionId":{"type":"string"},"root":{"type":"boolean"},
                          "region":{"type":"array","items":{"type":"integer"},
                            "description":"可选绝对坐标子范围 [x1,y1,z1,x2,y2,z2]，必须位于根区内"},
                          "step":{"type":"integer","description":"采样步长，默认按 maxGrid 自动；1=逐列"},
                          "maxGrid":{"type":"integer","description":"每轴最多采样列数，默认 48，上限 96"},
                          "tolerance":{"type":"integer","description":"台地平整容差（格），默认 1"},
                          "detail":{"type":"string","enum":["full","compact"],
                            "description":"compact 省略数值网格，只留 ASCII 与统计，省 token"},
                          "scanBudget":{"type":"integer","description":"单次最多读取格数，默认 262144，上限 1048576"}
                        }}"""));
        array.add(tool("read_world",
                "分页读取选区逐格原始非空气方块（绝对坐标 + 方块 id），用于细节核对；"
                        + "整体地形规划请用 survey_terrain。建造全程可随时自主调用。默认读取当前聚焦区域；root=true 读取根区；"
                        + "regionId 可检测任意已存在区域（无需先聚焦）；region 传绝对坐标子范围。"
                        + "hasMore=true 时把 nextCursor 原样带入下一次调用，直到扫描完成。单次扫描预算不等于总量上限。",
                """
                        {"type":"object","properties":{
                          "region":{"type":"array","items":{"type":"integer"},
                            "description":"可选绝对坐标子范围 [x1,y1,z1,x2,y2,z2]"},
                          "regionId":{"type":"string"},"root":{"type":"boolean"},
                          "cursor":{"type":"array","items":{"type":"integer"},"description":"上一响应的 nextCursor [x,y,z]"},
                          "limit":{"type":"integer","description":"最多返回多少非空气方块，默认 4096，上限 8192"},
                          "scanBudget":{"type":"integer","description":"单次最多扫描格数，默认 32768，上限 131072"}
                        }}"""));
        array.add(tool("get_build_status",
                "查询服务端该任务的归档版本、状态、实际写入格数与是否仍在写入队列。"
                        + "submit_build 是异步的，用它确认是否真的完成了。",
                "{\"type\":\"object\",\"properties\":{}}"));
        array.add(tool("resume",
                "按区域分页恢复本地 VoxelWorld：客户端重启、切换聚焦或本地状态丢失后调用，载入后即可在已有建筑上加建。"
                        + "submit_build 完成即归档完整方块图；若该区域没有归档（例如直接写进世界的旧建筑），"
                        + "会回退扫描真实世界（仅已加载区块、体积不超过 200 万）作为恢复来源。"
                        + "默认恢复当前聚焦区；regionId 指定任意区域；hasMore=true 时把 nextOffset 带入下一次调用直到恢复完。",
                """
                        {"type":"object","properties":{
                          "regionId":{"type":"string","description":"要恢复的区域 id，默认当前聚焦区"},
                          "offset":{"type":"integer","description":"分页起点，默认 0"},
                          "limit":{"type":"integer","description":"单页方块数，默认 4096，上限 8192"}
                        }}"""));
        array.add(tool("list_versions",
                "列出该任务所有可回滚的归档版本与当前版本，回滚前先用它确认版本号。",
                "{\"type\":\"object\",\"properties\":{}}"));
        array.add(tool("revert",
                "把世界回滚到某个归档版本：方块按 blocksPerTick 排队写回，"
                        + "之后用 get_build_status 确认完成。不填 version 默认回到上一版。",
                """
                        {"type":"object","properties":{
                          "version":{"type":"integer","description":"目标版本号，留空为上一版"}
                        }}"""));
        array.add(tool("submit_build",
                "把本地建模结果提交给服务器写入世界。几何编译与拍照渲染都已在客户端完成，这一步只发送方块。"
                        + "**每完成一个可独立成立的建造部分就调用一次**（地基 / 墙体 / 屋顶 / 室内），"
                        + "不要攒到最后：工具轮用尽或对话中断时本地体素会直接丢失，世界一格都没有。"
                        + "服务端按区块预算写入；提交后保留当前局部会话，可继续增量加建。",
                """
                        {"type":"object","properties":{
                          "summary":{"type":"string","description":"本轮建造说明"},
                          "force":{"type":"boolean","description":"true=越过准入背压/上次未落盘门禁强行提交（慎用）"}
                        }}"""));
        array.add(tool("submit_admission",
                "提交前预检背压闸门（不发送方块）：返回 allowed / pendingBlocks / capacity / retryAfterMs，"
                        + "以及上一次提交是否已 durable 落盘。submit_build 内部也会先过这道闸；"
                        + "想提前知道现在能不能提交、要等多久，先调它。throttled 时按 retryAfterMs 稍后再 submit_build。",
                """
                        {"type":"object","properties":{
                          "requestedBlocks":{"type":"integer","description":"打算提交多少格，用于估算等待时间，默认按本地未提交量"}
                        }}"""));
        array.add(tool("review_build",
                "主 Agent 验收（多 Agent 分区建造完成后必跑）：跨区检查邻区衔接 / 错位 / 建造质量。"
                        + "以各任务归档的建造方块为干净数据源（无地形噪声），按当前维度 ACTIVE 认领逐区载入，"
                        + "返回 regions[]（每区 builtBlocks / floatingBlocks / components / finished / occupiedBounds）"
                        + "与 seams[]（相邻区接缝：axis / interfaceCoord / alignedColumns / gapColumns / "
                        + "heightMismatchColumns / maxOffset / samples 可修坐标 / verdict）。"
                        + "顶层 pass=true 表示接缝对齐、无悬空、各区完工；advice 给出可执行修复建议。"
                        + "gap>0 的接缝断开派对应子 Agent 补缝，heightMismatch 按 samples.offset 对齐标高，"
                        + "修复后重跑直到 pass=true，再 capture(mode=world) 人眼复核。通常由主 Agent 调用。",
                """
                        {"type":"object","properties":{
                          "gap":{"type":"integer","description":"邻区间距阈值（格），≤gap 视为相邻做接缝分析，默认 1，上限 8"},
                          "maxSamples":{"type":"integer","description":"每条接缝最多采样多少列，默认 600"},
                          "scanBudget":{"type":"integer","description":"归档方块扫描总预算，默认 400000"}
                        }}"""));
        array.add(tool("build_component",
                "语义构件（默认建造路径）：声明意图，系统产出「构造即正确」的几何，自动贴地、闭合、连续。"
                        + "优先用它而不是手搓 draw_shape：墙基分段台地化不贴山成丝带、陡坡自动切段不留竖洞、"
                        + "转角列必覆盖、连续女墙 + 步道 + 门塔同高、屋顶闭合、楼梯朝向正确。"
                        + "type 可选 wall / roof / stair / terrace / tower / arch / room / floor。"
                        + "通用参数：block（按构件类型映射主材）、palette 对象（wall/roof/roofTrim/floor/trim/foundation/glass/door 等配色）、"
                        + "footprint=[x1,z1,x2,z2] 或 center=[x,z]+radius 或 path=[[x,z],...] 或 from/to 定位。"
                        + "wall：path(≥2 点)/h/thick/parapet/walkway/maxStep/base=terrain|level/level/closed/gates/gateWidth/gateHeight；"
                        + "roof：footprint、style=gable|hip|flat|cone|dome、pitch、overhang、wallTop、gableClosed；"
                        + "stair：from/to、width、step；terrace：footprint、levels；tower：center、radius、h、crenel；"
                        + "arch：from/to、span、rise；room：footprint、floorY、h、对称 windows/windowEvery/windowHeight、doorSide/doorWidth；floor：footprint、y、block。"
                        + "每次调用记入参数化意图日志（落盘），崩溃后可 replay_intents 幂等重建。"
                        + "结果在本地，核对后 submit_build 落进世界；单次格数超上限会 truncated 并提示拆分。",
                """
                        {"type":"object","properties":{
                          "type":{"type":"string","enum":["wall","roof","stair","terrace","tower","arch","room","floor"]},
                          "block":{"type":"string","description":"主材方块 id"},
                          "palette":{"type":"object","description":"分配色；支持 wall/roof/roofTrim/floor/trim/foundation/glass/door/stair/fence/light -> 方块 id",
                            "properties":{"wall":{"type":"string"},"roof":{"type":"string"},"roofTrim":{"type":"string"},
                              "floor":{"type":"string"},"trim":{"type":"string"},"foundation":{"type":"string"},
                              "glass":{"type":"string"},"door":{"type":"string"},"stair":{"type":"string"},
                              "fence":{"type":"string"},"light":{"type":"string"}}},
                          "footprint":{"type":"array","items":{"type":"integer"},"minItems":4,"maxItems":4,
                            "description":"[x1,z1,x2,z2] 占地范围"},
                          "center":{"type":"array","items":{"type":"integer"},"minItems":2,"maxItems":2},
                          "radius":{"type":"integer"},
                          "path":{"type":"array","items":{"type":"array","items":{"type":"integer"},"minItems":2,"maxItems":2},
                            "description":"[[x,z],...] 路径点（墙/屋顶脊线）"},
                          "from":{"type":"array","items":{"type":"integer"},"minItems":3,"maxItems":3},
                          "to":{"type":"array","items":{"type":"integer"},"minItems":3,"maxItems":3},
                          "h":{"type":"integer"},"thick":{"type":"integer"},"height":{"type":"integer"},
                          "floorY":{"type":"integer","description":"room 地板绝对 Y；省略时贴合地形最高列"},
                          "ceiling":{"type":"boolean","description":"room 是否封闭天花，默认 true"},
                          "windows":{"type":"boolean","description":"room 是否按间隔生成对称窗户，默认 true"},
                          "windowEvery":{"type":"integer","minimum":1,"description":"窗户间隔，默认 3"},
                          "windowHeight":{"type":"integer","minimum":1,"description":"窗户高度，默认 1"},
                          "doorSide":{"type":"string","enum":["north","south","east","west"],"description":"门所在外墙，默认 south"},
                          "doorWidth":{"type":"integer","minimum":1,"description":"门洞宽度；默认 2，会生成完整双扇门"},
                          "doorHeight":{"type":"integer","minimum":2,"maximum":2,"description":"原版门固定为 2 格高"},
                          "style":{"type":"string","enum":["gable","hip","flat","cone","dome"],"description":"屋顶样式，默认 gable"},
                          "pitch":{"type":"number"},"overhang":{"type":"integer","minimum":0},"wallTop":{"type":"integer"},
                          "gableClosed":{"type":"boolean","description":"style=gable 时是否补齐两端山墙，默认 true"},
                          "closed":{"type":"boolean"},"parapet":{"type":"boolean"},"walkway":{"type":"boolean"},
                          "base":{"type":"string","enum":["terrain","level"]},"level":{"type":"integer"},
                          "maxStep":{"type":"integer"},"gates":{"type":"array"},
                          "gateWidth":{"type":"integer"},"gateHeight":{"type":"integer"},
                          "width":{"type":"integer"},"levels":{"type":"integer"},"span":{"type":"integer"},
                          "rise":{"type":"integer"},"crenel":{"type":"boolean"},"step":{"type":"integer"}
                        },"required":["type"]}"""));
        array.add(tool("replay_intents",
                "幂等重放本任务的参数化意图日志（build_component 逐次记录、已落盘）：崩溃重启或本地丢失后，"
                        + "不必靠记忆重建，直接重放即可确定性收敛到同一几何。重放是覆盖式的，可反复调用。"
                        + "结果在本地，核对后 submit_build 落进世界。返回 replayed / failed / byType / errors。",
                "{\"type\":\"object\",\"properties\":{}}"));
        array.add(tool("clear_local",
                "清空本地体素会话与提交基线（不动服务端世界与已提交版本）。"
                        + "用于本地体量达上限后重置、或放弃当前未提交草稿重来。"
                        + "还有未提交改动时需 force=true 才肯清，防止误丢。",
                """
                        {"type":"object","properties":{
                          "force":{"type":"boolean","description":"true=明知有未提交改动仍清空"}
                        }}"""));
        array.add(tool("ground_columns",
                "地形一等公民查询：逐列返回 groundY（地表 Y）/ surface（表面方块 id）/ water（是否水面）/ "
                        + "tree（是否树冠）以及土方估算，供构件贴地与挖填规划。比 survey_terrain 的粗高度图更精确（1 格分辨率）。"
                        + "默认读当前聚焦区；root=true 读根区；region 传绝对坐标子范围。受 maxLoadedWorldBlocks 收敛。",
                """
                        {"type":"object","properties":{
                          "region":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6},
                          "root":{"type":"boolean"},"regionId":{"type":"string"},
                          "step":{"type":"integer","description":"采样步长，默认 1=逐列"},
                          "maxColumns":{"type":"integer","description":"最多返回多少列"}
                        }}"""));
        array.add(tool("load_world",
                "强制加载指定范围的区块（getChunk require=true），让 resume / read_world / survey_terrain / capture(world) "
                        + "能读到原本未加载的地形。拍照或恢复前若回执提示 unloadedColumns>0，先调它再重试。"
                        + "受 maxLoadedWorldBlocks 与区块数上限约束，超限会拒绝并提示缩小范围。",
                """
                        {"type":"object","properties":{
                          "region":{"type":"array","items":{"type":"integer"},"minItems":6,"maxItems":6,
                            "description":"[x1,y1,z1,x2,y2,z2] 要加载的范围"},
                          "root":{"type":"boolean"},"regionId":{"type":"string"}
                        }}"""));
        array.add(tool("reconcile",
                "对账：比较本地意图/体素与服务端归档/真实世界，列出缺失与多余，供崩溃后 diff(intent, world) 修复。"
                        + "返回差异坐标与补差建议；通常配合 replay_intents 或 resume 使用。",
                """
                        {"type":"object","properties":{
                          "regionId":{"type":"string"},"root":{"type":"boolean"},
                          "maxBlocks":{"type":"integer","description":"最多对账多少格"}
                        }}"""));
        // 多 Agent：给每个工具统一补上 agentId，外部 Agent 才能把调用路由到自己的任务。
        // 不传 agentId 时仍作用于玩家手持手杖的任务，单人旧用法完全不变。
        for (JsonElement element : array) {
            JsonObject schema = element.getAsJsonObject().getAsJsonObject("inputSchema");
            if (schema == null) {
                continue;
            }
            JsonObject properties = schema.has("properties") && schema.get("properties").isJsonObject()
                    ? schema.getAsJsonObject("properties") : new JsonObject();
            if (!properties.has("agentId")) {
                JsonObject agentId = new JsonObject();
                agentId.addProperty("type", "string");
                agentId.addProperty("description", "多 Agent 并行时必填：agent_register 返回的 agentId；"
                        + "留空则作用于玩家手持手杖的任务");
                properties.add("agentId", agentId);
            }
            schema.add("properties", properties);
        }
        return array;
    }

    private static JsonObject tool(String name, String description, String schema) {
        JsonObject tool = new JsonObject();
        tool.addProperty("name", name);
        tool.addProperty("description", description);
        JsonObject parsed = Json.GSON.fromJson(schema, JsonObject.class);
        tool.add("inputSchema", parsed == null ? new JsonObject() : parsed);
        return tool;
    }

    private JsonObject callTool(String name, JsonObject args) {
        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        mainQueue.add(() -> dispatch(name, args, future));
        boolean query = switch (name) {
            case "read_world", "survey_terrain", "get_build_status", "resume", "list_versions", "revert",
                    "list_regions", "create_region", "update_region", "delete_region", "focus_region",
                    "list_forbidden_zones", "create_forbidden", "delete_forbidden", "request_bounds",
                    "claim_bounds", "release_claim", "renew_claim", "list_claims" -> true;
            default -> false;
        };
        int timeout = "resume".equals(name) ? Math.max(60, BuilderConfig.mcpToolTimeoutSeconds())
                : query ? 20 : Math.max(30, BuilderConfig.mcpToolTimeoutSeconds());
        try {
            return future.get(timeout, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return error("工具 " + name + " 超时（客户端是否卡住 / 是否在单人存档中？）");
        } catch (Exception e) {
            return error("工具 " + name + " 失败：" + e);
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
            sendQuery("resume", resumeArgs, resumeFuture);
            resumeFuture.whenComplete((result, throwable) -> {
                if (throwable != null) {
                    safe.accept(error(throwable.getMessage()));
                    return;
                }
                if (result.has("error")) {
                    safe.accept(result);
                    return;
                }
                if (session.world.size() == 0) {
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

    private void dispatch(String name, JsonObject args, CompletableFuture<JsonObject> future) {
        try {
            switch (name) {
                case "agent_register" -> agentRegister(args, future);
                case "agent_heartbeat" -> agentHeartbeat(args, future);
                case "agent_leave" -> agentLeave(args, future);
                case "list_agents" -> future.complete(listAgents());
                case "get_context" -> future.complete(context(args));
                case "request_bounds" -> requestBounds(args, future);
                case "submit_build" -> submitBuild(args, future);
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
                        "read_world", "survey_terrain", "ground_columns", "load_world", "submit_admission",
                        "review_build",
                        "get_build_status", "resume", "reconcile", "list_versions", "revert",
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
                case "validate_build" -> {
                    String validationTask = targetTask(args);
                    String poolKey = validationTask == null ? "validation" : validationTask;
                    Session validationSession = validationTask == null ? null : sessions.get(validationTask);
                    poolFor(poolKey).execute(() -> {
                        try {
                            future.complete(validateBuild(validationSession, args));
                        } catch (Exception e) {
                            future.complete(error("几何校验异常：" + e));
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
     * 有未提交增量且本次动作确实会改变聚焦时先拒绝，除非显式 force=true 表示放弃这些改动。
     * 返回 true 表示已拦下并回执，调用方不要再发查询。
     */
    private boolean focusSwitchBlocked(String name, JsonObject args, CompletableFuture<JsonObject> future) {
        if (Json.bool(args, "force", false)) {
            return false;
        }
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
        future.complete(error("当前聚焦区还有未提交的建模改动（本地 " + session.world.size()
                + " 格，上次提交 " + session.blocksAtLastSubmit + " 格）；切换聚焦会卸载本地会话并丢掉这些成果。"
                + "正确顺序：submit_build 落盘 → get_build_status 等到 done → update_region 标记 DONE/100"
                + " → 再 focus_region 切下一区。确实要放弃这些改动就传 force=true"));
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
     * 注册一个 Agent，拿到 agentId 与专属 taskId。数量不设上限。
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
        if (attached && agents.taskTaken(attachTask)) {
            AgentRegistry.Slot owner = agents.byTask(attachTask);
            future.complete(error("任务 " + shortId(attachTask) + " 已被 Agent "
                    + (owner == null ? "?" : owner.agentId) + " 独占；"
                    + "一个 Agent 必须独占一个任务，请留空 taskId 新建自己的任务"));
            return;
        }
        AgentRegistry.Slot slot = agents.register(Json.str(args, "name", ""), attachTask, attached);
        if (slot == null) {
            future.complete(error(agents.size() >= BuilderConfig.maxConcurrentAgents()
                    ? "并发 Agent 已达上限 " + BuilderConfig.maxConcurrentAgents()
                            + "（准入控制，防止多路大体量本地世界压崩客户端）。"
                            + "请等其它 Agent agent_leave 后再注册，或调高 limits.maxConcurrentAgents"
                    : "该任务刚被其它 Agent 抢占，请重试或留空 taskId 新建"));
            return;
        }
        // 新建任务时继承玩家手杖选定的总根区（对 agent 只读）：sync 带上 rootBounds，
        // 服务端据此建立根区。之后 claim_bounds 在总根区下认领互不重叠的一级子区施工。
        HeldItem held = held();
        boolean inheritedRoot = held != null && held.bounds() != null;
        if (!attached) {
            JsonObject syncData = new JsonObject();
            if (inheritedRoot) {
                syncData.add("rootBounds", Json.GSON.toJsonTree(held.bounds().toArray()));
                syncData.addProperty("dimension", held.dimension());
            }
            PacketDistributor.sendToServer(new ModPackets.C2SAction(slot.taskId, "sync", syncData.toString()));
        }
        JsonObject out = new JsonObject();
        out.addProperty("agentId", slot.agentId);
        out.addProperty("agentName", slot.name);
        out.addProperty("taskId", slot.taskId);
        out.addProperty("attached", attached);
        out.addProperty("onlineAgents", agents.size());
        out.addProperty("inheritedRoot", !attached && inheritedRoot);
        if (!attached && inheritedRoot) {
            out.add("rootBounds", Json.GSON.toJsonTree(held.bounds().toArray()));
        }
        String rootHint = attached
                ? "已独占复用该任务；此后每个工具都带 agentId=\"" + slot.agentId + "\""
                : inheritedRoot
                ? "已新建专属任务并继承玩家总根区 " + describe(held.bounds().toArray())
                + "（根区对 agent 只读）；下一步 claim_bounds 在总根区下认领一级子区（被占可 wait=true 排队），"
                + "此后每个工具都带 agentId=\"" + slot.agentId + "\""
                : "已新建专属任务，但玩家尚未选定总根区：请玩家手持「外部建造手杖」左键两点选定总根区，"
                + "再重新 agent_register 继承（或直接在总根区确立后 claim_bounds）。此后每个工具都带 agentId=\""
                + slot.agentId + "\"";
        out.addProperty("hint", rootHint);
        logLine(slot.taskId, "Agent 注册 " + slot.name + "（" + slot.agentId + "）");
        future.complete(out);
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
            future.complete(error("该 Agent 还有未提交的建模改动；先 submit_build 落盘，"
                    + "或传 force=true 明确放弃后再注销"));
            return;
        }
        CompletableFuture<JsonObject> relay = new CompletableFuture<>();
        relay.whenComplete((result, err) -> {
            agents.leave(agentId);
            sessions.remove(slot.taskId);
            resumeTotals.remove(slot.taskId);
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
        if (slot.claimId.isBlank()) {
            relay.complete(new JsonObject());
        } else {
            sendQuery("release_claim", args, relay);
        }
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
        out.addProperty("note", "Agent 数量不设上限；每个 Agent 独占一个 taskId，"
                + "因此各有独立的局部世界、聚焦区与提交队列，可同时建造");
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
        }
        out.addProperty("onlineAgents", agents.size());
        if (taskId == null) {
            out.addProperty("held", false);
            out.addProperty("hint", "多 Agent：先 agent_register 取得 agentId，再 claim_bounds 认领选区；"
                    + "单人旧链路：让玩家手持「外部建造手杖」后再调用");
            return out;
        }
        out.addProperty("held", true);
        out.addProperty("taskId", taskId);
        ClientState state = states.get(taskId);
        HeldItem held = held();
        Bounds bounds = state != null ? state.activeBounds()
                : (held != null && taskId.equals(held.taskId()) ? held.bounds() : null);
        if (state != null) {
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
                    int y = sampleGroundY(x, z);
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
        out.addProperty("submitCount", session == null ? 0 : session.submitCount);
        out.addProperty("pendingDelta", session == null ? 0
                : Math.max(0, session.world.size() - session.blocksAtLastSubmit));
        out.addProperty("pendingChanges", hasUnsubmitted(session));
        out.addProperty("note", "几何编译与渲染都在本地且只针对当前区域；submit_build 只提交相对上次的变化，"
                + "本地删除会以 minecraft:air 传播，提交后可在当前区域继续加建");
        return out;
    }

    /** 向服务端发一次查询，等待 S2CQueryResult 回包；超时由 callTool 统一处理。 */
    private void sendQuery(String query, JsonObject args, CompletableFuture<JsonObject> future) {
        String taskId = targetTask(args);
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
        pendingQueries.put(requestId, future);
        future.whenComplete((result, error) -> {
            pendingQueries.remove(requestId);
            partialQueryResults.remove(requestId);
            // 跟踪认领状态：排队时客户端就拦下提交，避免服务端静默拒收而回执却报 submitted
            if (result == null || slot == null) {
                return;
            }
            if (("claim_bounds".equals(query) || "renew_claim".equals(query)) && result.has("state")) {
                slot.claimState = Json.str(result, "state", "");
                if (result.has("claimId")) {
                    slot.claimId = Json.str(result, "claimId", slot.claimId);
                }
                agents.persist();
            } else if ("release_claim".equals(query) && Json.bool(result, "released", false)) {
                slot.claimId = "";
                slot.claimState = "";
                agents.persist();
            }
        });
        PacketDistributor.sendToServer(new ModPackets.C2SQuery(
                taskId, requestId, query, Json.GSON.toJson(args)));
    }

    /** 服务端查询结果回调（网络线程）：只碰线程安全容器，载入世界投递回主线程。 */
    public void onQueryResult(ModPackets.S2CQueryResult payload) {
        if (payload == null) {
            return;
        }
        // 分块重组：非 last 块先缓存，last 块到达后拼接完整 JSON 再解析（单包结果 last=true 直接还原）。
        String requestId = payload.requestId();
        String chunk = payload.json() == null ? "" : payload.json();
        String full;
        if (payload.last()) {
            StringBuilder sb = partialQueryResults.remove(requestId);
            full = sb == null ? chunk : sb.append(chunk).toString();
        } else {
            partialQueryResults.computeIfAbsent(requestId, k -> new StringBuilder()).append(chunk);
            return;
        }
        JsonObject json;
        try {
            json = Json.GSON.fromJson(full, JsonObject.class);
        } catch (Exception e) {
            json = new JsonObject();
        }
        if (json == null) {
            json = new JsonObject();
        }
        if ("resume".equals(Json.str(json, "query", ""))) {
            JsonObject result = json;
            mainQueue.add(() -> handleResume(result));
            return;
        }
        if ("commit_rejected".equals(Json.str(json, "query", ""))) {
            JsonObject result = json;
            mainQueue.add(() -> handleCommitRejected(result));
            return;
        }
        CompletableFuture<JsonObject> future = pendingQueries.remove(payload.requestId());
        if (future != null) {
            future.complete(json);
        }
    }

    /**
     * 服务端拒收了某批提交（背压最后一道闸 / 校验失败）。客户端把「已提交」基线作废，
     * 下一次 submit_build 会全量重发（幂等），确保「客户端以为提交了、服务端其实丢了」不会发生。
     */
    private void handleCommitRejected(JsonObject json) {
        String taskId = Json.str(json, "taskId", "");
        Session session = sessions.get(taskId);
        if (session != null) {
            session.lastSubmitted.clear();
            session.blocksAtLastSubmit = -1;
        }
        String reason = Json.str(json, "reason", "");
        if ("partition_required".equals(reason)) {
            String hint = Json.str(json, "hint", "");
            logLine(taskId, "服务端拒收提交（多 Agent 必须先划子区）："
                    + (hint.isBlank() ? "请先 claim_bounds/create_region 划子区并聚焦再提交" : hint));
            return;
        }
        logLine(taskId, "服务端拒收提交：" + reason
                + "（待写 " + Json.integer(json, "pendingBlocks", 0)
                + "/上限 " + Json.integer(json, "capacity", 0)
                + "）；下次 submit_build 将全量重发（幂等），请 "
                + Json.integer(json, "retryAfterMs", 1000) + "ms 后重试");
    }

    /** 把归档版本灌回本地 VoxelWorld，并标记为「已提交」避免重复发送。 */
    private void handleResume(JsonObject json) {
        CompletableFuture<JsonObject> future =
                pendingQueries.remove(Json.str(json, "requestId", ""));
        if (future == null) {
            return;
        }
        String taskId = Json.str(json, "taskId", "");
        if (json.has("error")) {
            resumeTotals.remove(taskId);
            future.complete(error(Json.str(json, "error", "恢复失败")));
            return;
        }
        // Agent 任务没有手杖，只要是在线 Agent 的专属任务就允许恢复
        boolean agentTask = agents.byTask(taskId) != null;
        HeldItem held = held();
        if (taskId.isBlank() || (!agentTask && (held == null || !taskId.equals(held.taskId())))) {
            resumeTotals.remove(taskId);
            future.complete(error("任务与当前手杖 / 在线 Agent 不一致，无法恢复"));
            return;
        }
        Session session = sessionFor(sessionHandle(taskId));
        String responseRegion = Json.str(json, "regionId", session == null ? "" : session.regionId);
        if (session == null || !session.regionId.equals(responseRegion)) {
            resumeTotals.remove(taskId);
            future.complete(error("聚焦区域已变化，请重新执行 resume_build"));
            return;
        }
        JsonArray blocks = json.getAsJsonArray("blocks");
        int loaded = 0;
        if (blocks != null) {
            for (JsonElement element : blocks) {
                try {
                    JsonArray one = element.getAsJsonArray();
                    String full = one.get(3).getAsString();
                    int bracket = full.indexOf('[');
                    String block = bracket > 0 ? full.substring(0, bracket) : full;
                    String state = bracket > 0 && full.endsWith("]")
                            ? full.substring(bracket + 1, full.length() - 1) : "";
                    session.world.write(new VoxelWorld.WriteResult(),
                            one.get(0).getAsInt(), one.get(1).getAsInt(), one.get(2).getAsInt(),
                            block, state, false);
                    loaded++;
                } catch (Exception ignored) {
                    // 跳过坏条目
                }
            }
        }
        int previous = Json.integer(json, "offset", 0) == 0 ? 0 : resumeTotals.getOrDefault(taskId, 0);
        int totalLoaded = previous + loaded;
        resumeTotals.put(taskId, totalLoaded);
        if (Json.bool(json, "hasMore", false)) {
            JsonObject next = new JsonObject();
            next.addProperty("regionId", session.regionId);
            next.addProperty("offset", Json.integer(json, "nextOffset", 0));
            next.addProperty("limit", 4096);
            sendQuery("resume", next, future);
            return;
        }
        Map<Long, VoxelWorld.Voxel> snapshot = new LinkedHashMap<>();
        for (VoxelWorld.Voxel voxel : session.world.all()) {
            snapshot.put(VoxelWorld.key(voxel.x(), voxel.y(), voxel.z()), voxel);
        }
        session.lastSubmitted.clear();
        session.lastSubmitted.putAll(snapshot);
        session.blocksAtLastSubmit = snapshot.size();
        session.submittedRevision = session.revision;
        session.submitCount++;
        resumeTotals.remove(taskId);
        JsonObject out = new JsonObject();
        out.addProperty("resumed", totalLoaded);
        out.addProperty("regionId", session.regionId);
        out.addProperty("version", Json.integer(json, "version", 0));
        out.addProperty("note", "已分页恢复当前区域的局部 VoxelWorld，可继续加建；这批方块不会重复提交");
        future.complete(out);
        logLine(taskId, "从归档 v" + Json.integer(json, "version", 0)
                + " 恢复区域 " + session.regionId + "，共 " + totalLoaded + " 格");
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
        int signature = state == null ? 1 : forbiddenSignature(state);
        Session current = sessions.get(held.taskId());
        if (current != null && (!current.regionId.equals(regionId) || current.forbiddenSignature != signature)) {
            sessions.remove(held.taskId());
            current = null;
        }
        if (current == null) {
            current = new Session(held.taskId(), regionId, bounds, state);
            current.intents.addAll(loadIntents(held.taskId()));
            sessions.put(held.taskId(), current);
            logLine(held.taskId(), "建立局部会话 " + regionId + "，范围 " + bounds.display()
                    + (current.intents.isEmpty() ? "" : "，恢复意图 " + current.intents.size() + " 条"));
        }
        return current;
    }

    /** 意图日志落盘位置：config/agentcraft/intents/<taskId>.json。 */
    private static java.nio.file.Path intentsPath(String taskId) {
        return Minecraft.getInstance().gameDirectory.toPath()
                .resolve("config").resolve("agentcraft").resolve("intents").resolve(taskId + ".json");
    }

    private static List<baocup.builder.agent.component.Components.Intent> loadIntents(String taskId) {
        try {
            java.nio.file.Path path = intentsPath(taskId);
            if (!java.nio.file.Files.isRegularFile(path)) {
                return List.of();
            }
            return baocup.builder.agent.component.Components.loadIntents(
                    java.nio.file.Files.readString(path));
        } catch (Exception e) {
            return List.of();
        }
    }

    private static void persistIntents(Session session) {
        try {
            java.nio.file.Path path = intentsPath(session.taskId);
            java.nio.file.Files.createDirectories(path.getParent());
            java.nio.file.Files.writeString(path,
                    baocup.builder.agent.component.Components.intentsJson(session.intents).toString());
        } catch (Exception e) {
            BuilderMod.LOGGER.warn("[建造] 意图日志落盘失败：{}", e.toString());
        }
    }

    private JsonObject validateBuild(Session session, JsonObject args) {
        if (session == null) {
            return error("当前区域还没有局部建模；请先 draw_shape / place_blocks 或 resume_build");
        }
        JsonObject out = new JsonObject();
        out.addProperty("taskId", session.taskId);
        out.addProperty("regionId", session.regionId);
        JsonArray errors = new JsonArray();
        JsonArray warnings = new JsonArray();
        List<VoxelWorld.Voxel> voxels = session.world.all();
        Map<Long, VoxelWorld.Voxel> byKey = new HashMap<>();
        Bounds actual = Bounds.fromArray(session.world.occupiedBounds());
        int outside = 0;
        int forbidden = 0;
        JsonArray violationSamples = new JsonArray();
        JsonObject facings = new JsonObject();
        JsonObject axes = new JsonObject();
        for (VoxelWorld.Voxel voxel : voxels) {
            byKey.put(VoxelWorld.key(voxel.x(), voxel.y(), voxel.z()), voxel);
            boolean invalid = !session.bounds.contains(voxel.x(), voxel.y(), voxel.z());
            if (!invalid) {
                for (Bounds zone : session.forbiddenZones) {
                    if (zone.contains(voxel.x(), voxel.y(), voxel.z())) {
                        forbidden++;
                        invalid = true;
                        break;
                    }
                }
            } else {
                outside++;
            }
            if (invalid && violationSamples.size() < 32) {
                violationSamples.add(Json.GSON.toJsonTree(new int[]{voxel.x(), voxel.y(), voxel.z()}));
            }
            collectDirectionalProperty(facings, voxel, "facing");
            collectDirectionalProperty(axes, voxel, "axis");
        }
        if (voxels.isEmpty()) {
            errors.add("当前区域没有可提交方块");
        }
        if (outside > 0) {
            errors.add("有 " + outside + " 格超出当前区域");
        }
        if (forbidden > 0) {
            errors.add("有 " + forbidden + " 格落入禁建区");
        }
        Bounds expected = null;
        if (args != null && args.has("expectedBounds")) {
            try {
                expected = Bounds.fromArray(Json.GSON.fromJson(args.get("expectedBounds"), int[].class));
            } catch (Exception e) {
                errors.add("expectedBounds 无效：" + e.getMessage());
            }
            if (expected != null && (actual == null || !java.util.Arrays.equals(expected.toArray(), actual.toArray()))) {
                errors.add("实际包围盒与预期不一致；通常是原点、平移、+1 或镜像方向错误");
            }
        }
        String symmetry = args == null ? "NONE" : Json.str(args, "symmetry", "NONE").toUpperCase(java.util.Locale.ROOT);
        Bounds symmetryReference = expected != null ? expected : actual;
        if (symmetryReference != null && ("X".equals(symmetry) || "BOTH".equals(symmetry))) {
            symmetryErrors(byKey, symmetryReference, true, errors);
        }
        if (symmetryReference != null && ("Z".equals(symmetry) || "BOTH".equals(symmetry))) {
            symmetryErrors(byKey, symmetryReference, false, errors);
        }

        Set<Long> remaining = new HashSet<>(byKey.keySet());
        int components = 0;
        int largestComponent = 0;
        int isolated = 0;
        int[][] neighbors = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
        while (!remaining.isEmpty()) {
            long start = remaining.iterator().next();
            remaining.remove(start);
            ArrayDeque<Long> queue = new ArrayDeque<>();
            queue.add(start);
            int size = 0;
            while (!queue.isEmpty()) {
                long key = queue.removeFirst();
                VoxelWorld.Voxel voxel = byKey.get(key);
                if (voxel == null) {
                    continue;
                }
                size++;
                for (int[] delta : neighbors) {
                    long x = (long) voxel.x() + delta[0];
                    long y = (long) voxel.y() + delta[1];
                    long z = (long) voxel.z() + delta[2];
                    if (x < Integer.MIN_VALUE || x > Integer.MAX_VALUE
                            || y < Integer.MIN_VALUE || y > Integer.MAX_VALUE
                            || z < Integer.MIN_VALUE || z > Integer.MAX_VALUE) {
                        continue;
                    }
                    long neighbor = VoxelWorld.key((int) x, (int) y, (int) z);
                    if (byKey.containsKey(neighbor) && remaining.remove(neighbor)) {
                        queue.addLast(neighbor);
                    }
                }
            }
            components++;
            largestComponent = Math.max(largestComponent, size);
            if (size == 1) {
                isolated++;
            }
        }
        if (args != null && args.has("maxComponents")
                && components > Math.max(1, Json.integer(args, "maxComponents", 1))) {
            errors.add("连通分量 " + components + " 超过预期上限 " + Json.integer(args, "maxComponents", 1)
                    + "；可能存在断墙、漏块或错位碎片");
        } else if (components > 1) {
            warnings.add("检测到 " + components + " 个连通分量；若应为一个整体，请检查断点");
        }
        if (isolated > 0) {
            warnings.add("检测到 " + isolated + " 个孤立方块");
        }
        // 建筑学校验：悬空检测（无支撑路径的方块）+ 可修坐标
        architectureFloating(byKey, actual, neighbors, out, warnings);
        // 度量层：土地开发率 + 构件完整度（取代裸覆盖率）
        developmentMetrics(session, voxels, actual, out);
        out.addProperty("valid", errors.size() == 0);
        out.addProperty("blocks", voxels.size());
        out.add("actualBounds", Json.GSON.toJsonTree(actual == null ? new int[0] : actual.toArray()));
        if (expected != null) {
            out.add("expectedBounds", Json.GSON.toJsonTree(expected.toArray()));
        }
        out.addProperty("components", components);
        out.addProperty("largestComponent", largestComponent);
        out.addProperty("isolatedBlocks", isolated);
        out.add("facings", facings);
        out.add("axes", axes);
        out.add("violationSamples", violationSamples);
        out.add("errors", errors);
        out.add("warnings", warnings);
        out.addProperty("next", errors.size() == 0
                ? "校验通过；拍摄当前区域多角度预览，确认方向与形状后 submit_build"
                : "不要提交；先按 errors、实际/预期包围盒和方向统计修正局部模型");
        return out;
    }

    /**
     * 悬空检测：从「下方有实心支撑」或「结构最底层（假定落地）」的方块出发，沿 6 邻接洪泛标记有支撑路径的方块；
     * 未被标记的即悬空（无支撑的挑檐/碎片），回报数量与可修坐标。
     */
    private static void architectureFloating(Map<Long, VoxelWorld.Voxel> byKey, Bounds actual,
                                             int[][] neighbors, JsonObject out, JsonArray warnings) {
        if (byKey.isEmpty() || actual == null) {
            out.addProperty("floatingBlocks", 0);
            return;
        }
        ArrayDeque<Long> queue = new ArrayDeque<>();
        Set<Long> supported = new HashSet<>();
        for (Map.Entry<Long, VoxelWorld.Voxel> e : byKey.entrySet()) {
            VoxelWorld.Voxel v = e.getValue();
            boolean below = byKey.containsKey(VoxelWorld.key(v.x(), v.y() - 1, v.z()));
            if (below || v.y() == actual.y1) {
                if (supported.add(e.getKey())) {
                    queue.addLast(e.getKey());
                }
            }
        }
        while (!queue.isEmpty()) {
            long key = queue.removeFirst();
            VoxelWorld.Voxel v = byKey.get(key);
            if (v == null) {
                continue;
            }
            for (int[] d : neighbors) {
                long nk = VoxelWorld.key(v.x() + d[0], v.y() + d[1], v.z() + d[2]);
                if (byKey.containsKey(nk) && supported.add(nk)) {
                    queue.addLast(nk);
                }
            }
        }
        int floating = byKey.size() - supported.size();
        out.addProperty("floatingBlocks", floating);
        if (floating > 0) {
            JsonArray samples = new JsonArray();
            for (Map.Entry<Long, VoxelWorld.Voxel> e : byKey.entrySet()) {
                if (supported.contains(e.getKey())) {
                    continue;
                }
                if (samples.size() >= 32) {
                    break;
                }
                VoxelWorld.Voxel v = e.getValue();
                samples.add(Json.GSON.toJsonTree(new int[]{v.x(), v.y(), v.z()}));
            }
            out.add("floatingSamples", samples);
            warnings.add("检测到 " + floating + " 格悬空（无支撑路径）；floatingSamples 是可修坐标，"
                    + "补立柱 / 落地基础或删掉悬空碎片");
        }
    }

    /** 度量层：土地开发率（已建列/占地列、相对根选区）+ 构件完整度（意图日志统计），取代裸覆盖率。 */
    private static void developmentMetrics(Session session, List<VoxelWorld.Voxel> voxels,
                                           Bounds actual, JsonObject out) {
        Set<Long> builtColumns = new HashSet<>();
        for (VoxelWorld.Voxel v : voxels) {
            builtColumns.add(((long) v.x() << 32) ^ (v.z() & 0xffffffffL));
        }
        int developed = builtColumns.size();
        long footprint = actual == null ? 0 : (long) actual.sizeX() * actual.sizeZ();
        long regionArea = (long) session.bounds.sizeX() * session.bounds.sizeZ();
        JsonObject metrics = new JsonObject();
        metrics.addProperty("developedColumns", developed);
        metrics.addProperty("footprintColumns", footprint);
        metrics.addProperty("regionColumns", regionArea);
        metrics.addProperty("developmentRate", footprint <= 0 ? 0 : ratio4((double) developed / footprint));
        metrics.addProperty("regionDevelopmentRate", regionArea <= 0 ? 0 : ratio4((double) developed / regionArea));
        JsonObject components = new JsonObject();
        boolean hasWall = false;
        boolean hasRoof = false;
        boolean hasFloor = false;
        if (session.intents != null) {
            for (Components.Intent intent : session.intents) {
                components.addProperty(intent.type(), Json.integer(components, intent.type(), 0) + 1);
                switch (intent.type()) {
                    case "wall", "tower" -> hasWall = true;
                    case "room" -> {
                        hasWall = true;
                        hasFloor = true;
                    }
                    case "roof" -> hasRoof = true;
                    case "floor", "terrace" -> hasFloor = true;
                    default -> { }
                }
            }
        }
        metrics.add("componentCounts", components);
        metrics.addProperty("hasWall", hasWall);
        metrics.addProperty("hasRoof", hasRoof);
        metrics.addProperty("hasFloor", hasFloor);
        if (hasWall && !hasRoof) {
            metrics.addProperty("completenessHint", "有墙无屋顶：建筑尚未闭合，补 roof 构件");
        }
        out.add("development", metrics);
    }

    private static double ratio4(double v) {
        return Math.round(v * 10000) / 10000.0;
    }

    private static void collectDirectionalProperty(JsonObject out, VoxelWorld.Voxel voxel, String property) {
        String full = voxel.fullState();
        int begin = full.indexOf('[');
        if (begin < 0 || !full.endsWith("]")) {
            return;
        }
        String block = full.substring(0, begin);
        String state = full.substring(begin + 1, full.length() - 1);
        for (String entry : state.split(",")) {
            String[] pair = entry.trim().split("=", 2);
            if (pair.length == 2 && property.equals(pair[0])) {
                JsonObject counts = out.getAsJsonObject(block);
                if (counts == null) {
                    counts = new JsonObject();
                    out.add(block, counts);
                }
                counts.addProperty(pair[1], Json.integer(counts, pair[1], 0) + 1);
            }
        }
    }

    private static void symmetryErrors(Map<Long, VoxelWorld.Voxel> voxels, Bounds reference,
                                       boolean mirrorX, JsonArray errors) {
        int missing = 0;
        JsonArray samples = new JsonArray();
        for (VoxelWorld.Voxel voxel : voxels.values()) {
            long mx = mirrorX ? (long) reference.x1 + reference.x2 - voxel.x() : voxel.x();
            long mz = mirrorX ? voxel.z() : (long) reference.z1 + reference.z2 - voxel.z();
            if (mx < Integer.MIN_VALUE || mx > Integer.MAX_VALUE || mz < Integer.MIN_VALUE || mz > Integer.MAX_VALUE) {
                continue;
            }
            VoxelWorld.Voxel other = voxels.get(VoxelWorld.key((int) mx, voxel.y(), (int) mz));
            if (other == null || !other.block().equals(voxel.block())) {
                missing++;
                if (samples.size() < 16) {
                    samples.add(Json.GSON.toJsonTree(new int[]{(int) mx, voxel.y(), (int) mz}));
                }
            }
        }
        if (missing > 0) {
            JsonObject detail = new JsonObject();
            detail.addProperty("axis", mirrorX ? "X" : "Z");
            detail.addProperty("missing", missing);
            detail.add("expectedSamples", samples);
            errors.add(detail);
        }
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
     * 由主 Agent 统筹分区与验收（review_build）。单 Agent / 魔杖路径不受影响；force=true 可临时绕过。
     * 返回 true 表示已拦截并回执错误，调用方应立即 return。
     */
    private boolean multiAgentRootBlocked(String name, JsonObject args, String taskId,
                                          Session session, CompletableFuture<JsonObject> future) {
        if (!BuilderConfig.requireSubregionsMultiAgent()
                || !PARTITION_REQUIRED_TOOLS.contains(name)
                || Json.bool(args, "force", false)) {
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
                + "确需在根区建模可传 force=true（不推荐）。"));
        return true;
    }

    /**
     * 是否有未提交改动。不能只看 world.size() 与上次提交的差：纯删除会让净增量为 0 甚至负数，
     * 那样切聚焦/改选区就会静默丢掉这些删除。版本号与体积任一不一致都算有改动。
     */
    private boolean hasUnsubmitted(Session session) {
        return session != null && (session.revision != session.submittedRevision
                || session.world.size() != session.blocksAtLastSubmit);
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
        // 准入控制：单 Agent 本地体量上限。实测 5 路各持 20 万–100 万格直接把客户端压崩，
        // 这里在写入前就拒绝，并给出「先提交再清空」的可执行出路，而不是等 OOM。
        if (MUTATING_TOOLS.contains(name)
                && session.world.size() >= BuilderConfig.maxLocalVoxelsPerAgent()) {
            future.complete(error("本地体素已达上限 " + BuilderConfig.maxLocalVoxelsPerAgent()
                    + " 格（准入控制）。请先 submit_build 把这一段落进世界，"
                    + "再用 clear_local 清空局部世界后继续下一段；"
                    + "或调高 limits.maxLocalVoxelsPerAgent"));
            return;
        }
        poolFor(taskId).submit(() -> {
            try {
                ToolExecutor.Outcome outcome = session.executor.execute(
                        new ToolExecutor.ToolCall("local_" + (++callSeq), name, Json.GSON.toJson(args)));
                session.collect(outcome);
                if (MUTATING_TOOLS.contains(name)) {
                    session.revision++;
                }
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
                out.addProperty("localOnly", true);
                out.addProperty("submitHint",
                        "以上改动只在客户端本地（拍得到、世界看不到）；这一段确认后就立刻 submit_build，"
                                + "不要攒到最后一次性提交");
                int delta = session.world.size() - session.blocksAtLastSubmit;
                if (delta >= 1500) {
                    out.addProperty("warning", "距上次提交已新增 " + delta
                            + " 格：立刻调用 submit_build 把这段落进世界");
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
        if (session.world.size() >= BuilderConfig.maxLocalVoxelsPerAgent()) {
            future.complete(error("本地体素已达上限 " + BuilderConfig.maxLocalVoxelsPerAgent()
                    + " 格（准入控制）：先 submit_build 落盘，再 clear_local 清空后继续"));
            return;
        }
        String type = Json.str(args, "type", "");
        String kind = type == null ? "" : type.trim().toLowerCase();
        if (!Components.TYPES.contains(kind)) {
            future.complete(error("未知构件类型：" + type + "；可用：" + String.join(" / ", Components.TYPES)));
            return;
        }
        Bounds extent = componentExtent(args, session.bounds);
        long columns = (long) extent.sizeX() * extent.sizeZ();
        if (columns > 100000) {
            future.complete(error("构件占地 " + columns + " 列过大（>100000）：请拆成多个小构件分段建造"));
            return;
        }
        Map<Long, TerrainSurvey.Column> ground = sampleGroundColumns(extent, session.bounds);
        ComponentContext.GroundSampler sampler = ComponentContext.snapshot(ground);
        poolFor(taskId).submit(() -> {
            try {
                JsonObject out = Components.build(kind, args, session.world, session.bounds,
                        sampler, BuilderConfig.agentMaxCellsPerCall(), session.intents);
                session.revision++;
                persistIntents(session);
                out.addProperty("localOnly", true);
                out.addProperty("submitHint", "构件已建在本地（拍得到、世界看不到）；确认后立即 submit_build 落进世界");
                future.complete(out);
                logLine(taskId, "build_component " + kind + " 完成，本地累计 " + session.world.size() + " 格");
            } catch (Exception e) {
                future.complete(error("build_component 执行异常：" + e));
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
        if (session.intents.isEmpty()) {
            future.complete(error("没有可重放的意图日志：先用 build_component 建造"));
            return;
        }
        // 重放覆盖所有意图的占地：逐意图求并集再预采样
        Bounds extent = null;
        for (Components.Intent intent : session.intents) {
            Bounds e = componentExtent(intent.args(), session.bounds);
            extent = extent == null ? e : unionXZ(extent, e, session.bounds);
        }
        if (extent == null) {
            extent = session.bounds;
        }
        long columns = (long) extent.sizeX() * extent.sizeZ();
        if (columns > 100000) {
            future.complete(error("意图总占地 " + columns + " 列过大：请分批重放或先 clear_local 后逐段重建"));
            return;
        }
        Map<Long, TerrainSurvey.Column> ground = sampleGroundColumns(extent, session.bounds);
        ComponentContext.GroundSampler sampler = ComponentContext.snapshot(ground);
        List<Components.Intent> snapshot = new ArrayList<>(session.intents);
        poolFor(taskId).submit(() -> {
            try {
                JsonObject out = Components.replay(snapshot, session.world, session.bounds,
                        sampler, BuilderConfig.agentMaxCellsPerCall());
                session.revision++;
                out.addProperty("localOnly", true);
                out.addProperty("submitHint", "重放结果在本地；核对后 submit_build 落进世界");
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
        Session session = sessionFor(held);
        if (session == null) {
            future.complete(error("还没有选区：先 claim_bounds"));
            return;
        }
        boolean force = Json.bool(args, "force", false);
        if (hasUnsubmitted(session) && !force) {
            future.complete(error("还有未提交的改动（本地 " + session.world.size() + " 格）；"
                    + "先 submit_build 落盘再 clear_local，确要丢弃传 force=true"));
            return;
        }
        int before = session.world.size();
        session.world.clear();
        session.lastSubmitted.clear();
        session.blocksAtLastSubmit = 0;
        session.submittedRevision = session.revision;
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
        Bounds b = session.bounds;
        Bounds terrainBox = new Bounds(b.x1 - margin, b.y1, b.z1 - margin,
                b.x2 + margin, b.y2, b.z2 + margin);
        int[] stats = new int[1];
        List<Placement> terrain = sampleTerrain(terrainBox, budget, stats);
        poolFor(taskId).submit(() -> {
            try {
                ToolExecutor.Outcome outcome = session.executor.captureWithTerrain(
                        args, terrain, terrainBox, stats[0]);
                session.collect(outcome);
                if (outcome.result == null) {
                    future.complete(error("渲染失败，无回执"));
                    return;
                }
                JsonObject out = JsonParser.parseString(outcome.result).getAsJsonObject();
                future.complete(out);
                logLine(taskId, outcome.log);
            } catch (Exception e) {
                future.complete(error("capture(world) 失败：" + e.getMessage()));
            }
        });
    }

    /**
     * 采样真实地形：逐列自顶向下取地表外壳（树冠多取几层），跳过空气；水只记表面。
     * 在主线程调用（读 mc.level）。unloadedOut[0] 回填未加载列数。
     */
    private static List<Placement> sampleTerrain(Bounds box, int budget, int[] unloadedOut) {
        List<Placement> out = new ArrayList<>();
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            return out;
        }
        int unloaded = 0;
        int minY = level.getMinBuildHeight();
        int topProbe = level.getMaxBuildHeight() - 1;
        for (int x = box.x1; x <= box.x2 && out.size() < budget; x++) {
            for (int z = box.z1; z <= box.z2 && out.size() < budget; z++) {
                if (!level.isLoaded(new BlockPos(x, topProbe, z))) {
                    unloaded++;
                    continue;
                }
                int top = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types
                        .MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                if (top < minY) {
                    continue;
                }
                String topId = BuiltInRegistries.BLOCK.getKey(
                        level.getBlockState(new BlockPos(x, top, z)).getBlock()).toString();
                boolean tree = topId.endsWith("_leaves") || topId.endsWith("_log") || topId.endsWith("_wood");
                int depth = tree ? 24 : 6;
                int lo = Math.max(minY, top - depth);
                boolean waterSeen = false;
                for (int y = top; y >= lo && out.size() < budget; y--) {
                    BlockState st = level.getBlockState(new BlockPos(x, y, z));
                    if (st.isAir()) {
                        continue;
                    }
                    if (!st.getFluidState().isEmpty()) {
                        if (!waterSeen) {
                            out.add(new Placement(x, y, z, "minecraft:water", ""));
                            waterSeen = true;
                        }
                        continue;
                    }
                    String id = BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
                    out.add(new Placement(x, y, z, id, stateProps(st)));
                }
            }
        }
        unloadedOut[0] = unloaded;
        return out;
    }

    /** BlockState.toString() 形如 minecraft:oak_stairs[facing=east,half=bottom]，取出属性串。 */
    private static String stateProps(BlockState st) {
        String s = st.toString();
        int b = s.indexOf('[');
        int e = s.lastIndexOf(']');
        return (b >= 0 && e > b) ? s.substring(b + 1, e) : "";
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
                if (targets.size() >= cap) {
                    break;
                }
                try {
                    JsonArray it = el.getAsJsonArray();
                    targets.add(new int[]{it.get(0).getAsInt(), it.get(1).getAsInt(), it.get(2).getAsInt()});
                } catch (Exception ignored) {
                    // 跳过坏条目
                }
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
                for (int[] cell : compiled.cells()) {
                    if (targets.size() >= cap) {
                        break;
                    }
                    targets.add(cell);
                }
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
        List<int[]> toAir = new ArrayList<>();
        for (int[] c : targets) {
            if (!session.bounds.contains(c[0], c[1], c[2])) {
                continue;
            }
            BlockState st = level.getBlockState(new BlockPos(c[0], c[1], c[2]));
            if (st.isAir()) {
                continue;
            }
            String id = BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
            if (!filter.isEmpty() && !filter.contains(id)) {
                continue;
            }
            toAir.add(c);
        }
        // 3) 写空气墓碑到本地世界（覆盖既有本地体素），revision++
        VoxelWorld.WriteResult wr = new VoxelWorld.WriteResult();
        for (int[] c : toAir) {
            session.world.write(wr, c[0], c[1], c[2], "minecraft:air", "", false);
        }
        session.revision++;
        int removed = wr.placed;
        logLine(taskId, "remove_blocks(world) 标记 " + removed + " 格真实方块为空气，自动提交");
        // 4) 自动提交把空气推到服务端清除；完成后把删除计数补进回执
        JsonObject submitArgs = new JsonObject();
        submitArgs.addProperty("taskId", taskId);
        submitArgs.addProperty("auto", true);
        CompletableFuture<JsonObject> submitFuture = new CompletableFuture<>();
        submitBuild(submitArgs, submitFuture);
        submitFuture.whenComplete((res, err) -> {
            if (err != null) {
                future.complete(error("remove_blocks(world) 提交失败：" + err.getMessage()));
                return;
            }
            if (res != null) {
                res.addProperty("scope", "world");
                res.addProperty("removedWorldBlocks", removed);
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
        minX -= 3; minZ -= 3; maxX += 3; maxZ += 3;
        return new Bounds(minX, fallback.y1, minZ, maxX, fallback.y2, maxZ);
    }

    private static Bounds unionXZ(Bounds a, Bounds b, Bounds ySource) {
        return new Bounds(Math.min(a.x1, b.x1), ySource.y1, Math.min(a.z1, b.z1),
                Math.max(a.x2, b.x2), ySource.y2, Math.max(a.z2, b.z2));
    }

    /** 主线程逐列预采样地形快照（只读地表附近几格，成本低）。 */
    private static Map<Long, TerrainSurvey.Column> sampleGroundColumns(Bounds extent, Bounds yRange) {
        Map<Long, TerrainSurvey.Column> map = new HashMap<>();
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            return map;
        }
        for (int x = extent.x1; x <= extent.x2; x++) {
            for (int z = extent.z1; z <= extent.z2; z++) {
                TerrainSurvey.Column c = TerrainSurvey.column(level, x, z, yRange.y1, yRange.y2);
                map.put(ComponentContext.columnKey(x, z), c);
            }
        }
        return map;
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
                    + " 格，上次提交 " + existing.blocksAtLastSubmit + " 格）；改选区会重置本地 VoxelWorld，"
                    + "请先调用 submit_build 落盘，再调用 request_bounds"));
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
        sessions.remove(held.taskId());
        logLine(held.taskId(), "提交范围 " + describe(target) + "（" + bounds.volume() + " 格）"
                + (reason.isBlank() ? "" : "：" + reason));
    }

    /** 只保留相对上次提交的变化；被删掉的格子以 minecraft:air 返回，让服务端擦除。 */
    static List<VoxelWorld.Voxel> computeChanges(
            Map<Long, VoxelWorld.Voxel> previous, Map<Long, VoxelWorld.Voxel> current) {
        List<VoxelWorld.Voxel> changes = new ArrayList<>();
        for (Map.Entry<Long, VoxelWorld.Voxel> entry : current.entrySet()) {
            VoxelWorld.Voxel old = previous.get(entry.getKey());
            if (old == null || !old.fullState().equals(entry.getValue().fullState())) {
                changes.add(entry.getValue());
            }
        }
        for (Map.Entry<Long, VoxelWorld.Voxel> entry : previous.entrySet()) {
            if (!current.containsKey(entry.getKey())) {
                VoxelWorld.Voxel old = entry.getValue();
                changes.add(new VoxelWorld.Voxel(old.x(), old.y(), old.z(),
                        "minecraft:air", ""));
            }
        }
        return changes;
    }

    /**
     * 增量提交：只发「自上次提交以来变化的格子」，不再每次全量重发整个 VoxelWorld。
     * 本地删掉的格子会以 minecraft:air 发给服务端，让删除真正传播到世界。
     * 每包最多 BATCH_BLOCKS 格，最后一批带 last=true。
     */
    private void submitBuild(JsonObject args, CompletableFuture<JsonObject> future) {
        String taskId = targetTask(args);
        if (taskId == null) {
            future.complete(error(Json.str(args, "agentId", "").isBlank()
                    ? "请让玩家手持「外部建造手杖」并选好坐标，或先 agent_register + claim_bounds"
                    : "未知 agentId；先调用 agent_register 注册"));
            return;
        }
        // 排队中的认领还没拿到空间：客户端先拦下，避免服务端拒收但回执仍报 submitted
        AgentRegistry.Slot slot = agents.byTask(taskId);
        if (slot != null && "WAITING".equals(slot.claimState)) {
            future.complete(error("认领仍在排队，空间还没轮到你，不能提交；"
                    + "先 renew_claim / agent_heartbeat 续租并轮询到 state=ACTIVE，"
                    + "或用 list_claims 看前面排了几位"));
            return;
        }
        HeldItem held = sessionHandle(taskId);
        Session session = sessions.get(taskId);
        if (session == null) {
            future.complete(error("本地还没有任何建模；先用 draw_shape / place_blocks"));
            return;
        }
        Map<Long, VoxelWorld.Voxel> current = new LinkedHashMap<>();
        for (VoxelWorld.Voxel voxel : session.world.all()) {
            current.put(VoxelWorld.key(voxel.x(), voxel.y(), voxel.z()), voxel);
        }
        List<VoxelWorld.Voxel> changes = computeChanges(session.lastSubmitted, current);
        if (changes.isEmpty()) {
            JsonObject out = new JsonObject();
            out.addProperty("submitted", 0);
            out.addProperty("note", "自上次提交以来没有任何变化，无需提交；"
                    + "继续建模或删除后再调用");
            future.complete(out);
            return;
        }
        // 背压准入：先问服务端「现在能不能提交」，再决定发不发。宁可慢，不可崩、不可丢。
        boolean force = Json.bool(args, "force", false);
        JsonObject admissionArgs = new JsonObject();
        admissionArgs.addProperty("agentId", Json.str(args, "agentId", ""));
        admissionArgs.addProperty("blocks", changes.size());
        CompletableFuture<JsonObject> admission = new CompletableFuture<>();
        sendQuery("submit_admission", admissionArgs, admission);
        admission.whenComplete((adm, err) -> mainQueue.add(() -> {
            if (err != null || adm == null || adm.has("error")) {
                future.complete(error("提交准入查询失败："
                        + (adm != null ? Json.str(adm, "error", "") : String.valueOf(err))));
                return;
            }
            if (!Json.bool(adm, "allowed", false)) {
                JsonObject out = error(Json.str(adm, "reason", "写队列已满，暂缓提交"));
                out.addProperty("throttled", true);
                out.addProperty("retryAfterMs", Json.integer(adm, "retryAfterMs", 1000));
                out.addProperty("pendingBlocks", Json.integer(adm, "pendingBlocks", 0));
                out.addProperty("capacity", Json.integer(adm, "capacity", 0));
                future.complete(out);
                return;
            }
            // 上一批必须先落盘（durable）再发下一批：小步频繁提交，崩溃不丢。
            if (adm.has("previousSubmit") && !force) {
                JsonObject prev = adm.getAsJsonObject("previousSubmit");
                if (!Json.bool(prev, "durable", false)) {
                    JsonObject out = error("上一批提交尚未落盘（durable=false）；"
                            + "请轮询 get_build_status 到 done=true 再提交，或传 force=true 强行追加");
                    out.addProperty("retryAfterMs", 1500);
                    future.complete(out);
                    return;
                }
            }
            sendCommitBatches(session, held, changes, current, args, future);
        }));
    }

    /** 真正把增量方块分批发给服务端（已通过准入）。发完更新本地「已提交」基线。 */
    private void sendCommitBatches(Session session, HeldItem held, List<VoxelWorld.Voxel> changes,
                                   Map<Long, VoxelWorld.Voxel> current, JsonObject args,
                                   CompletableFuture<JsonObject> future) {
        int total = changes.size();
        int removed = 0;
        for (VoxelWorld.Voxel voxel : changes) {
            if ("minecraft:air".equals(voxel.fullState())) {
                removed++;
            }
        }
        String dimension = dimension();
        String summary = Json.str(args, "summary", "");
        int sent = 0;
        int batches = 0;
        int payloadBytes = 0;
        for (int start = 0; start < total; start += BATCH_BLOCKS) {
            int end = Math.min(total, start + BATCH_BLOCKS);
            JsonObject payload = new JsonObject();
            payload.addProperty("regionId", session.regionId);
            if (start == 0) {
                payload.add("bounds", Json.GSON.toJsonTree(session.bounds.toArray()));
                if (!summary.isBlank()) {
                    payload.addProperty("summary", summary);
                }
            }
            JsonArray blocks = new JsonArray();
            for (int i = start; i < end; i++) {
                VoxelWorld.Voxel voxel = changes.get(i);
                JsonArray one = new JsonArray();
                one.add(voxel.x());
                one.add(voxel.y());
                one.add(voxel.z());
                one.add(voxel.fullState());
                blocks.add(one);
            }
            payload.add("blocks", blocks);
            String json = Json.GSON.toJson(payload);
            payloadBytes += json.length();
            batches++;
            PacketDistributor.sendToServer(new ModPackets.C2SCommit(
                    held.taskId(), dimension, json, end >= total));
            sent += end - start;
        }
        session.lastSubmitted.clear();
        session.lastSubmitted.putAll(current);
        session.blocksAtLastSubmit = current.size();
        session.submittedRevision = session.revision;
        session.submitCount++;
        logLine(held.taskId(), "增量提交 " + sent + " 格（新增/修改 " + (total - removed)
                + "，删除 " + removed + "；" + batches + " 包，约 "
                + Math.max(1, payloadBytes / 1024) + " KB）"
                + (summary.isBlank() ? "" : "：" + summary));
        JsonObject out = new JsonObject();
        out.addProperty("submitted", sent);
        out.addProperty("changed", total - removed);
        out.addProperty("removed", removed);
        out.addProperty("localBlocks", current.size());
        out.addProperty("batches", batches);
        out.addProperty("payloadKb", Math.max(1, payloadBytes / 1024));
        out.addProperty("note", "只提交了相对上次提交的变化（删除以 minecraft:air 传播）；服务端先写 WAL 再分 tick 落世界。"
                + "用 get_build_status 轮询 done=true（已 fsync 落盘）后才算真正提交成功");
        future.complete(out);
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
        int max = Math.min(319, mc.level.getMaxBuildHeight() - 1);
        int min = mc.level.getMinBuildHeight() + 1;
        for (int y = max; y >= min; y--) {
            if (!mc.level.getBlockState(new BlockPos(x, y, z)).isAir()) {
                return y;
            }
        }
        return Integer.MIN_VALUE;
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
        /** 上次提交时的体素快照：只发增量，并把本地删掉的格子转成 air 发给服务端。 */
        final Map<Long, VoxelWorld.Voxel> lastSubmitted = new java.util.HashMap<>();
        int blocksAtLastSubmit;
        int submitCount;
        /** 本地改动版本号：只删方块时净增量可能为 0，靠它才能识别「有未提交改动」。 */
        int revision;
        int submittedRevision;

        Session(String taskId, String regionId, Bounds bounds, ClientState state) {
            this.taskId = taskId;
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
