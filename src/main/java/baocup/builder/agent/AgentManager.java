package baocup.builder.agent;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.LongPredicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import baocup.builder.BuilderConfig;
import baocup.builder.BuilderMod;
import baocup.builder.item.ExternalBuildWandItem;
import baocup.builder.item.ItemData;
import baocup.builder.memory.BuildMemory;
import baocup.builder.memory.BuildJournal;
import baocup.builder.memory.BuildRegion;
import baocup.builder.memory.ForbiddenZone;
import baocup.builder.memory.MemoryStore;
import baocup.builder.memory.SelectionStore;
import baocup.builder.net.ModPackets;
import baocup.builder.util.Bounds;
import baocup.builder.util.Json;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.StairBlock;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * 服务端唯一的建造调度中心：记忆、选区认领、方块提交队列、状态推送、磁盘持久化。
 *
 * 本模组不内置任何模型：造型决策全部由外部 Agent 经客户端 MCP 完成，
 * 服务端只负责空间仲裁、把提交写进世界、维护记忆与向 GUI 推送状态。
 * 每个建造物品只带一个 taskId，所有历史都挂在这个 id 对应的 BuildMemory 上。
 */
public final class AgentManager {
    private static final AgentManager INSTANCE = new AgentManager();

    private final Map<String, BuildMemory> memories = new LinkedHashMap<>();
    /** 客户端提交的方块批次队列（外部 Agent 链路）。 */
    private CommitCoordinator commits;
    private java.util.concurrent.ExecutorService archiveWorker;
    private Executor archiveIO;
    private final java.util.ArrayDeque<ArchiveQuery> archiveQueries = new java.util.ArrayDeque<>();
    private final ResumePages resumePages = new ResumePages();
    /** 服务端按维度管理认领与排队。单客户端注册数量由配置限制。 */
    private final ClaimBoard claims = new ClaimBoard();
    private final Map<String, Set<UUID>> watchers = new LinkedHashMap<>();
    private final Map<String, Long> lastOpen = new HashMap<>();
    private final Map<UUID, Long> lastSelect = new HashMap<>();
    private final Set<String> dirtyStates = new LinkedHashSet<>();
    private final SelectionStore selections = new SelectionStore();

    private MinecraftServer server;
    private MemoryStore store;
    private Path gameDir;
    private int tickCounter;

    private final java.util.function.Function<UUID,ServerPlayer> online;
    private final java.util.function.BiConsumer<ServerPlayer,net.minecraft.network.protocol.common.custom.CustomPacketPayload> outbound;

    private AgentManager() {
        this(null,PacketDistributor::sendToPlayer);
    }

    AgentManager(java.util.function.Function<UUID,ServerPlayer> players,
                 java.util.function.BiConsumer<ServerPlayer,net.minecraft.network.protocol.common.custom.CustomPacketPayload> packets) {
        this.online = players==null ? id -> server.getPlayerList().getPlayer(id) : players;
        this.outbound = packets;
    }

    public static AgentManager get() {
        return INSTANCE;
    }

    public static void init(MinecraftServer minecraftServer) {
        INSTANCE.archiveWorker = java.util.concurrent.Executors.newSingleThreadExecutor(
                Thread.ofPlatform().daemon().name("agentcraft-archive").factory());
        INSTANCE.start(minecraftServer,minecraftServer.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT));
        BlockIndex.get().loadExternal(INSTANCE.gameDir);
        selfCheck();
        // 外部 Agent 的 MCP 接口已下沉到客户端（ClientBuildHost）：每个客户端独立端口，
        // 几何编译 / VoxelWorld / 拍照渲染都在本地，服务端只负责接收方块提交。
        BuilderMod.LOGGER.info("[建造] 外部 Agent 接口在客户端开放，服务端只接收 C2SCommit 方块提交");
    }

    void start(MinecraftServer minecraftServer, Path worldFolder) {
        start(minecraftServer, worldFolder, archiveWorker == null ? Runnable::run : archiveWorker);
    }

    void start(MinecraftServer minecraftServer, Path worldFolder, java.util.concurrent.Executor io) {
        server = minecraftServer;
        archiveIO = io;
        archiveQueries.clear();
        gameDir = minecraftServer.getServerDirectory().toAbsolutePath();
        store = new MemoryStore(worldFolder);
        store.init();
        memories.clear();
        memories.putAll(store.loadAll());
        claims.clear();
        resumePages.clear();
        routes.clear();
        surveys.clear();
        watchers.clear();
        dirtyStates.clear();
        lastOpen.clear();
        lastSelect.clear();
        selections.load(store.loadSelections());
        commits = new CommitCoordinator(memories, store, new CommitEnvironment(), io);
        commits.recover();
        BuilderMod.LOGGER.info("[建造] 记忆已从 {} 恢复，共 {} 个建造任务",store.root(),memories.size());
    }

    /**
     * 启动自检：方块索引物理描述、局部世界写入与越界拒绝、独立相机离屏渲染、拍照写盘。
     * 全程 0 次模型调用，专用服务器也能跑（不依赖玩家屏幕）。
     */
    private static void selfCheck() {
        try {
            Bounds probe = new Bounds(0, 64, 0, 15, 72, 15);

            // 重力方块描述自检
            boolean sandNoted = !BlockIndex.physicsOf("minecraft:sand").isEmpty();
            boolean sandstoneClean = BlockIndex.physicsOf("minecraft:sandstone").isEmpty();
            String sandLine = BlockIndex.compactLine(BlockIndex.get().get("minecraft:sand"));
            BuilderMod.LOGGER.info("[建造] 重力方块自检：沙子有说明={} / 砂岩无误标={} / 候选说明含物理={}",
                    sandNoted, sandstoneClean, sandLine.contains("受重力影响"));

            // 局部世界自检：外壳写入 + 选区外拒绝
            VoxelWorld world = new VoxelWorld(probe);
            VoxelWorld.WriteResult write = new VoxelWorld.WriteResult();
            for (int x = probe.minX(); x <= probe.maxX(); x++) {
                for (int y = probe.minY(); y <= probe.maxY(); y++) {
                    for (int z = probe.minZ(); z <= probe.maxZ(); z++) {
                        boolean shell = x == probe.minX() || x == probe.maxX()
                                || y == probe.minY() || y == probe.maxY()
                                || z == probe.minZ() || z == probe.maxZ();
                        if (shell) {
                            world.write(write, x, y, z, "minecraft:stone_bricks", "", false);
                        }
                    }
                }
            }
            int before = write.rejections.size();
            world.write(write, probe.maxX() + 1, probe.minY(), probe.minZ(), "minecraft:stone", "", false);
            BuilderMod.LOGGER.info("[建造] 局部世界自检：写入 {} 格，越界拒绝 {} 条，占用范围 {}",
                    write.placed, write.rejections.size() - before, world.occupiedBounds());

            List<Placement> probeBlocks = world.placements();
            Map<Long, Placement> probeVoxels = new HashMap<>();
            for (Placement placement : probeBlocks) {
                probeVoxels.put(placement.key(), placement);
            }
            List<CameraPose> probeCameras = CameraRig.around(probe, 4);
            VisualRenderer.Frame frame = VisualRenderer.render(
                    probeCameras.get(0), probeVoxels, probe, 96, 64);
            BuilderMod.LOGGER.info("[建造] 离屏相机自检：{} 台机位，PNG {} 字节，建筑像素 {} / 天空像素 {}",
                    probeCameras.size(), frame.png.length, frame.blockPixels, frame.skyPixels);

            // 完整拍照链路自检：写盘 PNG + 生成报告，用完立即清理临时目录
            Path temp = Files.createTempDirectory("builder-photo-check");
            try {
                VisualInspection.Batch batch = VisualInspection.capture("_selftest", 0, probe,
                        probeBlocks, probeCameras.subList(0, 2), temp, 64, 40);
                BuilderMod.LOGGER.info("[建造] 拍照自检：写盘 {} 张 PNG，报告 {} 字",
                        batch.lines.size(), batch.localReport.length());
            } finally {
                try (var paths = Files.list(temp)) {
                    for (Path file : paths.toList()) {
                        Files.deleteIfExists(file);
                    }
                } catch (Exception ignored) {
                    // 临时文件清理失败不影响启动
                }
                Files.deleteIfExists(temp);
            }
        } catch (Exception e) {
            BuilderMod.LOGGER.warn("[建造] 启动自检失败：{}", e.toString());
        }
    }

    public static void shutdown() {
        AgentManager m = INSTANCE;
        if (m.archiveWorker != null) {
            m.archiveWorker.close();
            m.archiveWorker = null;
        }
        if (m.store != null) {
            for (BuildMemory memory : m.memories.values()) m.flushDirty(memory);
            try { m.store.saveSelections(m.selections.toJson()); }
            catch (RuntimeException ex) { BuilderMod.LOGGER.error("[建造] 关闭时选区保存失败", ex); }
        }
        m.commits = null;
        m.claims.clear();
        m.resumePages.clear();
        m.routes.clear();
        m.archiveQueries.clear();
        m.archiveIO = null;
        m.surveys.clear();
        m.dirtyStates.clear();
        m.server = null;
    }

    // ------------------------------------------------------------------
    // 记忆与选区
    // ------------------------------------------------------------------

    public BuildMemory memory(String taskId) {
        return taskId == null ? null : memories.get(taskId);
    }

    public MinecraftServer serverOrNull() {
        return server;
    }


    private void setSelection(Player player, Bounds bounds, String dimension, String taskId) {
        selections.set(player.getUUID(), bounds, dimension, taskId);
        if (store != null) {
            store.saveSelections(selections.toJson());
        }
    }

    private BuildMemory createMemory(ServerPlayer player, String taskId, String mode) {
        BuildMemory existing = memories.get(taskId);
        if (existing != null) {
            existing.ensureRegions();
            return existing;
        }
        BuildMemory m = new BuildMemory();
        if (store.damaged(taskId)) throw new IllegalStateException("该任务记录损坏，需要恢复备份");
        m.taskId = baocup.builder.memory.AtomicFiles.id(taskId);
        m.worldId = store.worldId();
        m.projectId = taskId;
        m.linkMode = "external";
        m.ownerUuid = player.getUUID().toString();
        m.ownerName = player.getGameProfile().getName();
        m.dimension = player.serverLevel().dimension().location().toString();
        SelectionStore.Entry selection = selections.get(player.getUUID());
        // 自建代理任务由 registerAgent 从服务端已选项目继承权限，
        // 施工空间再由 claim_bounds 在总根区下认领互不重叠的一级子区，兼顾「一个总根区」与空间隔离。
        if (taskId.startsWith("agent-")) {
            selection = null;
        }
        if (selection != null && selection.bounds != null && selection.bounds.length == 6) {
            m.bounds = Bounds.fromArray(selection.bounds);
            m.dimension = selection.dimension == null ? m.dimension : selection.dimension;
            m.hasBounds = true;
        }
        m.ensureRegions();
        memories.put(taskId, m);
        log(taskId, "记忆", "INFO", "已为本物品创建独立记忆 " + taskId
                + (m.hasBounds ? "，自动载入已选范围 " + m.bounds.display() : "，尚未选择范围"));
        saveMemory(m);
        return m;
    }

    /** 注册时由服务端从玩家持有或最后确认的选区解析项目，不信任客户端提交的 bounds。 */
    private BuildMemory registerAgent(ServerPlayer player, String task, JsonObject args) {
        String agent = Json.str(args, "agentId", "");
        if (agent.isBlank() || !task.matches("[A-Za-z0-9_-]{1,100}")) throw new IllegalArgumentException("代理标识无效");
        BuildMemory m = memories.get(task);
        boolean attached = Json.bool(args, "attached", false);
        if ((m != null || attached) && !authorized(player, task)) throw new IllegalArgumentException("无权访问该任务");
        if (!attached && !task.startsWith("agent-")) throw new IllegalArgumentException("注册任务标识无效");
        if (m != null && !m.registeredAgent.isBlank() && !agent.equals(m.registeredAgent)
                && (commits.busy(task) || claims.byTask(task) != null)) throw new IllegalStateException("任务已被占用");
        if (!attached) {
            SelectionStore.Entry selection = selections.get(player.getUUID());
            String sourceId = Json.str(args, "sourceTaskId", selection == null ? "" : selection.taskId);
            BuildMemory source = memories.get(sourceId);
            if (source == null || !source.hasBounds || source.bounds == null || !source.taskId.equals(source.project())
                    || !authorized(player, sourceId) || sourceId.startsWith("agent-")) {
                throw new IllegalArgumentException("没有已授权的玩家选区，请先用手杖选定根区");
            }
            if (!source.ownerUuid.equals(player.getUUID().toString())) throw new IllegalArgumentException("请选择自己的项目");
            if (m != null && !m.project().equals(task) && !source.taskId.equals(m.project())) {
                throw new IllegalStateException("该代理属于另一个项目，请使用独立名称或切回原手杖");
            }
            if (m == null) m = createMemory(player, task, "external");
            m.projectId = source.taskId;
        }
        if (m == null) m = createMemory(player, task, "external");
        refreshSource(m);
        if (!m.dimension.equals(player.serverLevel().dimension().location().toString())) {
            throw new IllegalStateException("玩家不在项目维度");
        }
        m.registeredAgent = agent;
        watchers.computeIfAbsent(task, k -> new LinkedHashSet<>()).add(player.getUUID());
        saveMemory(m);
        pushState(m, false, player);
        return m;
    }

    private void refreshSource(BuildMemory m) {
        if (m.taskId.equals(m.project())) return;
        BuildMemory source = memories.get(m.project());
        if (source == null || !m.ownerUuid.equals(source.ownerUuid)) throw new IllegalStateException("源项目不可用");
        if (m.permissionVersion().equals(source.permissionVersion())) return;
        m.dimension = source.dimension;
        m.hasBounds = source.hasBounds;
        m.bounds = source.bounds == null ? null : source.bounds.copy();
        m.permissionRevision = source.permissionRevision;
        m.forbiddenZones = new ArrayList<>(source.safeForbiddenZones());
        m.ensureRegions();
        if (!commits.busy(m.taskId) && m.bounds!=null && m.activeRegion().bounds()!=null
                && !m.bounds.contains(m.activeRegion().bounds())) m.activeRegionId=BuildRegion.ROOT_ID;
        m.touch();
        markDirty(m.taskId);
    }

    private void refreshDependents(BuildMemory m) {
        for (BuildMemory dependent : memories.values()) {
            if (dependent != m && dependent.project().equals(m.taskId)) refreshSource(dependent);
        }
    }

    private void flushDirty(BuildMemory m) {
        if (!m.dirty) return;
        try { saveMemory(m); }
        catch (RuntimeException ex) {
            m.dirty = true;
            BuilderMod.LOGGER.error("[建造] 保存任务 {} 失败，保留脏标记待重试", m.taskId, ex);
        }
    }

    public void saveMemory(BuildMemory m) {
        if (m != null && store != null) {
            store.save(m);
        }
    }

    /**
     * 把任务摘要回写到外部建造手杖上。物品只携带 UUID 指针，摘要纯粹用于客户端 tooltip，
     * 因此即使连到别人的专用服务器，玩家也能看到当前版本 / 已放置方块数。
     */
    public void updateItemPointer(BuildMemory m) {
        if (server == null || m == null || m.ownerUuid.isBlank()) {
            return;
        }
        ServerPlayer player;
        try {
            player = online.apply(UUID.fromString(m.ownerUuid));
        } catch (Exception e) {
            return;
        }
        if (player == null) {
            return;
        }
        String brief = m.userBrief == null ? "" : m.userBrief;
        if (brief.length() > 60) {
            brief = brief.substring(0, 60) + "…";
        }
        final String shortBrief = brief;
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            ItemStack stack = player.getInventory().getItem(i);
            if (!(stack.getItem() instanceof ExternalBuildWandItem) || !m.taskId.equals(ItemData.taskId(stack))) {
                continue;
            }
            ItemData.update(stack, tag -> {
                tag.putString("ptr_status", m.status == null ? "IDLE" : m.status);
                tag.putInt("ptr_version", m.version);
                tag.putLong("ptr_blocks", m.blocksPlacedTotal);
                tag.putString("ptr_brief", shortBrief);
            });
            return;
        }
    }

    public void savePlacements(String taskId, int version, List<Placement> placements) {
        if (store != null && BuilderConfig.SAVE_PLACEMENTS.getAsBoolean()) {
            store.savePlacements(taskId, version, placements);
        }
    }

    public List<Placement> loadPlacements(String taskId, int version) {
        if (version == 0) return List.of();
        BuildMemory m = memories.get(taskId);
        if (store == null || m == null || !store.confirmed(m,version)) {
            throw new IllegalStateException("该版本尚无经过确认的归档");
        }
        return store.loadPlacements(taskId,version,store.archiveHash(m,version));
    }

    // ------------------------------------------------------------------
    // 日志 / 状态 / 统计
    // ------------------------------------------------------------------

    public void log(String taskId, String stage, String level, String text) {
        appendLog(taskId, stage, level, text, true);
    }

    private void appendLog(String taskId, String stage, String level, String text, boolean echo) {
        BuildMemory m = memory(taskId);
        if (m == null) {
            return;
        }
        m.addLog(stage, level, text);
        m.touch();
        markDirty(taskId);
        BuilderMod.LOGGER.info("[建造][{}][{}] {}", taskId.substring(0, Math.min(8, taskId.length())), stage, text);
        if (echo && BuilderConfig.ECHO_TO_CHAT.getAsBoolean() && server != null && !m.ownerUuid.isBlank()) {
            try {
                ServerPlayer player = online.apply(UUID.fromString(m.ownerUuid));
                if (player != null) {
                    player.sendSystemMessage(Component.literal("§b[Agent·" + stage + "] §f" + text));
                }
            } catch (Exception ignored) {
                // 玩家离线
            }
        }
    }

    public void setStatus(String taskId, String status, String stage) {
        BuildMemory m = memory(taskId);
        if (m == null) {
            return;
        }
        m.status = status;
        m.stage = stage;
        markDirty(taskId);
    }

    public void markDirty(String taskId) {
        BuildMemory m = memory(taskId);
        if (m != null) {
            m.dirty = true;
        }
        dirtyStates.add(taskId);
    }

    private ServerLevel serverLevel(String dimension) {
        if (server == null) {
            return null;
        }
        try {
            ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION,
                    ResourceLocation.parse(dimension));
            ServerLevel level = server.getLevel(key);
            return level;
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // GUI / 网络
    // ------------------------------------------------------------------

    public void openGui(ServerPlayer player, String taskId, String mode) {
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        // 一次右键在服务端可能同时触发 useOn 与 use，去重避免重复重建 GUI
        String key = player.getUUID() + ":" + taskId;
        long now = System.currentTimeMillis();
        if (now - lastOpen.getOrDefault(key, 0L) < 250L) {
            return;
        }
        lastOpen.put(key, now);
        if (!authorized(player,taskId)) return;
        BuildMemory m = createMemory(player, taskId, mode);
        watchers.computeIfAbsent(taskId, k -> new LinkedHashSet<>()).add(player.getUUID());
        log(taskId, "GUI", "INFO", "打开建造面板（任务指针 " + taskId + "，版本 v" + m.version + "）");
        pushState(m, true, player);
    }

    private void pushState(BuildMemory m, boolean open, ServerPlayer only) {
        if (m == null || server == null) {
            return;
        }
        String json = Json.GSON.toJson(StateSnapshot.of(m));
        // 唯一保留的限制是 Minecraft 自定义包的物理上限。超限时按「整条」跳过最旧日志，
        // 绝不裁剪任何单条文本；服务端磁盘记忆始终保存全量，重启后可完整恢复。
        int logOffset = 0;
        int logStep = Math.max(1, m.logs.size() / 8);
        int guard = 0;
        while (json.getBytes(StandardCharsets.UTF_8).length > ModPackets.MAX_JSON && guard++ < 32) {
            if (logOffset >= m.logs.size()) {
                break;
            }
            logOffset = Math.min(m.logs.size(), logOffset + logStep);
            json = Json.GSON.toJson(StateSnapshot.of(m, logOffset));
        }
        if (logOffset > 0) {
            BuilderMod.LOGGER.warn("[建造] 状态快照超过协议包上限，按整条跳过最旧 {} 条日志；"
                            + "单条内容未截断，磁盘记忆仍是全量", logOffset);
        }
        // 区域表和禁建范围必须完整传输，不能为满足单包上限删掉权限字段。
        List<String> chunks = utf8Length(json) <= ModPackets.MAX_JSON ? List.of(json)
                : chunkByUtf8(json, QUERY_CHUNK_BYTES, QUERY_CHUNK_CHARS);
        var packets = new ArrayList<ModPackets.S2CState>();
        for (int i=0; i<chunks.size(); i++) {
            packets.add(new ModPackets.S2CState(m.taskId, open, chunks.get(i), i, i==chunks.size()-1));
        }
        if (only != null) {
            packets.forEach(packet -> outbound.accept(only, packet));
            return;
        }
        Set<UUID> targets = watchers.get(m.taskId);
        if (targets == null) {
            return;
        }
        for (UUID uuid : targets) {
            ServerPlayer player = online.apply(uuid);
            if (player != null) {
                packets.forEach(packet -> outbound.accept(player, packet));
            }
        }
    }

    public void handleAction(Player player, ModPackets.C2SAction payload) {
        if (!(player instanceof ServerPlayer sp) || payload == null || server == null) {
            return;
        }
        String action = payload.action();
        String data = payload.data() == null ? "" : payload.data();
        // 左键选点：taskId 可能为空（客户端不生成 UUID），由服务端从手持物品权威解析
        if ("select_point".equals(action)) {
            selectPoint(sp, data);
            return;
        }
        String taskId = payload.taskId();
        if (taskId == null || !taskId.matches("[A-Za-z0-9_-]{1,100}")) {
            return;
        }
        BuildMemory m = memories.get(taskId);
        if ("sync".equals(action) || "close".equals(action)) {
            if (!authorized(sp, taskId)) {
                if (store.damaged(taskId)) sp.sendSystemMessage(Component.literal("§c[建造] 任务档案已隔离，请检查备份"));
                return;
            }
            if ("close".equals(action)) {
                Set<UUID> set = watchers.get(taskId);
                if (set != null) set.remove(sp.getUUID());
                return;
            }
            try {
                if (m == null) m = createMemory(sp, taskId, heldLinkMode(sp));
                refreshSource(m);
                watchers.computeIfAbsent(taskId, k -> new LinkedHashSet<>()).add(sp.getUUID());
                pushState(m, false, sp);
            } catch (RuntimeException failure) {
                BuilderMod.LOGGER.warn("任务同步失败 {}",taskId,failure);
                sp.sendSystemMessage(Component.literal("§c[建造] 项目暂不可用，请检查档案与来源"));
            }
            return;
        }
        if (!authorized(sp, taskId)) {
            sp.sendSystemMessage(Component.literal("§c[建造] 该物品没有绑定此任务，操作已拒绝"));
            return;
        }
        if (m == null) {
            m = createMemory(sp, taskId, heldLinkMode(sp));
        }
        if (!m.project().equals(m.taskId) && Set.of("bounds", "create_forbidden", "delete_forbidden").contains(action)) return;
        try {
            switch (action) {
                case "bounds" -> applyBounds(sp, m, data);
                case "selection_mode" -> applySelectionMode(sp, m, data);
                case "focus_region" -> applyFocusRegion(sp, m, data);
                case "create_region" -> applyCreateRegion(sp, m, data, null);
                case "update_region" -> applyUpdateRegion(sp, m, data, null, false);
                case "delete_region" -> applyDeleteRegion(sp, m, data, null);
                case "create_forbidden" -> applyCreateForbidden(sp, m, data, null);
                case "delete_forbidden" -> applyDeleteForbidden(m, data, null);
                case "teleport" -> applyTeleport(sp, m, data);
                case "clear_logs" -> {
                    m.logs.clear();
                    markDirty(taskId);
                }
                default -> log(taskId, "GUI", "WARN", "未知 GUI 动作：" + action);
            }
        } catch (Exception e) {
            log(taskId, "GUI", "ERROR", "处理 " + action + " 失败：" + e.getMessage());
            BuilderMod.LOGGER.warn("[建造] GUI 动作处理异常", e);
        }
        BuildMemory current = memory(taskId);
        if (current != null) {
            current.touch();
            pushState(current, false, sp);
        }
    }

    /** 优先采用客户端准星瞄准的方块；点空或坐标非法时回退玩家站位。 */
    private static BlockPos selectionPos(ServerPlayer player, String data) {
        JsonObject args = parseObject(data);
        if (args.has("pos") && args.get("pos").isJsonArray()) {
            JsonArray arr = args.getAsJsonArray("pos");
            if (arr.size() == 3) {
                try {
                    return new BlockPos(arr.get(0).getAsInt(), arr.get(1).getAsInt(), arr.get(2).getAsInt());
                } catch (Exception ignored) {
                    // 回退玩家站位
                }
            }
        }
        return player.blockPosition();
    }

    /** 两次左键以准星瞄准的方块选择根区域、当前区域的子区域或独立禁建区；点空时回退玩家站位。 */
    private void selectPoint(ServerPlayer player, String data) {
        ItemStack stack = null;
        for (InteractionHand hand : InteractionHand.values()) {
            ItemStack candidate = player.getItemInHand(hand);
            if (candidate.getItem() instanceof ExternalBuildWandItem) {
                stack = candidate;
                break;
            }
        }
        if (stack == null) {
            return;
        }
        long now = System.currentTimeMillis();
        Long previous = lastSelect.get(player.getUUID());
        if (previous != null && now - previous < 200L) {
            return;
        }
        lastSelect.put(player.getUUID(), now);

        String taskId = ItemData.ensureTaskId(stack);
        if (!authorized(player,taskId)) return;
        BuildMemory m = createMemory(player, taskId, "external");
        ItemData.Data selection = ItemData.get(stack);
        if (!selection.isArmed()) {
            // NONE：未武装，左键不落任何点
            return;
        }
        BlockPos pos = selectionPos(player, data);
        String dimension = player.serverLevel().dimension().location().toString();
        String shown = "(" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + ")";
        String type = selection.selectionMode == ItemData.SelectionMode.FORBIDDEN_ZONE ? "禁建区"
                : selection.selectionMode == ItemData.SelectionMode.CHILD_REGION ? "细分区" : "建造区";
        boolean differentDimension = selection.selP1 != null && !dimension.equals(selection.selDim);
        if (selection.selP1 == null || differentDimension) {
            ItemData.setPendingStart(stack, pos, dimension);
            player.sendSystemMessage(Component.literal("§b[" + type + "] §f起点 = " + shown + "，移动后再次左键"));
            log(taskId, "选点", "INFO", type + "起点 " + shown);
            syncHeldItem(player);
            return;
        }

        Bounds bounds = Bounds.of(selection.selP1, pos);
        if (bounds.y1 < player.serverLevel().getMinBuildHeight()
                || bounds.y2 >= player.serverLevel().getMaxBuildHeight()) {
            player.sendSystemMessage(Component.literal("§c[选区] 两点超出当前世界可建造高度"));
            ItemData.disarm(stack);
            syncHeldItem(player);
            return;
        }
        if (selection.selectionMode == ItemData.SelectionMode.ROOT) {
            if (!canSetRoot(player,m,dimension)) {
                ItemData.disarm(stack);
                syncHeldItem(player);
                return;
            }
            int[] b = bounds.toArray();
            BlockPos first = new BlockPos(b[0], b[1], b[2]);
            BlockPos second = new BlockPos(b[3], b[4], b[5]);
            ItemData.update(stack, tag -> {
                ItemData.putPoint(tag, ItemData.P1, first);
                ItemData.putPoint(tag, ItemData.P2, second);
                tag.putString(ItemData.DIM, dimension);
            });
            setSelection(player, bounds, dimension, m.taskId);
            updateRoot(m,bounds,dimension);
            m.dimension = dimension;
            refreshDependents(m);
            player.sendSystemMessage(Component.literal("§a[建造区] §f" + bounds.display() + "，右键打开外部 Agent 面板"));
        } else {
            JsonObject args = new JsonObject();
            args.add("bounds", Json.GSON.toJsonTree(bounds.toArray()));
            JsonObject result = new JsonObject();
            if (selection.selectionMode == ItemData.SelectionMode.FORBIDDEN_ZONE) {
                args.addProperty("name", "禁建区 " + (m.safeForbiddenZones().size() + 1));
                applyCreateForbidden(player, m, args.toString(), result);
            } else {
                // 父级在武装时显式确定（UI 按钮传入），不再用 activeRegionId，
                // 否则创建并聚焦第一个子区后，第二个子区会被当成它的孩子而校验失败。
                String parentId = selection.selParent == null || selection.selParent.isBlank()
                        ? BuildRegion.ROOT_ID : selection.selParent;
                args.addProperty("parentId", parentId);
                args.addProperty("name", "细分区 " + m.safeRegions().size());
                args.addProperty("focus", true);
                applyCreateRegion(player, m, args.toString(), result);
            }
            if (result.has("error")) {
                player.sendSystemMessage(Component.literal("§c[选区] " + result.get("error").getAsString()));
            } else {
                player.sendSystemMessage(Component.literal(selection.selectionMode == ItemData.SelectionMode.FORBIDDEN_ZONE
                        ? "§c[禁建区] §f已创建并启用放置拦截"
                        : "§e[细分区] §f已创建并聚焦，外部 Agent 将只载入此范围"));
            }
        }
        // 第二点落下即结束本次选区：无论成功失败都解除武装并清除待选点，
        // 杜绝残留坐标污染下一次选区（删除区域后尤其重要）。已确认根区边界 P1/P2 不受影响。
        ItemData.disarm(stack);
        syncHeldItem(player);
        log(taskId, "选点", "INFO", "完成选点 " + bounds.display() + "（" + dimension + "）");
        markDirty(taskId);
        saveMemory(m);
        pushState(m, false, player);
    }

    /** 让客户端立即看到物品 NBT 变化（待选点清除 / 模式回到 NONE / 根区边界写回）。 */
    private static void syncHeldItem(ServerPlayer player) {
        player.getInventory().setChanged();
        player.containerMenu.broadcastChanges();
    }

    private void applySelectionMode(ServerPlayer player, BuildMemory m, String data) {
        JsonObject args = parseObject(data);
        String value = Json.str(args, "mode", ItemData.SelectionMode.NONE.name());
        ItemData.SelectionMode mode;
        try {
            mode = ItemData.SelectionMode.valueOf(value);
        } catch (Exception e) {
            log(m.taskId, "选点", "WARN", "未知选点模式：" + value);
            return;
        }
        // 子区父级在武装时显式确定：UI 传 parentId（某行「子区」按钮）；概览「选子区」默认根区。
        String parentId = null;
        if (mode == ItemData.SelectionMode.CHILD_REGION) {
            String requested = Json.str(args, "parentId", "");
            parentId = requested.isBlank() ? BuildRegion.ROOT_ID : requested;
            if (m.region(parentId) == null) {
                parentId = BuildRegion.ROOT_ID;
            }
        }
        for (InteractionHand hand : InteractionHand.values()) {
            ItemStack stack = player.getItemInHand(hand);
            if (stack.getItem() instanceof ExternalBuildWandItem && m.taskId.equals(ItemData.taskId(stack))) {
                if (mode == ItemData.SelectionMode.NONE) {
                    ItemData.disarm(stack);
                    player.sendSystemMessage(Component.literal("§7[选点] §f已取消选点模式；左键不再落点"));
                } else {
                    ItemData.arm(stack, mode, parentId);
                    String label = mode == ItemData.SelectionMode.FORBIDDEN_ZONE ? "禁建区"
                            : mode == ItemData.SelectionMode.CHILD_REGION ? "细分区" : "根建造区";
                    String extra = "";
                    if (mode == ItemData.SelectionMode.CHILD_REGION) {
                        BuildRegion parent = m.region(parentId);
                        extra = "（父级：" + (parent == null ? "根区" : parent.name) + "）";
                    }
                    player.sendSystemMessage(Component.literal("§b[选点] §f左键选择两点，完成后自动退出选点；当前模式："
                            + label + extra));
                }
                syncHeldItem(player);
                return;
            }
        }
        log(m.taskId, "选点", "WARN", "请手持对应建造手杖再开始选点");
    }

    private String heldLinkMode(ServerPlayer player) {
        return "external";
    }

    private boolean authorized(ServerPlayer player, String taskId) {
        if (taskId == null || !taskId.matches("[A-Za-z0-9_-]{1,100}") || store.damaged(taskId)) return false;
        BuildMemory memory = memories.get(taskId);
        if (memory!=null) return memory.ownerUuid.equals(player.getUUID().toString());
        for (InteractionHand hand : InteractionHand.values()) {
            ItemStack stack = player.getItemInHand(hand);
            if (stack.getItem() instanceof ExternalBuildWandItem && taskId.equals(ItemData.taskId(stack))) {
                return true;
            }
        }
        return false;
    }

    private boolean canSetRoot(ServerPlayer player, BuildMemory m, String dimension) {
        boolean busy = memories.values().stream().anyMatch(t -> t.project().equals(m.project()) && commits.busy(t.taskId));
        boolean otherDimension = !dimension.equals(m.dimension) && memories.values().stream()
                .anyMatch(t -> t.project().equals(m.project()) && t.version>0);
        if (busy || otherDimension || !m.taskId.equals(m.project())) {
            String reason = busy ? "项目还有在途事务，请先核对或处置" : otherDimension
                    ? "已有历史的项目不能切换维度，请用新手杖创建独立项目" : "仅项目手杖可修改根区";
            player.sendSystemMessage(Component.literal("§c[建造] "+reason));
            log(m.taskId,"选区","WARN",reason);
            return false;
        }
        return true;
    }

    private static void updateRoot(BuildMemory m, Bounds bounds, String dimension) {
        if (m.hasBounds && m.bounds!=null && dimension.equals(m.dimension)
                && java.util.Arrays.equals(m.bounds.toArray(),bounds.toArray())) return;
        m.resetRegions(bounds);
    }

    private void applyBounds(ServerPlayer player, BuildMemory m, String data) {
        String dimension = player.serverLevel().dimension().location().toString();
        if (!canSetRoot(player,m,dimension)) return;
        JsonObject o;
        try {
            o = Json.GSON.fromJson(data, JsonObject.class);
        } catch (Exception e) {
            log(m.taskId, "坐标", "WARN", "坐标格式错误：" + e.getMessage());
            return;
        }
        if (o == null) {
            return;
        }
        JsonArray array = o.getAsJsonArray("bounds");
        if (array == null || array.size() != 6) {
            log(m.taskId, "坐标", "WARN", "坐标必须是 6 个整数");
            return;
        }
        int[] values = new int[6];
        try {
            for (int i = 0; i < 6; i++) {
                values[i] = Json.exactInteger(array.get(i));
            }
        } catch (Exception e) {
            log(m.taskId, "坐标", "WARN", "坐标必须为整数");
            return;
        }
        Bounds bounds = Bounds.fromArray(values);
        int worldMin = player.serverLevel().getMinBuildHeight();
        int worldMax = player.serverLevel().getMaxBuildHeight() - 1;
        if (bounds.y2 < worldMin || bounds.y1 > worldMax) {
            log(m.taskId, "坐标", "WARN", "选区完全超出当前世界高度 " + worldMin + ".." + worldMax);
            return;
        }
        bounds.y1 = Math.max(worldMin, bounds.y1);
        bounds.y2 = Math.min(worldMax, bounds.y2);
        bounds.normalize();
        updateRoot(m,bounds,dimension);
        m.dimension = dimension;
        setSelection(player, bounds, m.dimension, m.taskId);
        saveMemory(m);
        refreshDependents(m);
        // 关键：客户端 MCP 是从物品 NBT 读选区的，只改记忆的话外部 Agent 永远看不到手动输入的范围
        writeBoundsToHeldItem(player, m.taskId, bounds);
        log(m.taskId, "坐标", "INFO", "建造范围已更新为 " + bounds.display() + "（" + m.dimension + "）");
        markDirty(m.taskId);
    }

    private static Bounds boundsArgument(JsonObject args, String key) {
        JsonArray array = args == null ? null : args.getAsJsonArray(key);
        if (array == null || array.size() != 6) {
            throw new IllegalArgumentException(key + " 需要 [x1,y1,z1,x2,y2,z2] 六个整数");
        }
        int[] values = new int[6];
        for (int i = 0; i < 6; i++) {
            values[i] = Json.exactInteger(array.get(i));
        }
        return Bounds.fromArray(values);
    }

    private static String cleanText(String value, String fallback, int maxLength) {
        String text = value == null ? "" : value.trim();
        if (text.isBlank()) {
            text = fallback;
        }
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }

    private void regionError(BuildMemory m, JsonObject out, String message) {
        if (out != null) {
            out.addProperty("error", message);
        }
        log(m.taskId, "区域", "WARN", message);
    }

    private void regionChanged(BuildMemory m) {
        m.touch();
        saveMemory(m);
        markDirty(m.taskId);
        refreshDependents(m);
    }

    private boolean blockedByCommit(BuildMemory m, JsonObject out) {
        if (!commits.busy(m.taskId)) return false;
        regionError(m, out, "请先处置在途提交，不可切区或修改施工区域");
        if (out != null) out.addProperty("code", "BUSY");
        return true;
    }

    private void applyFocusRegion(ServerPlayer player, BuildMemory m, String data) {
        applyFocusRegion(m, data, null);
    }

    private void applyFocusRegion(BuildMemory m, String data, JsonObject out) {
        if (blockedByCommit(m, out)) return;
        JsonObject args = parseObject(data);
        String id = Json.bool(args, "root", false) ? BuildRegion.ROOT_ID : Json.str(args, "id", "");
        if (id.isBlank()) {
            regionError(m, out, "请传 id（目标区域）或 root=true（退出聚焦回根建造区）");
            return;
        }
        BuildRegion region = m.region(id);
        if (region == null || region.bounds() == null) {
            regionError(m, out, "区域不存在或没有边界：" + id);
            return;
        }
        String previous = m.activeRegionId;
        m.activeRegionId = region.id;
        m.stage = "聚焦区域 · " + region.name;
        regionChanged(m);
        if (out != null) {
            out.addProperty("focused", true);
            out.addProperty("activeRegionId", region.id);
            out.addProperty("previousRegionId", previous);
            out.addProperty("exitedToRoot", BuildRegion.ROOT_ID.equals(region.id));
            out.add("region", Json.GSON.toJsonTree(region));
            out.addProperty("commitBusy", commits.busy(m.taskId));
            out.addProperty("commitBusyPending", commits.remaining(m.taskId));
        }
        log(m.taskId, "区域", "INFO", "已聚焦 " + region.name + " [" + region.id + "]，后续建模只载入该区域");
    }

    private void applyCreateRegion(ServerPlayer player, BuildMemory m, String data, JsonObject out) {
        if (blockedByCommit(m, out)) return;
        JsonObject args = parseObject(data);
        String parentId = Json.str(args, "parentId", m.activeRegionId);
        BuildRegion parent = m.region(parentId);
        if (parent == null || parent.bounds() == null) {
            regionError(m, out, "父区域不存在或尚未选区：" + parentId);
            return;
        }
        // 最多嵌套 2 层：根区(0)→一级子区(1)→二级子区(2)。二级子区不能再当父级。
        if (m.regionDepth(parent.id) >= 2) {
            regionError(m, out, "区域最多嵌套 2 层（根区→一级子区→二级子区）；二级子区不能再创建子区");
            return;
        }
        Bounds bounds;
        try {
            bounds = boundsArgument(args, "bounds");
        } catch (Exception e) {
            regionError(m, out, e.getMessage());
            return;
        }
        if (!parent.bounds().contains(bounds)) {
            regionError(m, out, "子区域必须完整包含在父区域内");
            return;
        }
        String id = UUID.randomUUID().toString();
        String name = cleanText(Json.str(args, "name", ""), "细分区 " + (m.safeRegions().size()), 80);
        BuildRegion region = new BuildRegion(id, parent.id, name, bounds);
        region.description = cleanText(Json.str(args, "description", ""), "", 2000);
        m.safeRegions().add(region);
        if (Json.bool(args, "focus", true)) {
            m.activeRegionId = id;
        }
        regionChanged(m);
        if (out != null) {
            out.add("region", Json.GSON.toJsonTree(region));
            out.addProperty("activeRegionId", m.activeRegionId);
        }
        log(m.taskId, "区域", "INFO", "创建细分区 " + region.name + "，父级 " + parent.name
                + "，范围 " + bounds.display());
    }

    private void applyUpdateRegion(ServerPlayer player, BuildMemory m, String data, JsonObject out, boolean fromAgent) {
        if (blockedByCommit(m, out)) return;
        JsonObject args = parseObject(data);
        String id = Json.str(args, "id", m.activeRegionId);
        BuildRegion region = m.region(id);
        if (region == null) {
            regionError(m, out, "区域不存在：" + id);
            return;
        }
        // 总根区玩家专属：agent 不能改根区的任何字段（边界 / 名称 / 状态 / 进度）。
        if (fromAgent && BuildRegion.ROOT_ID.equals(region.id)) {
            regionError(m, out, "根区只能由玩家设定与修改（手杖选区 / GUI 手动输入）；agent 不能修改根区，"
                    + "请在认领的一级子区或二级子区内施工");
            return;
        }
        // 在副本上校验全部字段，避免边界错误时名称、进度已经生效。
        int regionIndex = m.safeRegions().indexOf(region);
        region = Json.GSON.fromJson(Json.GSON.toJsonTree(region), BuildRegion.class);
        if (args.has("name")) {
            region.name = cleanText(Json.str(args, "name", ""), region.name, 80);
        }
        if (args.has("description")) {
            region.description = cleanText(Json.str(args, "description", ""), "", 2000);
        }
        if (args.has("status")) {
            String status = Json.str(args, "status", region.status).toUpperCase(java.util.Locale.ROOT);
            if (!List.of(BuildRegion.PLANNED, BuildRegion.IN_PROGRESS, BuildRegion.DONE).contains(status)) {
                regionError(m, out, "status 只能是 PLANNED / IN_PROGRESS / DONE");
                return;
            }
            region.status = status;
            if (BuildRegion.DONE.equals(status)) {
                region.progress = 100;
            }
        }
        if (args.has("progress")) {
            region.progress = Math.max(0, Math.min(100, Json.integer(args, "progress", region.progress)));
        }
        if (args.has("bounds")) {
            if (BuildRegion.ROOT_ID.equals(region.id)) {
                regionError(m, out, "根区域边界请用 request_bounds 或物品 UI 修改");
                return;
            }
            Bounds bounds;
            try {
                bounds = boundsArgument(args, "bounds");
            } catch (Exception e) {
                regionError(m, out, e.getMessage());
                return;
            }
            BuildRegion parent = m.region(region.parentId);
            if (parent == null || !parent.bounds().contains(bounds)) {
                regionError(m, out, "区域新边界必须完整包含在父区域内");
                return;
            }
            for (BuildRegion child : m.safeRegions()) {
                if (region.id.equals(child.parentId) && child.bounds() != null && !bounds.contains(child.bounds())) {
                    regionError(m, out, "新边界不能排除已有子区域：" + child.name);
                    return;
                }
            }
            if (!java.util.Arrays.equals(region.bounds, bounds.toArray())) {
                region.confirmedVersion = 0;
                region.status = BuildRegion.PLANNED;
                region.progress = 0;
                region.setBounds(bounds);
            }
        }
        region.touch();
        m.safeRegions().set(regionIndex, region);
        regionChanged(m);
        if (out != null) {
            out.add("region", Json.GSON.toJsonTree(region));
        }
        log(m.taskId, "区域", "INFO", "更新区域 " + region.name + "：" + region.status + " " + region.progress + "%");
    }

    private void applyDeleteRegion(ServerPlayer player, BuildMemory m, String data, JsonObject out) {
        if (blockedByCommit(m, out)) return;
        String id = Json.str(parseObject(data), "id", m.activeRegionId);
        if (BuildRegion.ROOT_ID.equals(id)) {
            regionError(m, out, "根建造区不能删除");
            return;
        }
        BuildRegion target = m.region(id);
        if (target == null) {
            regionError(m, out, "区域不存在：" + id);
            return;
        }
        Set<String> removed = new HashSet<>();
        removed.add(id);
        boolean changed;
        do {
            changed = false;
            for (BuildRegion region : m.safeRegions()) {
                if (!removed.contains(region.id) && removed.contains(region.parentId)) {
                    removed.add(region.id);
                    changed = true;
                }
            }
        } while (changed);
        m.safeRegions().removeIf(region -> removed.contains(region.id));
        if (removed.contains(m.activeRegionId)) {
            m.activeRegionId = m.region(target.parentId) == null ? BuildRegion.ROOT_ID : target.parentId;
        }
        regionChanged(m);
        // 删除区域后立刻解除手持手杖的武装并清除待选点：
        // 否则残留的 selP1 / selParent 仍指向已删除区域，下次选区会被旧坐标污染。
        if (player != null) {
            for (InteractionHand hand : InteractionHand.values()) {
                ItemStack stack = player.getItemInHand(hand);
                if (stack.getItem() instanceof ExternalBuildWandItem && m.taskId.equals(ItemData.taskId(stack))) {
                    ItemData.disarm(stack);
                }
            }
            syncHeldItem(player);
        }
        if (out != null) {
            out.addProperty("deleted", removed.size());
            out.addProperty("activeRegionId", m.activeRegionId);
        }
        log(m.taskId, "区域", "INFO", "删除区域 " + target.name + " 及其后代，共 " + removed.size() + " 个");
    }

    private void applyCreateForbidden(ServerPlayer player, BuildMemory m, String data, JsonObject out) {
        JsonObject args = parseObject(data);
        Bounds bounds;
        try {
            bounds = boundsArgument(args, "bounds");
        } catch (Exception e) {
            regionError(m, out, e.getMessage());
            return;
        }
        int minY = player.serverLevel().getMinBuildHeight();
        int maxY = player.serverLevel().getMaxBuildHeight() - 1;
        if (bounds.y2 < minY || bounds.y1 > maxY) {
            regionError(m, out, "禁建区完全超出当前世界高度 " + minY + ".." + maxY);
            return;
        }
        bounds.y1 = Math.max(minY, bounds.y1);
        bounds.y2 = Math.min(maxY, bounds.y2);
        ForbiddenZone zone = new ForbiddenZone(UUID.randomUUID().toString(),
                cleanText(Json.str(args, "name", ""), "禁建区 " + (m.safeForbiddenZones().size() + 1), 80), bounds);
        zone.description = cleanText(Json.str(args, "description", ""), "", 2000);
        m.safeForbiddenZones().add(zone);
        m.permissionRevision++;
        regionChanged(m);
        if (out != null) {
            out.add("zone", Json.GSON.toJsonTree(zone));
        }
        log(m.taskId, "禁建区", "INFO", "创建 " + zone.name + "，范围 " + bounds.display());
    }

    private void applyDeleteForbidden(BuildMemory m, String data, JsonObject out) {
        String id = Json.str(parseObject(data), "id", "");
        boolean removed = m.safeForbiddenZones().removeIf(zone -> id.equals(zone.id));
        if (!removed) {
            regionError(m, out, "禁建区不存在：" + id);
            return;
        }
        m.permissionRevision++;
        regionChanged(m);
        if (out != null) {
            out.addProperty("deleted", true);
            out.addProperty("id", id);
        }
        log(m.taskId, "禁建区", "INFO", "已删除禁建区 " + id);
    }

    private void applyTeleport(ServerPlayer player, BuildMemory m, String data) {
        JsonObject args = parseObject(data);
        String id = Json.str(args, "id", "");
        Bounds target;
        String name;
        if ("forbidden".equals(Json.str(args, "kind", "region"))) {
            ForbiddenZone zone = null;
            for (ForbiddenZone candidate : m.safeForbiddenZones()) {
                if (candidate.id.equals(id)) {
                    zone = candidate;
                    break;
                }
            }
            if (zone == null || zone.bounds() == null) {
                regionError(m, null, "禁建区不存在：" + id);
                return;
            }
            target = zone.bounds();
            name = zone.name;
        } else {
            BuildRegion region = m.region(id);
            if (region == null || region.bounds() == null) {
                regionError(m, null, "区域不存在：" + id);
                return;
            }
            target = region.bounds();
            name = region.name;
        }
        net.minecraft.server.level.ServerLevel level = serverLevel(m.dimension);
        if (level == null) {
            level = player.serverLevel();
        }
        int x = (int) (((long) target.x1 + target.x2) / 2);
        int z = (int) (((long) target.z1 + target.z2) / 2);
        BlockPos top = level.getHeightmapPos(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                new BlockPos(x, 0, z));
        int y = Math.max(target.y2 + 1, top.getY());
        y = Math.max(level.getMinBuildHeight() + 1, Math.min(level.getMaxBuildHeight() - 2, y));
        player.teleportTo(level, x + 0.5, y, z + 0.5, player.getYRot(), player.getXRot());
        player.sendSystemMessage(Component.literal("§b[传送] §f已到达 " + name
                + " 的中心上方 (" + x + ", " + y + ", " + z + ")"));
    }

    /** 把范围写回与该任务绑定的手持物品（P1 / P2 / 维度），并触发客户端同步。 */
    private void writeBoundsToHeldItem(ServerPlayer player, String taskId, Bounds bounds) {
        for (InteractionHand hand : InteractionHand.values()) {
            ItemStack stack = player.getItemInHand(hand);
            if (!(stack.getItem() instanceof ExternalBuildWandItem)) {
                continue;
            }
            if (!taskId.equals(ItemData.taskId(stack))) {
                continue;
            }
            int[] b = bounds.toArray();
            String dimension = player.serverLevel().dimension().location().toString();
            BlockPos first = new BlockPos(b[0], b[1], b[2]);
            BlockPos second = new BlockPos(b[3], b[4], b[5]);
            ItemData.update(stack, tag -> {
                ItemData.putPoint(tag, ItemData.P1, first);
                ItemData.putPoint(tag, ItemData.P2, second);
                tag.putString(ItemData.DIM, dimension);
            });
            player.getInventory().setChanged();
            player.containerMenu.broadcastChanges();
            return;
        }
    }

    private static JsonObject parseObject(String data) {
        try {
            JsonObject o = Json.GSON.fromJson(data == null || data.isBlank() ? "{}" : data, JsonObject.class);
            return o == null ? new JsonObject() : o;
        } catch (Exception e) {
            return new JsonObject();
        }
    }

    // ------------------------------------------------------------------
    // 服务端 tick
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // 客户端建模提交（外部 Agent：几何 / 渲染在客户端，服务端只写方块）
    // ------------------------------------------------------------------

    private final class CommitEnvironment implements CommitCoordinator.Environment {
        @Override public String denied(BuildMemory m, BuildJournal.Open open) {
            var h = open.header();
            ServerPlayer player = online.apply(UUID.fromString(open.player()));
            if (player == null) return "OFFLINE";
            if (!authorized(player, m.taskId)) return "UNAUTHORIZED";
            if (!player.serverLevel().dimension().location().toString().equals(h.dimension())) return "WRONG_DIMENSION";
            BuildMemory source = memories.get(m.project());
            String denied = WriteAccess.check(m, source, h, open.bounds(), claims.byTask(m.taskId),
                    System.currentTimeMillis());
            if (denied != null) return denied;
            Bounds bounds = Bounds.fromArray(open.bounds());
            BuildClaim claim = claims.byTask(m.taskId);
            if (!claims.conflictsFor(m.dimension, bounds, claim == null ? null : claim.id).isEmpty()
                    || commits.reserved(m.taskId, m.dimension, bounds)) return "REGION_CONFLICT";
            return null;
        }

        @Override public CommitCoordinator.World world(String dimension) {
            ServerLevel level = serverLevel(dimension);
            if (level == null) return null;
            return new CommitCoordinator.World() {
                private final Map<String, net.minecraft.world.level.block.state.BlockState> parsed = new HashMap<>();
                private final Map<net.minecraft.world.level.block.state.BlockState, String> names = new HashMap<>();
                private BlockPos pos(CommitProtocol.Entry e) { return new BlockPos(e.x(), e.y(), e.z()); }
                @Override public String read(CommitProtocol.Entry e) {
                    BlockPos p = pos(e);
                    if (level.isOutsideBuildHeight(p) || !level.isLoaded(p)) return null;
                    return names.computeIfAbsent(level.getBlockState(p), BlockStates::full);
                }
                @Override public String target(String state) {
                    var block = parsed.computeIfAbsent(state, key -> {
                        var original = BlockStates.parse(key);
                        // 回滚前镜像中的天然树叶必须保留 persistent=false。
                        return BlockStates.properties(key).containsKey("persistent")
                                ? original : BlockIndex.forPlacement(original);
                    });
                    return block == null ? null : names.computeIfAbsent(block, BlockStates::full);
                }
                @Override public boolean protectedBlock(CommitProtocol.Entry e) {
                    return level.getBlockEntity(pos(e)) != null;
                }
                @Override public boolean hasConnections(CommitProtocol.Entry e) {
                    Block block = parsed.get(e.state()).getBlock();
                    return block instanceof CrossCollisionBlock || block instanceof WallBlock || block instanceof StairBlock;
                }
                @Override public boolean sameExceptConnections(CommitProtocol.Entry e, String current) {
                    var original = parsed.get(e.state());
                    var found = level.getBlockState(pos(e));
                    if (original.getBlock() != found.getBlock() || !hasConnections(e)) return false;
                    var allowed = original.getBlock() instanceof StairBlock ? Set.of("shape")
                            : Set.of("north","south","east","west","up");
                    for (var property : original.getProperties()) {
                        if (!allowed.contains(property.getName())
                                && !original.getValue(property).equals(found.getValue(property))) return false;
                    }
                    return true;
                }
                @Override public String connected(CommitProtocol.Entry e) {
                    BlockPos p = pos(e);
                    for (var direction : net.minecraft.core.Direction.values()) {
                        if (!level.isLoaded(p.relative(direction))) return null;
                    }
                    var state = parsed.get(e.state());
                    var connected = Block.updateFromNeighbourShapes(state,level,p);
                    return state.getBlock() == connected.getBlock() ? names.computeIfAbsent(connected,BlockStates::full) : null;
                }
                @Override public void write(CommitProtocol.Entry e) {
                    // 防止更新相邻方块时把未列入差量的门、梯子等一起拆掉。
                    var block = parsed.computeIfAbsent(e.state(), BlockStates::parse);
                    level.setBlock(pos(e), block, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                }
            };
        }

        @Override public void notify(String player, JsonObject result) {
            ServerPlayer sp = online.apply(UUID.fromString(player));
            String task = Json.str(result, "taskId", "");
            if (sp != null) receipt(sp, result);
            markDirty(task);
            updateItemPointer(memory(task));
        }
    }

    private void receipt(ServerPlayer sp, JsonObject result) {
        result = result.deepCopy();
        result.addProperty("query", "commit_receipt");
        sendQueryResult(sp, Json.str(result, "commitId", ""), result);
    }

    public void applyClientCommit(Player player, ModPackets.C2SCommit packet) {
        if (!(player instanceof ServerPlayer sp) || server == null || packet == null) return;
        String task = packet.taskId(), id = packet.commitId();
        BuildMemory m = memories.get(task);
        JsonObject out;
        try {
            if (m == null || !authorized(sp, task)) {
                out = CommitCoordinator.failure(task, id, "REJECTED", "PERMISSION_DENIED", "没有该任务的提交权限");
            } else {
                var header = Json.GSON.fromJson(packet.header(), CommitProtocol.Header.class);
                var batch = Json.GSON.fromJson(packet.batch(), CommitProtocol.Batch.class);
                if (!task.equals(header.taskId()) || !id.equals(header.commitId())) {
                    throw new IllegalArgumentException("事务标识不一致");
                }
                out = commits.receive(m, sp.getUUID().toString(), header, batch,
                        BuilderConfig.maxPendingSubmitBlocks(), BuilderConfig.SAVE_PLACEMENTS.getAsBoolean());
                if (out == null) return;
                markDirty(task);
            }
        } catch (RuntimeException e) {
            out = CommitCoordinator.failure(task, id, commits.busy(task) ? "UNKNOWN" : "REJECTED",
                    "INVALID_PACKET", "提交分片异常 " + e.getMessage());
        }
        receipt(sp, out);
    }

    /** 按全局写入速率估算「超额部分多久能写完」，给客户端一个可用的重试等待。 */
    private static int retryAfterMs(int overCapacity) {
        int rate = Math.max(256, BuilderConfig.globalBlocksPerTick());
        long ms = (overCapacity * 50L) / rate + 500;
        return (int) Math.min(15000, Math.max(500, ms));
    }

    /** 单块 JSON 的安全字符上限（< MAX_JSON 1000000，留余量给协议字段）。 */
    private static final int QUERY_CHUNK_CHARS = 900_000;
    /** 单块 JSON 的安全 UTF-8 字节上限（< 自定义包 1048576 字节硬上限）。 */
    private static final int QUERY_CHUNK_BYTES = 900_000;

    /**
     * 发送查询结果：超大 JSON 按 UTF-8 字节切块成多个 S2CQueryResult，避免 writeUtf 超 100 万字符
     * 抛 EncoderException 把玩家踢下线（ground_columns 逐列地形曾达 153 万字符）。客户端按 requestId 重组。
     */
    private void sendQueryResult(ServerPlayer sp, String requestId, JsonObject out) {
        String json = Json.GSON.toJson(out);
        if (json.length() <= QUERY_CHUNK_CHARS && utf8Length(json) <= QUERY_CHUNK_BYTES) {
            outbound.accept(sp, new ModPackets.S2CQueryResult(requestId, json, 0, true));
            return;
        }
        List<String> chunks = chunkByUtf8(json, QUERY_CHUNK_BYTES, QUERY_CHUNK_CHARS);
        for (int i = 0; i < chunks.size(); i++) {
            outbound.accept(sp,
                    new ModPackets.S2CQueryResult(requestId, chunks.get(i), i, i == chunks.size() - 1));
        }
    }

    private static int utf8Length(String s) {
        int bytes = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < s.length()
                    && Character.isLowSurrogate(s.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    /** 按 UTF-8 字节预算与字符上限贪心切块；不切断代理对，至少前进一格防死循环。 */
    private static List<String> chunkByUtf8(String s, int byteBudget, int charCap) {
        List<String> chunks = new ArrayList<>();
        int n = s.length();
        int start = 0;
        while (start < n) {
            int bytes = 0;
            int end = start;
            while (end < n && end - start < charCap) {
                char c = s.charAt(end);
                int units = 1;
                int cb;
                if (c < 0x80) {
                    cb = 1;
                } else if (c < 0x800) {
                    cb = 2;
                } else if (Character.isHighSurrogate(c) && end + 1 < n
                        && Character.isLowSurrogate(s.charAt(end + 1))) {
                    cb = 4;
                    units = 2;
                } else {
                    cb = 3;
                }
                if (bytes + cb > byteBudget) {
                    break;
                }
                bytes += cb;
                end += units;
            }
            if (end <= start) {
                end = start + 1;
            }
            chunks.add(s.substring(start, end));
            start = end;
        }
        return chunks;
    }

    private void querySubmitAdmission(ServerPlayer player, BuildMemory m, String payload, JsonObject out) {
        JsonObject args = parseObject(payload);
        int pending = commits.remaining(m.taskId);
        int capacity = BuilderConfig.maxPendingSubmitBlocks();
        int blocks = Json.integer(args, "requestedBlocks", Json.integer(args, "blocks", 0));
        CommitProtocol.admission(blocks, pending, capacity, commits.busy(m.taskId),
                retryAfterMs(Math.max(0, pending + blocks - capacity))).entrySet()
                .forEach(e -> out.add(e.getKey(), e.getValue()));
        out.addProperty("version", m.version);
        out.addProperty("permissionVersion", m.permissionVersion());
        out.addProperty("archiveEnabled", BuilderConfig.SAVE_PLACEMENTS.getAsBoolean());
    }

    /** 客户端查询真实世界与提交状态；结果单独回给发起者，不广播。 */
    public void applyClientQuery(Player player, ModPackets.C2SQuery payload) {
        if (server == null || payload == null || !(player instanceof ServerPlayer sp)) {
            return;
        }
        String requestId = payload.requestId();
        String taskId = payload.taskId();
        JsonObject out = new JsonObject();
        out.addProperty("requestId", requestId);
        out.addProperty("query", payload.query());
        out.addProperty("taskId", taskId);
        if (taskId==null || !taskId.matches("[A-Za-z0-9_-]{1,100}")) {
            out.addProperty("error","无效任务标识");
            out.addProperty("code","INVALID_ARGUMENT");
            sendQueryResult(sp,requestId,out);
            return;
        }
        if ("session_info".equals(payload.query()) && "session".equals(taskId)) {
            out.addProperty("worldId", store.worldId());
            out.addProperty("playerId", sp.getUUID().toString());
            sendQueryResult(sp, requestId, out);
            return;
        }
        if ("register_agent".equals(payload.query())) {
            try {
                BuildMemory agent = registerAgent(sp, taskId, parseObject(payload.payload()));
                out.addProperty("projectId", agent.project());
                out.addProperty("worldId", agent.worldId);
                out.addProperty("inheritedRoot", agent.hasBounds);
                if (agent.bounds != null) out.add("rootBounds", Json.GSON.toJsonTree(agent.bounds.toArray()));
            } catch (RuntimeException ex) {
                out.addProperty("error", ex.getMessage());
                out.addProperty("code", "PERMISSION_DENIED");
            }
            sendQueryResult(sp, requestId, out);
            return;
        }
        BuildMemory m = memories.get(taskId);
        if (m == null && authorized(sp, taskId)) {
            m = createMemory(sp, taskId, "external");
        }
        if (m == null || !authorized(sp, taskId)) {
            out.addProperty("error", "没有该任务的访问权限");
            out.addProperty("code", "PERMISSION_DENIED");
            sendQueryResult(sp, requestId, out);
            return;
        }
        m.ensureRegions();
        try {
            refreshSource(m);
            String query = payload.query();
            if (!m.registeredAgent.isBlank() && !m.registeredAgent.equals(Json.str(parseObject(payload.payload()),"agentId",""))) {
                throw new IllegalArgumentException("代理标识与已注册任务不符");
            }
            if (!m.dimension.equals(sp.serverLevel().dimension().location().toString())
                    && !Set.of("get_build_status", "list_versions", "list_regions", "release_claim",
                    "resolve_commit", "list_claims").contains(query)) throw new IllegalArgumentException("玩家不在项目维度");
            if ((!m.project().equals(taskId) || !m.registeredAgent.isBlank())
                    && (query.equals("create_forbidden") || query.equals("delete_forbidden"))) {
                throw new IllegalArgumentException("代理不得修改源项目禁建区");
            }
            if (archiveQueries.size() >= 8 && Set.of("review_build","reconcile","resume","revert","preview_index").contains(query)) {
                out.addProperty("code","BUSY");
                out.addProperty("retryAfterMs",500);
                throw new IllegalStateException("归档查询队列已满，请稍后重试");
            }
            if (commits.busy(taskId) && query.equals("release_claim")) {
                throw new IllegalArgumentException("请先处置在途提交，不可释放或修改范围");
            }
            out.addProperty("worldId", m.worldId);
            out.addProperty("projectId", m.project());
            out.addProperty("permissionVersion", m.permissionVersion());
            switch (payload.query()) {
                case "read_world" -> queryReadWorld(sp, m, payload.payload(), out);
                case "preview_index" -> {
                    if (queryPreviewIndex(sp,m,parseObject(payload.payload()),out)) return;
                }
                case "survey_terrain", "ground_columns" -> {
                    if (m.bounds == null || surveys.size() >= 8) throw new IllegalStateException("没有根区或勘测队列已满");
                    JsonObject args = parseObject(payload.payload());
                    Bounds fallback = Json.bool(args, "root", false) ? m.bounds : regionFilter(m, args);
                    Bounds box = TerrainSurvey.resolve(m.bounds, fallback, args);
                    out.addProperty("version", m.version);
                    var scan = new TerrainSurvey.Job(sp.serverLevel(), box, args, out, query.equals("ground_columns"));
                    surveys.addLast(new SurveyQuery(sp.getUUID(), requestId, taskId, m.permissionVersion(), m.version, scan, out));
                    return;
                }
                case "load_world" -> queryLoadWorld(sp, m, payload.payload(), out);
                case "submit_admission" -> querySubmitAdmission(sp, m, payload.payload(), out);
                case "review_build", "set_project_plan" -> {
                    queryReviewBuild(sp,m,payload.payload(),out,query.equals("set_project_plan"));
                    if (query.equals("review_build")) return;
                }
                case "check_access" -> {
                    if (m.bounds == null || routes.size() >= 16) throw new IllegalStateException("无范围或通行检查队列已满");
                    JsonObject args = parseObject(payload.payload());
                    if (Json.integer(args, "version", m.version) != m.version) throw new IllegalArgumentException("版本已变化");
                    var heads = projectHeads(m);
                    if (heads.values().stream().anyMatch(ProjectHead::writing)) {
                        out.addProperty("code","BUSY");
                        out.addProperty("retryAfterMs",500);
                        throw new IllegalStateException("项目仍有在途写入，通行结果暂不可确认");
                    }
                    routes.addLast(new RouteQuery(sp.getUUID(), requestId, taskId, m.permissionVersion(), m.version, heads,
                            new Walkability(sp.serverLevel(), m.bounds, Map.of(), args), out));
                    return;
                }
                case "get_build_status" -> queryBuildStatus(m, payload.payload(), out);
                case "resolve_commit" -> {
                    JsonObject args = parseObject(payload.payload());
                    commits.resolve(m, Json.str(args, "commitId", ""), Json.str(args, "action", ""))
                            .entrySet().forEach(e -> out.add(e.getKey(), e.getValue()));
                }
                case "resume" -> {
                    queryResume(sp,taskId,payload.payload(),out);
                    return;
                }
                case "reconcile" -> {
                    queryReconcile(sp,m,payload.payload(),out);
                    return;
                }
                case "list_versions" -> queryListVersions(taskId, out);
                case "revert" -> {
                    queryRevert(sp,m,payload.payload(),out);
                    return;
                }
                case "list_regions" -> {
                    BuildMemory project = memories.get(m.project());
                    out.addProperty("planId", project == null || project.reviewPlan == null
                            ? "" : Json.str(project.reviewPlan,"planId",""));
                    out.add("regions", Json.GSON.toJsonTree(m.safeRegions()));
                    out.addProperty("total", m.safeRegions().size());
                    out.addProperty("activeRegionId", m.activeRegionId);
                }
                case "create_region" -> applyCreateRegion(sp, m, payload.payload(), out);
                case "update_region" -> applyUpdateRegion(sp, m, payload.payload(), out, true);
                case "delete_region" -> applyDeleteRegion(sp, m, payload.payload(), out);
                case "focus_region" -> applyFocusRegion(m, payload.payload(), out);
                case "list_forbidden_zones" -> out.add("zones", Json.GSON.toJsonTree(m.safeForbiddenZones()));
                case "create_forbidden" -> applyCreateForbidden(sp, m, payload.payload(), out);
                case "delete_forbidden" -> applyDeleteForbidden(m, payload.payload(), out);
                case "request_bounds" -> {
                    out.addProperty("activeRegionId", m.activeRegionId);
                    if (m.hasBounds && m.bounds != null) {
                        out.add("bounds", Json.GSON.toJsonTree(m.bounds.toArray()));
                    }
                    if (m.activeRegion().bounds() != null) {
                        out.add("activeBounds", Json.GSON.toJsonTree(m.activeRegion().bounds));
                    }
                }
                case "claim_bounds" -> queryClaimBounds(sp, m, payload.payload(), out);
                case "release_claim" -> queryReleaseClaim(m, payload.payload(), out);
                case "renew_claim" -> queryRenewClaim(m, payload.payload(), out);
                case "list_claims" -> queryListClaims(out);
                default -> out.addProperty("error", "未知查询：" + payload.query());
            }
        } catch (Exception e) {
            out.addProperty("error", e.getMessage() == null ? e.toString() : e.getMessage());
        }
        if (!out.has("error") && (payload.query().endsWith("_region") || payload.query().endsWith("_forbidden")
                || "request_bounds".equals(payload.query()) || "claim_bounds".equals(payload.query()))) {
            pushState(m, false, sp);
        }
        sendQueryResult(sp, requestId, out);
    }

    // ------------------------------------------------------------------
    // 多 Agent：选区认领 / 排队 / 租约
    // ------------------------------------------------------------------

    /**
     * 在玩家总根区下认领一块建造空间，自动创建（或复用）一级子区（L1）并聚焦——根区保持不变。
     * 空间被占时可 wait=true 排队；排队期间不能提交方块，先到先得晋升为 ACTIVE 后才可写入世界。
     */
    private void queryClaimBounds(ServerPlayer player, BuildMemory m, String payload, JsonObject out) {
        JsonObject args = parseObject(payload);
        String agentId = Json.str(args, "agentId", "");
        if (agentId.isBlank() || !agentId.equals(m.registeredAgent)) {
            out.addProperty("error", "claim_bounds 需要 agentId（先调用 agent_register 取得）");
            return;
        }
        Bounds bounds;
        try {
            bounds = boundsArgument(args, "bounds");
        } catch (Exception e) {
            out.addProperty("error", e.getMessage() == null ? e.toString() : e.getMessage());
            return;
        }
        int worldMin = player.serverLevel().getMinBuildHeight();
        int worldMax = player.serverLevel().getMaxBuildHeight() - 1;
        if (bounds.y2 < worldMin || bounds.y1 > worldMax) {
            out.addProperty("error", "选区完全超出当前世界高度 " + worldMin + ".." + worldMax);
            return;
        }
        bounds.y1 = Math.max(worldMin, bounds.y1);
        bounds.y2 = Math.min(worldMax, bounds.y2);
        bounds.normalize();
        String dimension = player.serverLevel().dimension().location().toString();
        // 总根区玩家专属：认领不再重置根区，而是在玩家总根区下建一级子区。
        // 先校验根区已确立、且认领范围完整落在总根区内，避免先占空间再失败。
        m.ensureRegions();
        if (!m.hasBounds || m.bounds == null) {
            out.addProperty("error", "总根区尚未由玩家选定：请玩家手持「外部建造手杖」左键两点选定总根区，"
                    + "或重新 agent_register 继承玩家总根区后再 claim_bounds");
            return;
        }
        if (!m.bounds.contains(bounds)) {
            out.addProperty("error", "认领范围必须完整位于玩家总根区 " + m.bounds.display()
                    + " 内（根区由玩家设定，agent 不能修改）");
            return;
        }
        if (commits.reserved(m.taskId, dimension, bounds)) {
            out.addProperty("error", "范围内有其它任务的未完成提交");
            return;
        }
        String reservedId = commits.reservedClaim(m.taskId, bounds);
        if (commits.busy(m.taskId) && reservedId.isBlank()) {
            out.addProperty("error", "当前任务仍有提交，只能恢复原租约范围");
            return;
        }
        long now = System.currentTimeMillis();
        long ttl = Math.clamp(Json.integer(args, "leaseSeconds", BuilderConfig.claimLeaseSeconds()),30,86400) * 1000L;
        ClaimBoard.Outcome outcome = claims.claim(agentId, Json.str(args, "agentName", ""),
                m.taskId, dimension, bounds, ttl, Json.bool(args, "wait", false), now);
        if (outcome.claim == null) {
            out.addProperty("error", outcome.error == null ? "认领失败" : outcome.error);
            out.add("conflicts", claimsJson(outcome.conflicts, now));
            return;
        }
        BuildClaim claim = outcome.claim;
        if (!reservedId.isBlank()) claims.restoreId(claim, reservedId);
        // 认领成功（含排队）后在总根区下创建/复用一级子区（L1）并聚焦，根区保持不变。
        // 幂等：同一几何范围重复认领（重启重认领 / 续租）复用已有子区，不重复创建、不清空区域树。
        BuildRegion claimRegion = null;
        for (BuildRegion r : m.safeRegions()) {
            if (BuildRegion.ROOT_ID.equals(r.parentId) && r.bounds() != null
                    && java.util.Arrays.equals(r.bounds().toArray(), bounds.toArray())) {
                claimRegion = r;
                break;
            }
        }
        boolean regionCreated = false;
        if (claimRegion == null) {
            String regionName = cleanText(Json.str(args, "agentName", ""), "认领区", 60);
            claimRegion = new BuildRegion(UUID.randomUUID().toString(), BuildRegion.ROOT_ID, regionName, bounds);
            claimRegion.description = "Agent " + agentId + " 认领的施工子区（claim " + claim.id + "）";
            m.safeRegions().add(claimRegion);
            regionCreated = true;
        }
        if (!commits.busy(m.taskId) && !Json.bool(args, "preserveFocus", false)) m.activeRegionId = claimRegion.id;
        m.dimension = dimension;
        saveMemory(m);
        markDirty(m.taskId);
        int position = claims.queuePosition(claim);
        out.addProperty("claimed", true);
        out.addProperty("claimId", claim.id);
        out.addProperty("agentId", agentId);
        out.addProperty("taskId", m.taskId);
        out.addProperty("state", claim.state);
        out.addProperty("queued", outcome.queued);
        out.addProperty("queuePosition", position);
        out.addProperty("expiresAt", claim.expiresAt);
        out.addProperty("leaseSeconds", ttl / 1000);
        out.add("bounds", Json.GSON.toJsonTree(bounds.toArray()));
        out.addProperty("regionId", claimRegion.id);
        out.addProperty("activeRegionId", m.activeRegionId);
        out.addProperty("regionCreated", regionCreated);
        out.add("rootBounds", Json.GSON.toJsonTree(m.bounds.toArray()));
        out.add("conflicts", claimsJson(outcome.conflicts, now));
        if (outcome.queued) {
            out.addProperty("hint", "空间被占用，已排队第 " + position + " 位；已在总根区下登记一级子区 "
                    + claimRegion.name + "，排队期间不能 submit_build。继续 renew_claim 续租并轮询 state，变 ACTIVE 后即可建模");
        } else {
            out.addProperty("hint", "已认领并在总根区下创建一级子区 " + claimRegion.name
                    + "（已聚焦，根区不变）；直接在其中建模，或 create_region 再划二级子区（最多 2 层）。每 "
                    + Math.max(15, ttl / 2000) + " 秒内 renew_claim 续租一次，建完 release_claim 把空间让给排队者");
        }
        log(m.taskId, "认领", "INFO", "Agent " + agentId + " 认领 " + bounds.display()
                + " → 一级子区 " + claimRegion.name + "（" + claim.state
                + (outcome.queued ? "，排队第 " + position + " 位" : "") + "）");
    }

    private void queryReleaseClaim(BuildMemory m, String payload, JsonObject out) {
        JsonObject args = parseObject(payload);
        long now = System.currentTimeMillis();
        List<BuildClaim> promoted = new ArrayList<>();
        BuildClaim released = claims.release(Json.str(args, "claimId", ""), m.taskId,
                Json.str(args, "reason", "released"), now, promoted);
        if (Json.bool(args, "leaving", false) && claims.byTask(m.taskId) == null) {
            m.registeredAgent = "";
            saveMemory(m);
        }
        if (released == null) {
            if (claims.byTask(m.taskId) != null) throw new IllegalArgumentException("认领标识不匹配");
            out.addProperty("released", false);
            out.addProperty("hint", "本任务没有认领记录（可能已释放或租约到期被回收）");
            return;
        }
        out.addProperty("released", true);
        out.addProperty("claimId", released.id);
        out.addProperty("agentId", released.agentId);
        out.add("promoted", claimsJson(promoted, now));
        out.addProperty("hint", "空间已释放；已提交的方块保留在世界里，接手的 Agent 用 resume 载入继续建");
        log(m.taskId, "认领", "INFO", "Agent " + released.agentId + " 释放认领 " + released.id
                + "，晋升 " + promoted.size() + " 个排队者");
    }

    private void queryRenewClaim(BuildMemory m, String payload, JsonObject out) {
        JsonObject args = parseObject(payload);
        long now = System.currentTimeMillis();
        long ttl = Math.clamp(Json.integer(args, "leaseSeconds", BuilderConfig.claimLeaseSeconds()),30,86400) * 1000L;
        BuildClaim claim = claims.renew(Json.str(args, "claimId", ""), m.taskId, ttl, now);
        if (claim == null) {
            out.addProperty("error", "没有可续租的认领：可能租约已到期被回收，请重新 claim_bounds");
            return;
        }
        out.addProperty("renewed", true);
        out.addProperty("claimId", claim.id);
        out.addProperty("state", claim.state);
        out.addProperty("queuePosition", claims.queuePosition(claim));
        out.addProperty("expiresAt", claim.expiresAt);
        out.addProperty("leaseSecondsLeft", Math.max(0, (claim.expiresAt - now) / 1000));
        if (!claim.active()) {
            out.addProperty("hint", "仍在排队第 " + claims.queuePosition(claim) + " 位，暂不能 submit_build");
        }
    }

    private void queryListClaims(JsonObject out) {
        long now = System.currentTimeMillis();
        List<BuildClaim> active = claims.active();
        out.add("claims", claimsJson(claims.all(), now));
        out.addProperty("total", claims.size());
        out.addProperty("active", active.size());
        out.addProperty("waiting", claims.size() - active.size());
        out.addProperty("leaseSecondsDefault", BuilderConfig.claimLeaseSeconds());
        out.addProperty("note", "同维度 ACTIVE 认领的包围盒互不相交；WAITING 先到先得晋升，租约到期自动释放");
    }

    private JsonArray claimsJson(List<BuildClaim> list, long now) {
        JsonArray array = new JsonArray();
        for (BuildClaim claim : list) {
            JsonObject one = claim.toJson(now);
            one.addProperty("queuePosition", claims.queuePosition(claim));
            array.add(one);
        }
        return array;
    }

    /** 工作线程只接触固定版本的文件。权限、进度与方块读取始终在服务器线程完成。 */
    private CompletableFuture<List<Placement>> loadAsync(BuildMemory task, int version) {
        if (version == 0) return CompletableFuture.completedFuture(List.of());
        String id = task.taskId, hash = store.archiveHash(task,version);
        if (hash.isEmpty()) throw new IllegalStateException("未确认的归档版本");
        MemoryStore storage = store;
        return CompletableFuture.supplyAsync(() -> storage.loadPlacements(id,version,hash),archiveIO);
    }

    private record ArchiveQuery(ServerPlayer player, String task, String permission, String agent, int head,
                                String active, JsonObject result, LongPredicate work) {}

    private void enqueueArchive(ServerPlayer player, BuildMemory task, JsonObject out, LongPredicate work) {
        archiveQueries.addLast(new ArchiveQuery(player,task.taskId,task.permissionVersion(),task.registeredAgent,
                task.version,task.activeRegionId,out,work));
    }

    private void tickArchives() {
        if (archiveQueries.isEmpty()) return;
        ArchiveQuery job = archiveQueries.removeFirst();
        ServerPlayer player = job.player();
        if (online.apply(player.getUUID()) != player) return;
        JsonObject out = job.result();
        BuildMemory task = memories.get(job.task());
        long started = System.nanoTime();
        boolean finished = true;
        try {
            if (task==null || !authorized(player,job.task()) || task.version!=job.head()
                    || !task.registeredAgent.equals(job.agent()) || !task.activeRegionId.equals(job.active())
                    || !task.permissionVersion().equals(job.permission()) || commits.busy(task.taskId)
                    || !task.dimension.equals(player.serverLevel().dimension().location().toString())) {
                throw new IllegalStateException("归档查询期间身份、维度、权限、区域或版本变化");
            }
            finished = job.work().test(started + 3_000_000L);
        } catch (RuntimeException ex) {
            out.addProperty("error",ex.getMessage()==null ? ex.toString() : ex.getMessage());
            out.addProperty("code",ex instanceof java.util.concurrent.CompletionException ? "ARCHIVE_ERROR" : "INCOMPLETE");
            out.addProperty("result","INCOMPLETE");
            out.addProperty("pass",false);
        }
        long elapsed = (System.nanoTime()-started)/1000;
        out.addProperty("tickMicros",Json.lng(out,"tickMicros",0)+elapsed);
        out.addProperty("peakTickMicros",Math.max(Json.lng(out,"peakTickMicros",0),elapsed));
        if (!finished) archiveQueries.addLast(job);
        else sendQueryResult(player,Json.str(out,"requestId",""),out);
    }

    private ProjectReview.Reader reviewReader(ServerPlayer sp, BuildMemory project) {
        return new ProjectReview.Reader() {
            @Override public BuildMemory task(String id) { return memories.get(id); }
            @Override public List<Placement> archive(BuildMemory task) {
                if (commits.busy(task.taskId) || !store.confirmed(task, task.version)) return null;
                return loadPlacements(task.taskId, task.version);
            }
            @Override public CompletableFuture<Map<String,List<Placement>>> regions(BuildMemory task) {
                if (commits.busy(task.taskId) || !store.confirmed(task, task.version)) {
                    return CompletableFuture.completedFuture(Map.of());
                }
                return loadAsync(task,task.version).thenApplyAsync(ProjectReview::group,archiveIO);
            }
            @Override public String actual(Placement p) { return AgentManager.actual(sp.serverLevel(), p); }
            @Override public StructureCheck.Probe support() { return StructureCheck.live(sp.serverLevel()); }
            @Override public String crossing(int[] from, int[] to, int step) {
                return Walkability.crossing(sp.serverLevel(), project.bounds, from, to, step);
            }
        };
    }

    private void queryReviewBuild(ServerPlayer sp, BuildMemory m, String payload, JsonObject out, boolean configure) {
        BuildMemory project = memories.get(m.project());
        if (project == null || !authorized(sp, project.taskId)) throw new IllegalArgumentException("无法访问源项目");
        JsonObject args = parseObject(payload);
        if (!project.taskId.equals(Json.str(args, "projectId", project.taskId))) {
            throw new IllegalArgumentException("项目标识不一致");
        }
        var reader = reviewReader(sp, project);
        if (configure) {
            JsonObject plan = ProjectReview.plan(project, args, reader);
            JsonObject previous = project.reviewPlan;
            String current = previous == null ? "" : Json.str(previous, "planId", "");
            if (!current.equals(Json.str(plan, "planId", "")) && !current.equals(Json.str(args, "expectedPlanId", ""))) {
                out.addProperty("code", "PLAN_CHANGED");
                out.addProperty("planId", current);
                out.addProperty("error", "项目清单已变化，请核对 list_regions 的 planId 后再更新");
                return;
            }
            project.reviewPlan = plan;
            try { saveMemory(project); }
            catch (RuntimeException failure) { project.reviewPlan = previous; throw failure; }
            out.add("plan", plan);
            out.add("planId", plan.get("planId"));
            return;
        }
        long active = claims.active().stream().filter(c -> {
            BuildMemory t = memories.get(c.taskId);
            return t != null && t.project().equals(project.taskId) && !c.expired(System.currentTimeMillis());
        }).count();
        out.addProperty("activeClaims", active);
        JsonObject plan = project.reviewPlan;
        if (plan != null && args.has("planId") && !args.get("planId").equals(plan.get("planId"))) plan = null;
        var review = new ProjectReview.Job(project,plan,reader,
                Math.max(1,Math.min(2_000_000,Json.integer(args,"scanBudget",400000))),archiveIO);
        JsonObject original = project.reviewPlan;
        String permission = project.permissionVersion();
        var expected = new ArrayList<java.util.function.BooleanSupplier>();
        if (plan!=null) for (var item : plan.getAsJsonArray("regions")) {
            JsonObject entry = item.getAsJsonObject();
            BuildMemory task = memories.get(Json.str(entry,"taskId",""));
            if (task==null || !project.taskId.equals(task.project())) continue;
            String id = Json.str(entry,"regionId","");
            BuildRegion region = task.region(id);
            if (region==null || region.bounds==null) continue;
            int version = task.version, confirmed = region.confirmedVersion, progress = region.progress;
            String status = region.status;
            int[] bounds = region.bounds.clone();
            expected.add(() -> memories.get(task.taskId)==task && task.version==version && !commits.busy(task.taskId)
                    && task.region(id)==region && region.confirmedVersion==confirmed && region.progress==progress
                    && status.equals(region.status) && java.util.Arrays.equals(bounds,region.bounds));
        }
        enqueueArchive(sp,m,out,deadline -> {
            if (memories.get(project.taskId)!=project || project.reviewPlan!=original
                    || !permission.equals(project.permissionVersion())
                    || expected.stream().anyMatch(valid -> !valid.getAsBoolean())) {
                throw new IllegalStateException("项目清单或施工区域在审查期间变化");
            }
            if (!review.advance(deadline)) return false;
            review.report().entrySet().forEach(e -> out.add(e.getKey(),e.getValue()));
            out.addProperty("projectSnapshot",CommitProtocol.fingerprint(Json.GSON.toJson(projectHeads(m))));
            return true;
        });
    }

    private record RouteQuery(UUID owner, String request, String task, String permission, int version,
                              Map<String,ProjectHead> heads, Walkability search, JsonObject result) {}
    private final java.util.ArrayDeque<RouteQuery> routes = new java.util.ArrayDeque<>();

    private void tickRoutes() {
        if (routes.isEmpty()) return;
        RouteQuery job = routes.removeFirst();
        ServerPlayer player = online.apply(job.owner());
        if (player == null) return;
        BuildMemory m = memories.get(job.task());
        JsonObject out = job.result();
        try {
            if (m == null || !authorized(player, job.task()) || m.version != job.version()
                    || !m.permissionVersion().equals(job.permission()) || !projectHeads(m).equals(job.heads())
                    || !m.dimension.equals(player.serverLevel().dimension().location().toString())) {
                throw new IllegalStateException("通行检查期间权限、维度或项目分区版本改变");
            }
            if (!job.search().advance(System.nanoTime() + 3_000_000)) {
                routes.addLast(job);
                return;
            }
            job.search().report().entrySet().forEach(e -> out.add(e.getKey(), e.getValue()));
            out.addProperty("version", m.version);
            out.addProperty("source", "world");
            out.addProperty("projectSnapshot",CommitProtocol.fingerprint(Json.GSON.toJson(job.heads())));
        } catch (RuntimeException ex) {
            out.addProperty("code","INCOMPLETE");
            out.addProperty("pass",false);
            out.addProperty("result","INCOMPLETE");
            out.addProperty("error", ex.toString());
        }
        sendQueryResult(player, job.request(), out);
    }

    private void queryReadWorld(ServerPlayer player, BuildMemory memory, String payload, JsonObject out) {
        JsonObject args = parseObject(payload);
        Bounds box = memory.activeRegion().bounds();
        String regionId = Json.str(args, "regionId", "");
        if (!regionId.isBlank()) {
            BuildRegion selected = memory.region(regionId);
            if (selected == null) {
                out.addProperty("error", "区域不存在：" + regionId);
                return;
            }
            box = selected.bounds();
        }
        if (args.has("region")) {
            try {
                box = boundsArgument(args, "region");
            } catch (Exception e) {
                out.addProperty("error", e.getMessage());
                return;
            }
        } else if (Json.bool(args, "root", false)) {
            box = memory.bounds;
        }
        if (box == null) {
            out.addProperty("error", "请先选择根建造区");
            return;
        }
        if (memory.bounds == null || !memory.bounds.contains(box)) {
            out.addProperty("error", "地形检测范围必须位于根建造区内");
            return;
        }
        int limit = Math.max(1, Math.min(8192, Json.integer(args, "limit", 4096)));
        int scanBudget = Math.max(256, Math.min(131072, Json.integer(args, "scanBudget", 32768)));
        scanBudget = Math.min(scanBudget, BuilderConfig.maxLoadedWorldBlocks());
        long x = box.x1;
        long y = box.y1;
        long z = box.z1;
        if (args.has("cursor")) {
            try {
                JsonArray cursor = args.getAsJsonArray("cursor");
                if (cursor == null || cursor.size() != 3) {
                    throw new IllegalArgumentException("cursor 需要 [x,y,z]");
                }
                x = Json.exactInteger(cursor.get(0));
                y = Json.exactInteger(cursor.get(1));
                z = Json.exactInteger(cursor.get(2));
            } catch (Exception e) {
                out.addProperty("error", "cursor 无效：" + e.getMessage());
                return;
            }
        }
        if (x < box.x1 || x > box.x2 || y < box.y1 || y > box.y2 || z < box.z1 || z > box.z2) {
            out.addProperty("error", "cursor 不在查询范围内；完成后的游标无需再次请求");
            return;
        }
        var level = player.serverLevel();
        JsonArray blocks = new JsonArray();
        int scanned = 0;
        int loaded = 0;
        while (x <= box.x2 && scanned < scanBudget && blocks.size() < limit) {
            BlockPos pos = new BlockPos((int) x, (int) y, (int) z);
            scanned++;
            if (level.isLoaded(pos)) {
                loaded++;
                var state = level.getBlockState(pos);
                if (!state.isAir() || Json.bool(args, "includeAir", false)) {
                    JsonArray one = new JsonArray();
                    one.add((int) x);
                    one.add((int) y);
                    one.add((int) z);
                    one.add(Json.bool(args, "includeState", false) ? BlockStates.full(state)
                            : String.valueOf(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock())));
                    blocks.add(one);
                }
            }
            y++;
            if (y > box.y2) {
                y = box.y1;
                z++;
                if (z > box.z2) {
                    z = box.z1;
                    x++;
                }
            }
        }
        boolean hasMore = x <= box.x2;
        out.add("blocks", blocks);
        out.addProperty("returned", blocks.size());
        out.addProperty("scanned", scanned);
        out.addProperty("loaded", loaded);
        out.addProperty("unloaded", scanned - loaded);
        out.addProperty("version", memory.version);
        out.addProperty("truncated", hasMore);
        out.addProperty("hasMore", hasMore);
        if (hasMore) {
            JsonArray next = new JsonArray();
            next.add(x);
            next.add(y);
            next.add(z);
            out.add("nextCursor", next);
        }
        out.addProperty("dimension", level.dimension().location().toString());
        out.add("region", Json.GSON.toJsonTree(box.toArray()));
        out.addProperty("volume", box.volume() == Long.MAX_VALUE ? "overflow" : String.valueOf(box.volume()));
    }

    /**
     * 选区原始地形勘测：一次调用返回地表高度图、坡度、水域/植被/既有建筑分布、剖面与可建台地建议，
     * 让外部 Agent 在规划前真正读懂地形，而不是靠 groundSamples 的几个采样点猜地面。
     * 区域解析规则与 read_world 一致；逐格原始方块仍走 read_world。
     */
    private record SurveyQuery(UUID owner, String request, String task, String permission, int version,
                               TerrainSurvey.Job scan, JsonObject result) {}
    private final java.util.ArrayDeque<SurveyQuery> surveys = new java.util.ArrayDeque<>();

    private void tickSurveys() {
        if (surveys.isEmpty()) return;
        SurveyQuery job = surveys.removeFirst();
        ServerPlayer player = online.apply(job.owner());
        if (player == null) return;
        BuildMemory m = memories.get(job.task());
        try {
            if (m == null || !authorized(player, job.task()) || m.version != job.version()
                    || !m.permissionVersion().equals(job.permission()) || commits.busy(job.task())
                    || !m.dimension.equals(player.serverLevel().dimension().location().toString())) {
                throw new IllegalStateException("勘测期间权限、维度或版本改变");
            }
            if (!job.scan().advance(System.nanoTime()+3_000_000L)) {
                surveys.addLast(job);
                return;
            }
        } catch (RuntimeException failure) {
            job.result().addProperty("error", failure.toString());
        }
        sendQueryResult(player, job.request(), job.result());
    }

    /**
     * 显式载入真实世界区块：让后续 read_world / resume(mode=world) / reconcile 能读到真实方块。
     * 只载入服务端区块；客户端是否可见仍取决于视距。单次有体积与区块数上限，避免一次性加载过大。
     */
    private void queryLoadWorld(ServerPlayer player, BuildMemory memory, String payload, JsonObject out) {
        JsonObject args = parseObject(payload);
        Bounds box = memory.activeRegion().bounds();
        String regionId = Json.str(args, "regionId", "");
        if (!regionId.isBlank()) {
            BuildRegion selected = memory.region(regionId);
            if (selected == null) {
                out.addProperty("error", "区域不存在：" + regionId);
                return;
            }
            box = selected.bounds();
        }
        if (args.has("region")) {
            try {
                box = boundsArgument(args, "region");
            } catch (Exception e) {
                out.addProperty("error", e.getMessage());
                return;
            }
        } else if (Json.bool(args, "root", false)) {
            box = memory.bounds;
        }
        if (box == null) {
            out.addProperty("error", "请先选择根建造区或提供 region/regionId");
            return;
        }
        if (memory.bounds == null || !memory.bounds.contains(box)) {
            out.addProperty("error", "载入范围必须位于根建造区内");
            return;
        }
        long volume = box.volume();
        int maxBlocks = BuilderConfig.maxLoadedWorldBlocks();
        if (volume > maxBlocks) {
            out.addProperty("error", "载入体积 " + volume + " 超过单次上限 " + maxBlocks
                    + "（limits.maxLoadedWorldBlocks），请分区载入");
            return;
        }
        int cx1 = box.x1 >> 4, cx2 = box.x2 >> 4;
        int cz1 = box.z1 >> 4, cz2 = box.z2 >> 4;
        long chunks = (long) (cx2 - cx1 + 1) * (cz2 - cz1 + 1);
        if (chunks > 4096) {
            out.addProperty("error", "需载入 " + chunks + " 个区块，超过单次 4096 上限，请缩小范围");
            return;
        }
        var level = player.serverLevel();
        int loaded = 0;
        for (int cx = cx1; cx <= cx2; cx++) {
            for (int cz = cz1; cz <= cz2; cz++) {
                level.getChunkSource().getChunk(cx, cz, true);
                loaded++;
            }
        }
        out.addProperty("loadedChunks", loaded);
        out.addProperty("volume", volume);
        out.addProperty("columns", (long) box.sizeX() * box.sizeZ());
        out.add("bounds", Json.GSON.toJsonTree(box.toArray()));
        out.addProperty("note", "服务端区块已载入；read_world / resume(mode=world) / reconcile 现在可读到真实方块。"
                + "客户端截图是否可见仍取决于视距。");
    }

    private void queryBuildStatus(BuildMemory m, String payload, JsonObject out) {
        JsonObject args = parseObject(payload);
        String id = Json.str(args, "commitId", "");
        JsonObject result = commits.status(m, id);
        result.entrySet().forEach(e -> out.add(e.getKey(), e.getValue()));
        out.addProperty("pendingCapacity", BuilderConfig.maxPendingSubmitBlocks());
        out.addProperty("throttled", commits.remaining(m.taskId) >= BuilderConfig.maxPendingSubmitBlocks());
    }

    private static Bounds regionFilter(BuildMemory m, JsonObject args) {
        BuildRegion r = m.region(Json.str(args, "regionId", m.activeRegionId));
        if (r == null || r.bounds() == null || m.bounds == null || !m.bounds.contains(r.bounds())) {
            throw new IllegalArgumentException("区域无效或不在当前选区");
        }
        return r.bounds();
    }

    private static String actual(ServerLevel level, Placement p) {
        BlockPos pos = new BlockPos(p.x, p.y, p.z);
        return level.isLoaded(pos) ? BlockStates.full(level.getBlockState(pos)) : null;
    }

    private record ProjectHead(int version, String hash, boolean writing) {}

    private Map<String,ProjectHead> projectHeads(BuildMemory scope) {
        Map<String,ProjectHead> heads = new java.util.TreeMap<>();
        for (BuildMemory other : memories.values()) {
            if (!scope.worldId.equals(other.worldId) || !scope.project().equals(other.project())
                    || !scope.ownerUuid.equals(other.ownerUuid) || !scope.dimension.equals(other.dimension)) continue;
            boolean writing = commits.busy(other.taskId);
            if (other.version>0 || writing) heads.put(other.taskId,
                    new ProjectHead(other.version,other.version>0 ? store.archiveHash(other,other.version) : "",writing));
        }
        return heads;
    }

    /** 客户端内部查询。只向同一项目返回取景盒内的坐标索引，完整材质从当前客户端世界采集。 */
    private boolean queryPreviewIndex(ServerPlayer player, BuildMemory m, JsonObject args, JsonObject out) {
        Bounds box = boundsArgument(args,"region");
        if (m.bounds==null || !m.bounds.contains(box) || Json.integer(args,"version",-1)!=m.version
                || !m.permissionVersion().equals(Json.str(args,"permissionVersion",""))) {
            throw new IllegalArgumentException("预览区域、版本或权限不一致");
        }
        var heads = projectHeads(m);
        var fingerprint = CommitProtocol.fingerprint(Json.GSON.toJson(heads));
        out.addProperty("projectSnapshot",fingerprint);
        out.addProperty("version",m.version);
        out.addProperty("projectTasks",heads.size());
        out.addProperty("missingArchives",heads.values().stream().filter(t -> t.hash().isEmpty()).count());
        out.addProperty("activeWrites",heads.values().stream().filter(ProjectHead::writing).count());
        if (args.has("projectSnapshot")) {
            if (!fingerprint.equals(Json.str(args,"projectSnapshot",""))) throw new IllegalStateException("取景期间项目变更");
            return false;
        }
        var index = new PreviewIndex(box,Json.integer(args,"limit",150_000));
        if (heads.isEmpty()) {
            index.encode().entrySet().forEach(e -> out.add(e.getKey(),e.getValue()));
            return false;
        }
        var storage = store;
        var encoded = CompletableFuture.supplyAsync(() -> {
            for (var e : heads.entrySet()) {
                ProjectHead ref = e.getValue();
                if (!ref.hash().isEmpty()) index.include(storage.loadPlacements(e.getKey(),ref.version(),ref.hash()));
            }
            return index.encode();
        },archiveIO);
        enqueueArchive(player,m,out,deadline -> {
            if (!encoded.isDone()) return false;
            if (!projectHeads(m).equals(heads)) throw new IllegalStateException("取景期间项目变更");
            encoded.join().entrySet().forEach(e -> out.add(e.getKey(),e.getValue()));
            return true;
        });
        return true;
    }

    private void queryReconcile(ServerPlayer player, BuildMemory m, String payload, JsonObject out) {
        JsonObject args = parseObject(payload);
        int version = Json.integer(args, "version", m.version);
        if (commits.busy(m.taskId) || !store.confirmed(m, version)) {
            throw new IllegalArgumentException("该版本没有已确认的方块归档");
        }
        Bounds box = regionFilter(m, args);
        String regionId = Json.str(args, "regionId", m.activeRegionId);
        String scope = m.worldId + "|" + player.getUUID() + "|" + m.taskId + "|" + regionId
                + "|" + m.version + "|" + version + "|" + m.permissionVersion();
        var future = loadAsync(m,version).thenApplyAsync(archive ->
                new ArchiveChecks.ReconcileJob(archive,box,args,scope,p -> actual(player.serverLevel(),p)),archiveIO);
        enqueueArchive(player,m,out,deadline -> {
            if (!box.display().equals(regionFilter(m,args).display())) throw new IllegalStateException("对账范围已变化");
            if (!future.isDone()) return false;
            var job = future.join();
            if (!job.advance(deadline)) return false;
            job.report().entrySet().forEach(e -> out.add(e.getKey(),e.getValue()));
            out.addProperty("version",version);
            out.addProperty("regionId",regionId);
            out.addProperty("headVersion",m.version);
            return true;
        });
    }

    private void queryResume(ServerPlayer player, String taskId, String payload, JsonObject out) {
        BuildMemory m = memories.get(taskId);
        JsonObject args = parseObject(payload);
        Bounds box = regionFilter(m, args);
        String region = Json.str(args, "regionId", m.activeRegionId);
        String mode = Json.str(args, "mode", "archive");
        if (!Set.of("archive", "world", "auto").contains(mode)) throw new IllegalArgumentException("无效恢复模式");
        int version = Json.integer(args, "version", m.version);
        if (version < 0 || version > m.version || commits.busy(taskId)) {
            throw new IllegalArgumentException("版本无效或存在未完成的事务");
        }
        var scope = new ResumePages.Scope(player.getUUID().toString(), m.worldId, taskId, region, m.version,
                version, mode, m.permissionVersion(), box.display());
        boolean first = !args.has("cursor") && Json.integer(args,"offset",0)==0;
        if (!first) {
            resumePages.read(scope,box,args,out,() -> { throw new IllegalArgumentException("缺少恢复游标"); });
            sendQueryResult(player,Json.str(out,"requestId",""),out);
            return;
        }
        boolean archive = store.confirmed(m,version);
        if (!mode.equals("world") && (archive || mode.equals("archive"))) {
            if (!archive && version>0) throw new IllegalStateException("指定归档不存在，不会自动扫描世界");
            var snapshot = loadAsync(m,version).thenApplyAsync(rows -> new ResumePages.Snapshot(
                    rows.stream().filter(p -> box.contains(p.x,p.y,p.z)).toList(),"archive",0,0,false),archiveIO);
            enqueueArchive(player,m,out,deadline -> {
                if (!box.display().equals(regionFilter(m,args).display())) throw new IllegalStateException("恢复范围已变化");
                if (!snapshot.isDone()) return false;
                resumePages.read(scope,box,args,out,snapshot::join);
                return true;
            });
            return;
        }
        if (version!=m.version) throw new IllegalArgumentException("无法从当前世界恢复旧版本");
        int max = Math.max(1,Math.min(BuilderConfig.maxLoadedWorldBlocks(),Json.integer(args,"maxBlocks",400000)));
        var scan = new ResumePages.WorldScan(player.serverLevel(),box,max);
        enqueueArchive(player,m,out,deadline -> {
            if (!box.display().equals(regionFilter(m,args).display())) throw new IllegalStateException("恢复范围已变化");
            var snapshot = scan.advance(deadline);
            if (snapshot==null) return false;
            out.addProperty("reads",scan.reads());
            resumePages.read(scope,box,args,out,() -> snapshot);
            return true;
        });
    }

    private void queryListVersions(String taskId, JsonObject out) {
        BuildMemory m = memories.get(taskId);
        JsonArray versions = new JsonArray();
        for (var v : m.versions) if (v.archived && v.version <= m.version
                && v.archiveHash!=null && v.archiveHash.length()==64
                && store.hasArchive(taskId, v.version)) versions.add(v.version);
        out.add("versions", versions);
        out.addProperty("current", m.version);
    }

    private void queryRevert(ServerPlayer player, BuildMemory m, String payload, JsonObject out) {
        JsonObject args = parseObject(payload);
        int target = Json.integer(args, "version", m.version - 1);
        if (target < 0 || target >= m.version || commits.busy(m.taskId) || !store.confirmed(m, m.version)
                || target > 0 && !store.confirmed(m, target)) {
            throw new IllegalArgumentException("请等待事务结束并指定更早的目标版本");
        }
        Bounds box = regionFilter(m, args);
        String region = Json.str(args, "regionId", m.activeRegionId);
        String scope = m.worldId + "|" + m.taskId + "|" + m.permissionVersion() + "|" + region
                + "|" + box.display() + "|" + m.version + "|" + target;
        var current = loadAsync(m,m.version);
        var previous = loadAsync(m,target);
        var reader = new java.util.function.Function<Placement,String>() {
            @Override public String apply(Placement p) {
                BlockPos pos = new BlockPos(p.x,p.y,p.z);
                ServerLevel level = player.serverLevel();
                // 方块图不含容器数据。不能直接清除可能有玩家物品的方块。
                return !level.isLoaded(pos) || level.getBlockEntity(pos)!=null ? null : actual(level,p);
            }
        };
        var candidate = current.thenCombineAsync(previous,(now,old) ->
                new ArchiveChecks.RevertJob(now,old,box,scope,reader),archiveIO);
        boolean confirm = Json.bool(args,"confirm",false);
        String requested = Json.str(args,"previewHash","");
        enqueueArchive(player,m,out,new LongPredicate() {
            private CompletableFuture<PreparedRevert> prepared;

            @Override public boolean test(long deadline) {
                if (!box.display().equals(regionFilter(m,args).display())) throw new IllegalStateException("回滚范围已变化");
                if (!candidate.isDone()) return false;
                if (prepared == null) {
                    var job = candidate.join();
                    if (!job.advance(deadline)) return false;
                    // 只有现场读取在服务器线程执行，排序、全量哈希和编码只使用已采集的快照。
                    int capacity = BuilderConfig.maxPendingSubmitBlocks();
                    prepared = CompletableFuture.supplyAsync(() -> {
                        var plan = job.report();
                        boolean valid = confirm && !requested.isBlank() && plan.delta().size() <= capacity
                                && requested.equals(Json.str(plan.report(),"previewHash",""));
                        return new PreparedRevert(plan,valid ? CommitProtocol.split(plan.delta()) : List.of());
                    },archiveIO);
                }
                if (!prepared.isDone()) return false;
                finishRevert(player,m,args,out,target,region,prepared.join());
                return true;
            }
        });
    }

    private record PreparedRevert(ArchiveChecks.Revert plan, List<CommitProtocol.Batch> batches) {}

    private void finishRevert(ServerPlayer player, BuildMemory m, JsonObject args, JsonObject out, int target,
                              String region, PreparedRevert prepared) {
        var plan = prepared.plan();
        plan.report().entrySet().forEach(e -> out.add(e.getKey(), e.getValue()));
        out.addProperty("baseVersion", m.version);
        out.addProperty("targetVersion", target);
        if (!Json.bool(args, "confirm", false)) return;
        if (!out.has("previewHash") || !Json.str(out, "previewHash", "").equals(Json.str(args, "previewHash", ""))) {
            out.addProperty("error", "存在冲突、无差量或预演已过期，未执行回滚");
            return;
        }
        var batches = prepared.batches();
        int capacity = BuilderConfig.maxPendingSubmitBlocks();
        if (batches.isEmpty() || plan.delta().size() > capacity) {
            out.addProperty("error", "回滚超出容量或容量已变化，请按区域重新预演");
            out.addProperty("code", "SPLIT_REQUIRED");
            out.addProperty("capacity", capacity);
            out.addProperty("accepted", 0);
            return;
        }
        BuildClaim own = claims.byTask(m.taskId);
        var h = new CommitProtocol.Header(UUID.randomUUID().toString(), m.taskId, m.project(), m.worldId,
                m.dimension, region, m.permissionVersion(), own == null ? "" : own.id, m.version, 0,
                batches.size(), plan.delta().size(), plan.deltaHash(), "回滚到 v" + target, plan.beforeHash());
        for (var batch : batches) {
            var result = commits.receive(m, player.getUUID().toString(), h, batch, capacity,
                    BuilderConfig.SAVE_PLACEMENTS.getAsBoolean());
            if (result != null) {
                result.entrySet().forEach(e -> out.add(e.getKey(), e.getValue()));
                break;
            }
        }
        if (!out.has("commitId")) commits.status(m, h.commitId()).entrySet()
                .forEach(e -> out.add(e.getKey(), e.getValue()));
        out.addProperty("preview", false);
    }

    /** 仅释放没有在途事务的租约。进行中的事务保留范围，恢复后仍需核对原身份和权限。 */
    public void onPlayerLogout(Player player) {
        if (server == null || player == null) {
            return;
        }
        String uuid = player.getUUID().toString();
        archiveQueries.removeIf(job -> job.player()==player);
        routes.removeIf(job -> job.owner().equals(player.getUUID()));
        surveys.removeIf(job -> job.owner().equals(player.getUUID()));
        long now = System.currentTimeMillis();
        List<BuildClaim> mine = new ArrayList<>();
        for (BuildClaim claim : claims.all()) {
            BuildMemory m = memories.get(claim.taskId);
            if (m != null && uuid.equals(m.ownerUuid) && !commits.busy(m.taskId)) {
                mine.add(claim);
            }
        }
        for (BuildClaim claim : mine) {
            List<BuildClaim> promoted = new ArrayList<>();
            claims.release(claim.id, claim.taskId, "owner_offline", now, promoted);
            log(claim.taskId, "认领", "WARN", "玩家离线，认领 " + claim.id
                    + " 已释放");
            for (BuildClaim up : promoted) {
                if (memories.containsKey(up.taskId)) {
                    log(up.taskId, "认领", "INFO", "空间已腾出，排队认领 " + up.id + " 晋升为 ACTIVE");
                    markDirty(up.taskId);
                }
            }
            markDirty(claim.taskId);
        }
    }

    public void tick(MinecraftServer currentServer) {
        if (server == null || currentServer == null) {
            return;
        }
        tickCounter++;
        tickArchives();
        tickRoutes();
        tickSurveys();
        if (tickCounter % 200 == 0) resumePages.expire(System.currentTimeMillis());
        commits.tick(BuilderConfig.globalBlocksPerTick(), BuilderConfig.BLOCKS_PER_TICK.getAsInt(),
                System.nanoTime() + BuilderConfig.writeBudgetMs() * 1_000_000L);
        // 每秒巡检一次租约：崩掉/退出的 Agent 到期自动让出空间，排队者立刻顶上
        if (tickCounter % 20 == 0 && claims.size() > 0) {
            long now = System.currentTimeMillis();
            for (BuildClaim expired : claims.expire(now, commits::busy)) {
                if (memories.containsKey(expired.taskId)) {
                    log(expired.taskId, "认领", "WARN", "Agent " + expired.agentId + " 租约到期，认领 "
                            + expired.id + " 已自动释放，空间让给排队者");
                    markDirty(expired.taskId);
                }
            }
        }
        if (tickCounter % 10 == 0) for (BuildMemory m : memories.values()) {
            if (m.progress != null && commits.busy(m.taskId)) dirtyStates.add(m.taskId);
        }
        if (tickCounter % 5 == 0 && !dirtyStates.isEmpty()) {
            for (String taskId : dirtyStates) {
                BuildMemory m = memories.get(taskId);
                if (m != null) {
                    pushState(m, false, null);
                }
            }
            dirtyStates.clear();
        }
        if (tickCounter % 100 == 0) {
            for (BuildMemory m : memories.values()) {
                flushDirty(m);
                updateItemPointer(m);
            }
        }
    }

}
