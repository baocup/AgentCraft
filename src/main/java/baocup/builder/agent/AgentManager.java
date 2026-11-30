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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import baocup.builder.BuilderConfig;
import baocup.builder.BuilderMod;
import baocup.builder.item.ExternalBuildWandItem;
import baocup.builder.item.ItemData;
import baocup.builder.memory.BuildMemory;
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
    private final Map<String, CommitJob> commitJobs = new LinkedHashMap<>();
    /** 多 Agent 选区认领板：空间仲裁 + 排队 + 租约，认领与 Agent 数量都不设上限。 */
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

    private AgentManager() {
    }

    public static AgentManager get() {
        return INSTANCE;
    }

    public static void init(MinecraftServer minecraftServer) {
        AgentManager m = INSTANCE;
        m.server = minecraftServer;
        m.gameDir = minecraftServer.getServerDirectory().toAbsolutePath();
        m.store = new MemoryStore(m.gameDir);
        m.store.init();
        m.memories.clear();
        m.memories.putAll(m.store.loadAll());
        m.commitJobs.clear();
        m.claims.clear();
        m.watchers.clear();
        m.dirtyStates.clear();
        m.selections.load(m.store.loadSelections());
        BlockIndex.get().loadExternal(m.gameDir);
        m.recoverJournals();
        BuilderMod.LOGGER.info("[建造] 记忆已从 {} 恢复，共 {} 个建造任务",
                m.store.root(), m.memories.size());
        selfCheck();
        // 外部 Agent 的 MCP 接口已下沉到客户端（ClientBuildHost）：每个客户端独立端口，
        // 几何编译 / VoxelWorld / 拍照渲染都在本地，服务端只负责接收方块提交。
        BuilderMod.LOGGER.info("[建造] 外部 Agent 接口在客户端开放，服务端只接收 C2SCommit 方块提交");
    }

    /**
     * 崩溃恢复：把上次没写完的提交事务从 WAL 重建回写入队列。
     *
     * <p>不依赖 Minecraft autosave —— 世界可能已经回滚，但日志里的方块还在。
     * 消费顺序与写入顺序都按同一个 y 优先 key 排序，所以跳过前 {@code consumed} 条
     * 就是「还没写进世界的部分」，重建是确定性的。
     */
    private void recoverJournals() {
        var unfinished = baocup.builder.memory.BuildJournal.scan(store.journalDir());
        if (unfinished.isEmpty()) {
            return;
        }
        for (var recovered : unfinished.values()) {
            BuildMemory m = memories.get(recovered.taskId);
            if (m == null) {
                BuilderMod.LOGGER.warn("[建造] 提交日志 {} 没有对应任务记忆，跳过恢复", recovered.taskId);
                continue;
            }
            m.ensureRegions();
            CommitJob job = new CommitJob(recovered.taskId, recovered.dimension);
            job.regionId = recovered.regionId == null || recovered.regionId.isBlank()
                    ? BuildRegion.ROOT_ID : recovered.regionId;
            BuildRegion region = m.region(job.regionId);
            if (region == null || region.bounds() == null) {
                region = m.activeRegion();
                job.regionId = region.id;
            }
            job.bounds = region.bounds() == null ? null : region.bounds().copy();
            job.summary = recovered.summary;
            List<baocup.builder.memory.BuildJournal.Entry> sorted =
                    new ArrayList<>(recovered.entries);
            sorted.sort(java.util.Comparator.comparingLong(
                    e -> commitSortKey(e.x(), e.y(), e.z())));
            long skip = Math.min(recovered.consumed, sorted.size());
            for (int i = (int) skip; i < sorted.size(); i++) {
                var e = sorted.get(i);
                job.pending.put(commitSortKey(e.x(), e.y(), e.z()),
                        new CommitBlock(e.x(), e.y(), e.z(), e.state()));
            }
            job.total = sorted.size();
            job.consumed = skip;
            job.lastCheckpoint = skip;
            // 客户端崩溃后不一定会重发 last：这里强制收尾，先把已有部分写完并归档，
            // 剩余缺口由 reconcile 对账补差，而不是无限期挂在队列里。
            job.last = true;
            job.recovered = true;
            job.journal = new baocup.builder.memory.BuildJournal(store.journalDir(), recovered.taskId);
            job.journal.open(recovered.dimension, job.regionId,
                    job.bounds == null ? null : job.bounds.toArray(), recovered.summary);
            commitJobs.put(recovered.taskId, job);
            m.status = "BUILDING";
            m.stage = "崩溃恢复 · 补写未完成提交";
            log(recovered.taskId, "提交", "WARN", "检测到未完成的提交事务：日志共 "
                    + sorted.size() + " 格，已写入 " + skip + " 格，正在补写剩余 "
                    + job.pending.size() + " 格（不依赖自动存档）");
        }
        BuilderMod.LOGGER.info("[建造] 崩溃恢复：重建 {} 个未完成提交事务", unfinished.size());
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
        if (m.store != null) {
            for (BuildMemory memory : m.memories.values()) {
                m.store.save(memory);
            }
            m.store.saveSelections(m.selections.toJson());
            BuilderMod.LOGGER.info("[建造] 已保存 {} 份记忆与玩家选区", m.memories.size());
        }
        // 正常关服：把每个未完成队列的消费进度写进 WAL，下次启动据此精确续写。
        // 崩溃走不到这里也没关系 —— 批次本身已经 fsync，最多重放一个 ckpt 间隔。
        for (CommitJob job : m.commitJobs.values()) {
            if (job.journal != null) {
                job.journal.checkpoint(job.consumed);
                job.journal.close();
            }
        }
        m.commitJobs.clear();
        m.claims.clear();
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


    public void setSelection(Player player, Bounds bounds, String dimension) {
        selections.set(player.getUUID(), bounds, dimension);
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
        m.taskId = taskId;
        m.linkMode = "external";
        m.ownerUuid = player.getUUID().toString();
        m.ownerName = player.getGameProfile().getName();
        m.dimension = player.serverLevel().dimension().location().toString();
        SelectionStore.Entry selection = selections.get(player.getUUID());
        // Agent 自建任务不在这里直接载入玩家选区：总根区由客户端 sync 显式带 rootBounds 继承（只读），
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
            player = server.getPlayerList().getPlayer(UUID.fromString(m.ownerUuid));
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
        return store == null ? new ArrayList<>() : store.loadPlacements(taskId, version);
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
                ServerPlayer player = server.getPlayerList().getPlayer(UUID.fromString(m.ownerUuid));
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
            return level == null ? server.overworld() : level;
        } catch (Exception e) {
            return server.overworld();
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
        ModPackets.S2CState packet = new ModPackets.S2CState(m.taskId, open, json);
        if (only != null) {
            PacketDistributor.sendToPlayer(only, packet);
            return;
        }
        Set<UUID> targets = watchers.get(m.taskId);
        if (targets == null) {
            return;
        }
        for (UUID uuid : targets) {
            ServerPlayer player = server.getPlayerList().getPlayer(uuid);
            if (player != null) {
                PacketDistributor.sendToPlayer(player, packet);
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
        if (taskId == null || taskId.isBlank() || taskId.length() > 100) {
            return;
        }
        BuildMemory m = memories.get(taskId);
        if ("sync".equals(action) || "close".equals(action)) {
            if (m == null) {
                m = createMemory(sp, taskId, heldLinkMode(sp));
            }
            if ("close".equals(action)) {
                Set<UUID> set = watchers.get(taskId);
                if (set != null) set.remove(sp.getUUID());
                return;
            }
            // Agent 注册新任务时继承玩家手杖选定的总根区（对 agent 只读）：客户端在 sync 数据里带
            // rootBounds。仅当任务尚无根区几何时载入，避免覆盖已建好的区域树。隔离改由互不重叠的
            // 一级认领子区保证，根区几何始终来自玩家同一个总根区。
            if (!data.isBlank()) {
                JsonObject syncArgs = parseObject(data);
                if (syncArgs.has("rootBounds")) {
                    try {
                        Bounds rootBounds = boundsArgument(syncArgs, "rootBounds");
                        if (!m.hasBounds || m.bounds == null) {
                            m.resetRegions(rootBounds);
                            m.dimension = Json.str(syncArgs, "dimension", m.dimension);
                            saveMemory(m);
                            log(taskId, "记忆", "INFO", "继承玩家总根区 " + rootBounds.display()
                                    + "（agent 只读；认领在其下建一级子区）");
                        }
                    } catch (Exception e) {
                        log(taskId, "记忆", "WARN", "继承总根区失败：" + e.getMessage());
                    }
                }
            }
            watchers.computeIfAbsent(taskId, k -> new LinkedHashSet<>()).add(sp.getUUID());
            pushState(m, false, sp);
            return;
        }
        if (!authorized(sp, taskId)) {
            sp.sendSystemMessage(Component.literal("§c[建造] 该物品没有绑定此任务，操作已拒绝"));
            return;
        }
        if (m == null) {
            m = createMemory(sp, taskId, heldLinkMode(sp));
        }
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
            int[] b = bounds.toArray();
            BlockPos first = new BlockPos(b[0], b[1], b[2]);
            BlockPos second = new BlockPos(b[3], b[4], b[5]);
            ItemData.update(stack, tag -> {
                ItemData.putPoint(tag, ItemData.P1, first);
                ItemData.putPoint(tag, ItemData.P2, second);
                tag.putString(ItemData.DIM, dimension);
            });
            setSelection(player, bounds, dimension);
            m.resetRegions(bounds);
            m.dimension = dimension;
            m.blocksPlacedTotal = 0;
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
        for (InteractionHand hand : InteractionHand.values()) {
            ItemStack stack = player.getItemInHand(hand);
            if (stack.getItem() instanceof ExternalBuildWandItem && taskId.equals(ItemData.taskId(stack))) {
                return true;
            }
        }
        BuildMemory m = memories.get(taskId);
        return m != null && m.ownerUuid.equals(player.getUUID().toString());
    }

    private void applyBounds(ServerPlayer player, BuildMemory m, String data) {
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
                values[i] = array.get(i).getAsInt();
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
        m.resetRegions(bounds);
        m.dimension = player.serverLevel().dimension().location().toString();
        setSelection(player, bounds, m.dimension);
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
            values[i] = array.get(i).getAsInt();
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
    }

    private void applyFocusRegion(ServerPlayer player, BuildMemory m, String data) {
        applyFocusRegion(m, data, null);
    }

    private void applyFocusRegion(BuildMemory m, String data, JsonObject out) {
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
        m.status = "IDLE";
        m.stage = "聚焦区域 · " + region.name;
        regionChanged(m);
        if (out != null) {
            out.addProperty("focused", true);
            out.addProperty("activeRegionId", region.id);
            out.addProperty("previousRegionId", previous);
            out.addProperty("exitedToRoot", BuildRegion.ROOT_ID.equals(region.id));
            out.add("region", Json.GSON.toJsonTree(region));
            // 上一区的提交队列还没写完时，本区 submit_build 会被「不能混合区域」拒收
            CommitJob job = commitJobs.get(m.taskId);
            boolean busy = job != null && !job.pending.isEmpty() && !job.regionId.equals(region.id);
            out.addProperty("commitBusy", busy);
            if (busy) {
                out.addProperty("commitBusyRegionId", job.regionId);
                out.addProperty("commitBusyPending", job.pending.size());
                out.addProperty("hint", "上一区还有 " + job.pending.size() + " 格正在写入世界："
                        + "先用 get_build_status 等到 done，再对本区 submit_build，"
                        + "否则服务端会因「同一提交队列不能混合区域」拒收");
            } else {
                out.addProperty("hint", "已切到 " + region.name + "；需要该区已提交成果时先 resume 分页恢复，"
                        + "再用 survey_terrain 复核地形后建模");
            }
        }
        log(m.taskId, "区域", "INFO", "已聚焦 " + region.name + " [" + region.id + "]，后续建模只载入该区域");
    }

    private void applyCreateRegion(ServerPlayer player, BuildMemory m, String data, JsonObject out) {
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
            region.setBounds(bounds);
        }
        region.touch();
        regionChanged(m);
        if (out != null) {
            out.add("region", Json.GSON.toJsonTree(region));
        }
        log(m.taskId, "区域", "INFO", "更新区域 " + region.name + "：" + region.status + " " + region.progress + "%");
    }

    private void applyDeleteRegion(ServerPlayer player, BuildMemory m, String data, JsonObject out) {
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
        net.minecraft.server.level.ServerLevel level = resolveAnyLevel(server, m.dimension);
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

    private record CommitBlock(int x, int y, int z, String fullState) {
    }

    /** 高风险方块（重力 / 需支撑 / 树叶）的完整状态，归档前用它校验是否被原版规则抹掉。 */
    private record PlacedBlock(int x, int y, int z,
                               net.minecraft.world.level.block.state.BlockState state) {
    }

    /** 按 y 优先排序的坐标 key：保证从下往上写，支撑方块先到位。 */
    private static long commitSortKey(int x, int y, int z) {
        return (((long) (y + 64) & 0xFFF) << 52)
                | (((long) x & 0x3FFFFFF) << 26)
                | ((long) z & 0x3FFFFFF);
    }

    /** 一个任务的分批提交队列；全部收到并写完才归档。 */
    private static final class CommitJob {
        final String taskId;
        final String dimension;
        String regionId = BuildRegion.ROOT_ID;
        /** TreeMap + y 优先 key：天然按「从下往上」的顺序写入。 */
        final Map<Long, CommitBlock> pending = new java.util.TreeMap<>();
        /** 高风险方块清单：归档前逐个校验有没有被原版规则抹掉，普通方块不记录以节省开销。 */
        final List<PlacedBlock> placed = new ArrayList<>();
        /** 本次实际写入世界的全部方块：提交完成后并入版本方块图归档，供 resume / 局部预览 / 回滚读取。 */
        final List<CommitBlock> committed = new ArrayList<>();
        Bounds bounds;
        String summary = "";
        boolean last;
        int total;
        /** 实际写入格数 / 状态解析失败 / 区块未加载 / 写入后又消失，用于诊断。 */
        int written;
        int failedState;
        int failedLoaded;
        int vanished;
        int forbiddenSkipped;
        int outsideRegion;
        String firstRaw = "";
        String sampleRaw = "";
        /** 预写日志：批次先落盘再进队列，崩溃后据此重建，不依赖 Minecraft autosave。 */
        baocup.builder.memory.BuildJournal journal;
        /** 已从 pending 消费的条数（写入或判定丢弃），与日志 ckpt 对应。 */
        long consumed;
        /** 上次写 ckpt 时的 consumed，用来节流 fsync。 */
        long lastCheckpoint;
        /** 归档已落盘且日志已关闭：只有此时才算真正 done。 */
        boolean durable;
        /** 由崩溃恢复重建的队列，用于在状态里提示需要对账。 */
        boolean recovered;

        CommitJob(String taskId, String dimension) {
            this.taskId = taskId;
            this.dimension = dimension == null || dimension.isBlank()
                    ? "minecraft:overworld" : dimension;
        }
    }

    /** 接收客户端提交的方块批次；只校验任务归属，几何与渲染完全由客户端负责。 */
    public void applyClientCommit(Player player, ModPackets.C2SCommit payload) {
        if (server == null || payload == null || !(player instanceof ServerPlayer sp)) {
            return;
        }
        String taskId = payload.taskId();
        if (taskId == null || taskId.isBlank() || taskId.length() > 100) {
            return;
        }
        BuildMemory m = memories.get(taskId);
        if (m == null && authorized(sp, taskId)) {
            m = createMemory(sp, taskId, "external");
        }
        if (m == null || !authorized(sp, taskId)) {
            log(taskId, "提交", "WARN", "非任务所有者或未授权物品提交方块，已拒绝");
            return;
        }
        m.ensureRegions();
        if (m.bounds == null) {
            log(taskId, "提交", "WARN", "尚未选择根建造区，已拒绝提交");
            return;
        }
        JsonObject root;
        try {
            root = Json.GSON.fromJson(payload.payload(), JsonObject.class);
        } catch (Exception e) {
            log(taskId, "提交", "WARN", "提交内容不是合法 JSON：" + e.getMessage());
            return;
        }
        if (root == null) {
            return;
        }
        String requestedRegion = Json.str(root, "regionId", m.activeRegionId);
        BuildRegion region = m.region(requestedRegion);
        if (region == null || region.bounds() == null) {
            log(taskId, "提交", "WARN", "提交区域不存在：" + requestedRegion);
            return;
        }
        // 后端强制分区（与客户端 multiAgentRootBlocked 互为兜底）：≥2 个 ACTIVE 认领即多 Agent 并行，
        // 禁止直接往根区提交——必须先 claim_bounds/create_region 把子区规划落到服务端区域树并聚焦，
        // 玩家手杖才能看到子区。绕过客户端守卫的「私下分区」提交在这里被拒。
        if (BuilderConfig.requireSubregionsMultiAgent()
                && !Json.bool(root, "force", false)
                && BuildRegion.ROOT_ID.equals(region.id)
                && claims.active().size() >= 2) {
            log(taskId, "提交", "WARN", "多 Agent 并行禁止直接在根区建模，已拒绝提交；"
                    + "请先 claim_bounds 认领子区（自动建一级子区）或 create_region 划子区并聚焦");
            notifyCommitRejected(sp, taskId, "partition_required", 0, 0, 0,
                    "多 Agent 并行必须先划分子区域：先 claim_bounds 认领子区（自动建一级子区并聚焦），"
                            + "或 create_region 在总根区下划子区并 focus_region 聚焦，再 submit_build。"
                            + "子区规划必须提交到服务端区域树，玩家才能看到；不能只在本地脚本里私下分区。");
            return;
        }
        // 多 Agent 空间隔离：排队中的认领还没拿到空间，不能写；
        // 同时兜住任何任务（含手杖任务）写进别人 ACTIVE 认领的情况。
        BuildClaim ownClaim = claims.byTask(taskId);
        if (ownClaim != null && !ownClaim.active()) {
            log(taskId, "提交", "WARN", "认领仍在排队第 " + claims.queuePosition(ownClaim)
                    + " 位，空间还没轮到本 Agent，已拒绝提交");
            return;
        }
        for (BuildClaim other : claims.active()) {
            if (!other.taskId.equals(taskId) && other.bounds != null
                    && other.dimension != null && other.dimension.equals(m.dimension)
                    && other.bounds.intersects(region.bounds())) {
                log(taskId, "提交", "WARN", "本区域与 Agent " + other.agentId
                        + " 的 ACTIVE 认领重叠，已拒绝提交");
                return;
            }
        }
        // 背压准入：写队列已超容量就拒收这一批并通知客户端稍后重试。宁可慢，不可崩、不可丢。
        // 客户端 submit_build 会先用 submit_admission 预检，这里是服务端最后一道闸。
        JsonArray incomingBlocks = root.getAsJsonArray("blocks");
        int incoming = incomingBlocks == null ? 0 : incomingBlocks.size();
        CommitJob queued = commitJobs.get(taskId);
        int pendingNow = queued == null ? 0 : queued.pending.size();
        int capacity = BuilderConfig.maxPendingSubmitBlocks();
        if (pendingNow + incoming > capacity) {
            int retry = retryAfterMs(pendingNow + incoming - capacity);
            log(taskId, "提交", "WARN", "写队列背压：待写 " + pendingNow + " + 本批 " + incoming
                    + " 超过上限 " + capacity + "，已拒收；请 " + retry + "ms 后重试");
            notifyCommitRejected(sp, taskId, "backpressure", pendingNow, capacity, retry);
            return;
        }
        CommitJob job = queued;
        if (job == null) {
            job = new CommitJob(taskId, m.dimension == null || m.dimension.isBlank()
                    ? payload.dimension() : m.dimension);
            job.regionId = region.id;
            job.journal = new baocup.builder.memory.BuildJournal(store.journalDir(), taskId);
            job.journal.open(job.dimension, region.id, region.bounds().toArray(),
                    Json.str(root, "summary", ""));
            commitJobs.put(taskId, job);
        } else if (!job.regionId.equals(region.id)) {
            log(taskId, "提交", "WARN", "同一提交队列不能混合区域：" + job.regionId + " / " + region.id);
            return;
        }
        job.bounds = region.bounds().copy();
        if (job.summary.isBlank()) {
            job.summary = Json.str(root, "summary", "").trim();
        }
        JsonArray blocks = root.getAsJsonArray("blocks");
        List<baocup.builder.memory.BuildJournal.Entry> accepted = new ArrayList<>();
        if (blocks != null) {
            for (JsonElement element : blocks) {
                try {
                    JsonArray one = element.getAsJsonArray();
                    if (one.size() < 4) {
                        continue;
                    }
                    int x = one.get(0).getAsInt();
                    int y = one.get(1).getAsInt();
                    int z = one.get(2).getAsInt();
                    String state = one.get(3).getAsString();
                    if (!region.bounds().contains(x, y, z)) {
                        job.outsideRegion++;
                        continue;
                    }
                    if (m.forbiddenAt(x, y, z) != null) {
                        job.forbiddenSkipped++;
                        continue;
                    }
                    if (job.firstRaw.isBlank()) {
                        job.firstRaw = state;
                    }
                    accepted.add(new baocup.builder.memory.BuildJournal.Entry(x, y, z, state));
                } catch (Exception ignored) {
                    // 跳过坏条目
                }
            }
        }
        // WAL：先落盘并 fsync，再进内存队列。崩溃在这一批之后任何时刻都能重建。
        if (job.journal != null) {
            job.journal.batch(accepted, payload.last());
        }
        int received = accepted.size();
        for (var entry : accepted) {
            job.pending.put(commitSortKey(entry.x(), entry.y(), entry.z()),
                    new CommitBlock(entry.x(), entry.y(), entry.z(), entry.state()));
        }
        if (job.total == 0 && received > 0) {
            log(taskId, "提交", "INFO", "首个方块示例：" + job.firstRaw);
        }
        job.total += received;
        if (payload.last()) {
            job.last = true;
        }
        log(taskId, "提交", "INFO", "客户端提交 " + received + " 格（累计 " + job.total
                + "），服务端排队写入世界");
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
            PacketDistributor.sendToPlayer(sp, new ModPackets.S2CQueryResult(requestId, json, 0, true));
            return;
        }
        List<String> chunks = chunkByUtf8(json, QUERY_CHUNK_BYTES, QUERY_CHUNK_CHARS);
        for (int i = 0; i < chunks.size(); i++) {
            PacketDistributor.sendToPlayer(sp,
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

    /** 服务端拒收提交时主动通知客户端，避免「客户端以为提交了、服务端其实丢了」。 */
    private void notifyCommitRejected(ServerPlayer sp, String taskId, String reason,
                                      int pending, int capacity, int retry) {
        notifyCommitRejected(sp, taskId, reason, pending, capacity, retry, "");
    }

    private void notifyCommitRejected(ServerPlayer sp, String taskId, String reason,
                                      int pending, int capacity, int retry, String hint) {
        JsonObject o = new JsonObject();
        o.addProperty("query", "commit_rejected");
        o.addProperty("taskId", taskId);
        o.addProperty("reason", reason);
        o.addProperty("pendingBlocks", pending);
        o.addProperty("capacity", capacity);
        o.addProperty("retryAfterMs", retry);
        if (hint != null && !hint.isBlank()) {
            o.addProperty("hint", hint);
        }
        sendQueryResult(sp, taskId, o);
    }

    /**
     * 提交准入预检：客户端在真正发方块前先问一次「现在能不能提交」。
     * 返回待写量 / 容量 / 上一批是否落盘，让客户端把「小步频繁提交」节奏对齐到服务端写入能力。
     */
    private void querySubmitAdmission(ServerPlayer sp, BuildMemory m, String payload, JsonObject out) {
        JsonObject args = parseObject(payload);
        CommitJob job = commitJobs.get(m.taskId);
        int pending = job == null ? 0 : job.pending.size();
        int capacity = BuilderConfig.maxPendingSubmitBlocks();
        int blocks = Math.max(0, Json.integer(args, "requestedBlocks", Json.integer(args, "blocks", 0)));
        boolean allowed = pending + blocks <= capacity;
        out.addProperty("allowed", allowed);
        out.addProperty("pendingBlocks", pending);
        out.addProperty("capacity", capacity);
        out.addProperty("requestedBlocks", blocks);
        out.addProperty("retryAfterMs", allowed ? 0 : retryAfterMs(pending + blocks - capacity));
        if (job != null) {
            JsonObject previous = new JsonObject();
            previous.addProperty("version", m.version);
            previous.addProperty("durable", job.durable);
            previous.addProperty("last", job.last);
            previous.addProperty("written", job.written);
            previous.addProperty("total", job.total);
            out.add("previousSubmit", previous);
        }
        if (!allowed) {
            out.addProperty("reason", "写队列待写 " + pending + " + 本次 " + blocks
                    + " 超过上限 " + capacity + "；请等待写入消化或减小单次提交量");
        }
    }

    private void tickClientCommits(MinecraftServer currentServer) {
        if (commitJobs.isEmpty()) {
            return;
        }
        // 多 Agent 公平排队：每个有活的队列都分到一份预算，总量受全局上限约束。
        // 单 Agent 时 share == blocksPerTick，行为与原来完全一致；Agent 越多每份越小，
        // 但人人有份，不会饿死后来者，也不会 N 个 Agent 各写满预算把服务端写爆。
        int waiting = 0;
        for (CommitJob job : commitJobs.values()) {
            if (!job.pending.isEmpty()) {
                waiting++;
            }
        }
        int perTask = Math.max(16, BuilderConfig.BLOCKS_PER_TICK.getAsInt());
        int share = Math.max(16, Math.min(perTask,
                BuilderConfig.globalBlocksPerTick() / Math.max(1, waiting)));
        // 每 tick 写入时间预算：超时就停，剩余队列下一 tick 继续。宁可慢，不可崩。
        long deadline = System.nanoTime() + Math.max(1, BuilderConfig.writeBudgetMs()) * 1_000_000L;
        Iterator<Map.Entry<String, CommitJob>> iterator = commitJobs.entrySet().iterator();
        while (iterator.hasNext()) {
            CommitJob job = iterator.next().getValue();
            var level = resolveAnyLevel(currentServer, job.dimension);
            if (level == null) {
                continue;
            }
            int budget = share;
            int processed = 0;
            List<Long> done = new ArrayList<>();
            BuildMemory memory = memories.get(job.taskId);
            BuildRegion region = memory == null ? null : memory.region(job.regionId);
            Bounds authoritativeBounds = region == null ? null : region.bounds();
            for (Map.Entry<Long, CommitBlock> entry : job.pending.entrySet()) {
                if (processed >= budget) {
                    break;
                }
                if ((processed & 63) == 0 && System.nanoTime() > deadline) {
                    break;
                }
                CommitBlock block = entry.getValue();
                BlockPos pos = new BlockPos(block.x(), block.y(), block.z());
                if (memory != null && memory.forbiddenAt(block.x(), block.y(), block.z()) != null) {
                    job.forbiddenSkipped++;
                    done.add(entry.getKey());
                    processed++;
                    continue;
                }
                if (authoritativeBounds == null || !authoritativeBounds.contains(block.x(), block.y(), block.z())) {
                    job.outsideRegion++;
                    done.add(entry.getKey());
                    processed++;
                    continue;
                }
                var state = BlockIndex.toState(block.fullState());
                if (state == null) {
                    int bracket = block.fullState().indexOf('[');
                    String base = bracket > 0 ? block.fullState().substring(0, bracket)
                            : block.fullState();
                    state = BlockIndex.toState(base);
                }
                if (state == null) {
                    // 状态字符串解析不出来：记进统计，绝不能静默丢掉
                    job.failedState++;
                    if (job.sampleRaw.isBlank()) {
                        job.sampleRaw = block.fullState();
                    }
                    done.add(entry.getKey());
                    processed++;
                    continue;
                }
                if (pos.getY() < level.getMinBuildHeight() || pos.getY() >= level.getMaxBuildHeight()) {
                    job.failedState++;
                    if (job.sampleRaw.isBlank()) {
                        job.sampleRaw = block.fullState() + " @y=" + block.y() + "（超出世界高度）";
                    }
                    done.add(entry.getKey());
                    processed++;
                    continue;
                }
                if (!level.isLoaded(pos)) {
                    level.getChunk(block.x() >> 4, block.z() >> 4);
                }
                if (!level.isLoaded(pos)) {
                    // 区块仍未加载：留在队列里下一 tick 重试，不能算作已写入
                    job.failedLoaded++;
                    processed++;
                    continue;
                }
                // 放置修正：树叶锁成 persistent，否则会按到原木的距离随机衰减消失
                state = BlockIndex.forPlacement(state);
                // flag=2 只同步客户端、不触发邻居更新：避免悬空方块被原版物理规则当场破坏；
                // 重力方块再取消掉落调度，否则它下一 tick 就变成实体，世界与渲染不一致
                level.setBlock(pos, state, 2);
                // 只登记高风险方块：重力 / 当前位置撑不住 / 树叶 / 随机刻会自己变化
                // （冰与雪融化、珊瑚离水变死珊瑚、耕地退化、草方块蔓延……）
                boolean risky = BlockIndex.isGravity(state) || !state.canSurvive(level, pos)
                        || state.hasProperty(net.minecraft.world.level.block.LeavesBlock.PERSISTENT)
                        || state.isRandomlyTicking();
                if (risky) {
                    job.placed.add(new PlacedBlock(block.x(), block.y(), block.z(), state));
                }
                job.written++;
                job.committed.add(block);
                done.add(entry.getKey());
                processed++;
            }
            for (Long key : done) {
                job.pending.remove(key);
            }
            job.consumed += done.size();
            // 每消费 4096 条或队列清空时写一次 ckpt：恢复时据此跳过已写入的前缀。
            if (job.journal != null && (job.pending.isEmpty()
                    || job.consumed - job.lastCheckpoint >= 4096)) {
                job.journal.checkpoint(job.consumed);
                job.lastCheckpoint = job.consumed;
            }
            if (job.last && job.pending.isEmpty()) {
                verifyPlacements(job, level);
                finishCommitJob(job);
                iterator.remove();
            }
            if (System.nanoTime() > deadline) {
                // 本 tick 时间预算用尽：当前任务已收尾（ckpt/归档），其余任务下一 tick 再写。
                break;
            }
        }
    }

    /**
     * 归档前校验：重力方块、撑不住的支撑件、树叶都可能被原版规则改掉。
     * 逐个核对，丢了就按原状态补写一次；仍然不在的计入 vanished 并写日志，
     * 这样「渲染里有、世界里没有」的差异会被发现，而不是静默存在。
     */
    private void verifyPlacements(CommitJob job,
                                  net.minecraft.server.level.ServerLevel level) {
        if (job.placed.isEmpty()) {
            return;
        }
        int restored = 0;
        List<String> missing = new ArrayList<>();
        Map<String, Integer> restoredByBlock = new java.util.HashMap<>();
        for (PlacedBlock entry : job.placed) {
            BlockPos pos = new BlockPos(entry.x(), entry.y(), entry.z());
            if (!level.isLoaded(pos)) {
                continue;
            }
            if (level.getBlockState(pos).getBlock() == entry.state().getBlock()) {
                continue;
            }
            String blockId = String.valueOf(net.minecraft.core.registries.BuiltInRegistries.BLOCK
                    .getKey(entry.state().getBlock()));
            level.setBlock(pos, entry.state(), 2);
            if (level.getBlockState(pos).getBlock() == entry.state().getBlock()) {
                restored++;
                restoredByBlock.merge(blockId, 1, Integer::sum);
            } else {
                job.vanished++;
                if (missing.size() < 5) {
                    missing.add("(" + entry.x() + "," + entry.y() + "," + entry.z() + ") "
                            + blockId);
                }
            }
        }
        if (restored > 0 || job.vanished > 0) {
            StringBuilder detail = new StringBuilder("归档前校验：补写 ")
                    .append(restored).append(" 格");
            if (!restoredByBlock.isEmpty()) {
                detail.append("，Top 方块=");
                restoredByBlock.entrySet().stream()
                        .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                        .limit(5)
                        .forEach(e -> detail.append(e.getKey()).append('×')
                                .append(e.getValue()).append(' '));
            }
            detail.append("，仍缺失 ").append(job.vanished).append(" 格");
            if (!missing.isEmpty()) {
                detail.append("，示例 ").append(String.join("、", missing));
            }
            log(job.taskId, "提交", job.vanished > 0 ? "WARN" : "INFO", detail.toString());
        }
    }

    // ------------------------------------------------------------------
    // 客户端世界查询：read_world / get_build_status / resume
    // ------------------------------------------------------------------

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
        BuildMemory m = memories.get(taskId);
        if (m == null && authorized(sp, taskId)) {
            m = createMemory(sp, taskId, "external");
        }
        if (m == null || !authorized(sp, taskId)) {
            out.addProperty("error", "没有该任务的访问权限");
            sendQueryResult(sp, requestId, out);
            return;
        }
        m.ensureRegions();
        try {
            switch (payload.query()) {
                case "read_world" -> queryReadWorld(sp, m, payload.payload(), out);
                case "survey_terrain" -> querySurveyTerrain(sp, m, payload.payload(), out);
                case "ground_columns" -> queryGroundColumns(sp, m, payload.payload(), out);
                case "load_world" -> queryLoadWorld(sp, m, payload.payload(), out);
                case "submit_admission" -> querySubmitAdmission(sp, m, payload.payload(), out);
                case "review_build" -> queryReviewBuild(sp, m, payload.payload(), out);
                case "get_build_status" -> queryBuildStatus(taskId, out);
                case "resume" -> queryResume(sp, taskId, payload.payload(), out);
                case "reconcile" -> queryReconcile(sp, m, payload.payload(), out);
                case "list_versions" -> queryListVersions(taskId, out);
                case "revert" -> queryRevert(taskId, payload.payload(), out);
                case "list_regions" -> {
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
        if (agentId.isBlank()) {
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
        long now = System.currentTimeMillis();
        long ttl = Math.max(30, Json.integer(args, "leaseSeconds", BuilderConfig.claimLeaseSeconds())) * 1000L;
        ClaimBoard.Outcome outcome = claims.claim(agentId, Json.str(args, "agentName", ""),
                m.taskId, dimension, bounds, ttl, Json.bool(args, "wait", false), now);
        if (outcome.claim == null) {
            out.addProperty("error", outcome.error == null ? "认领失败" : outcome.error);
            out.add("conflicts", claimsJson(outcome.conflicts, now));
            return;
        }
        BuildClaim claim = outcome.claim;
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
        m.activeRegionId = claimRegion.id;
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
        out.addProperty("activeRegionId", claimRegion.id);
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
        if (released == null) {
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
        long ttl = Math.max(30, Json.integer(args, "leaseSeconds", BuilderConfig.claimLeaseSeconds())) * 1000L;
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

    /** 分页扫描选区全部或局部真实地形；单次工作量有限，但整个选区没有体积上限。 */
    /**
     * 主 Agent 验收：跨区检查邻区衔接 / 错位 / 建造质量。数据源是各任务归档的建造方块（无地形噪声），
     * 按 ACTIVE 认领逐区载入，再对相邻认领做接缝分析（X/Z 缝比高度轮廓、Y 缝比 footprint），
     * 回报 gap / heightMismatch 数量与可修坐标，供主 Agent 派单修复或亲自补缝。
     */
    private void queryReviewBuild(ServerPlayer sp, BuildMemory m, String payload, JsonObject out) {
        JsonObject args = parseObject(payload);
        String dimension = sp.serverLevel().dimension().location().toString();
        int gap = Math.max(0, Math.min(8, Json.integer(args, "gap", 1)));
        int maxSamples = Math.max(16, Math.min(4000, Json.integer(args, "maxSamples", 600)));
        int scanBudget = Math.max(10000, Math.min(2000000, Json.integer(args, "scanBudget", 400000)));
        List<BuildClaim> active = new ArrayList<>();
        for (BuildClaim c : claims.active()) {
            if (c.bounds != null && dimension.equals(c.dimension)) {
                active.add(c);
            }
        }
        out.addProperty("dimension", dimension);
        out.addProperty("activeClaims", active.size());
        List<ReviewRegion> regions = new ArrayList<>();
        int scanned = 0;
        boolean budgetHit = false;
        for (BuildClaim c : active) {
            ReviewRegion r = new ReviewRegion();
            r.claim = c;
            BuildMemory mem = memories.get(c.taskId);
            r.version = mem == null ? 0 : mem.version;
            if (r.version > 0) {
                for (Placement p : loadPlacements(c.taskId, r.version)) {
                    if (scanned >= scanBudget) {
                        budgetHit = true;
                        break;
                    }
                    scanned++;
                    if (p == null || p.block == null || "minecraft:air".equals(p.block)
                            || p.isEntity() || p.isEntityRemoval() || !c.bounds.contains(p.x, p.y, p.z)) {
                        continue;
                    }
                    r.blocks.put(VoxelWorld.key(p.x, p.y, p.z), p);
                    long ck = columnKey(p.x, p.z);
                    r.colTop.merge(ck, p.y, Math::max);
                    r.colBottom.merge(ck, p.y, Math::min);
                    r.occupied = r.occupied == null ? new Bounds(p.x, p.y, p.z, p.x, p.y, p.z)
                            : new Bounds(Math.min(r.occupied.x1, p.x), Math.min(r.occupied.y1, p.y),
                                    Math.min(r.occupied.z1, p.z), Math.max(r.occupied.x2, p.x),
                                    Math.max(r.occupied.y2, p.y), Math.max(r.occupied.z2, p.z));
                }
            }
            regionQuality(r);
            regions.add(r);
            if (budgetHit) {
                break;
            }
        }
        out.addProperty("scannedPlacements", scanned);
        out.addProperty("scanBudgetHit", budgetHit);
        JsonArray regionArr = new JsonArray();
        int unfinished = 0;
        int totalFloating = 0;
        for (ReviewRegion r : regions) {
            JsonObject one = new JsonObject();
            one.addProperty("agent", r.claim.agentName);
            one.addProperty("taskId", r.claim.taskId);
            one.addProperty("claimId", r.claim.id);
            one.add("bounds", Json.GSON.toJsonTree(r.claim.bounds.toArray()));
            one.addProperty("version", r.version);
            one.addProperty("builtBlocks", r.blocks.size());
            one.addProperty("floatingBlocks", r.floating);
            one.addProperty("components", r.components);
            one.addProperty("finished", r.blocks.size() > 0);
            if (r.occupied != null) {
                one.add("occupiedBounds", Json.GSON.toJsonTree(r.occupied.toArray()));
            }
            if (r.blocks.isEmpty()) {
                unfinished++;
                one.addProperty("issue", "该区尚无归档建造方块：子 Agent 未 submit_build 或未完工");
            }
            if (r.floating > 0) {
                totalFloating += r.floating;
            }
            regionArr.add(one);
        }
        out.add("regions", regionArr);
        JsonArray seamArr = new JsonArray();
        int seamGaps = 0;
        int seamMismatches = 0;
        int pairs = 0;
        for (int i = 0; i < regions.size(); i++) {
            for (int j = i + 1; j < regions.size(); j++) {
                ReviewRegion a = regions.get(i);
                ReviewRegion b = regions.get(j);
                if (a.blocks.isEmpty() || b.blocks.isEmpty()) {
                    continue;
                }
                int[] ax = seamAxis(a.claim.bounds, b.claim.bounds, gap);
                if (ax == null) {
                    continue;
                }
                pairs++;
                JsonObject seam = new JsonObject();
                seam.addProperty("agentA", a.claim.agentName);
                seam.addProperty("agentB", b.claim.agentName);
                seam.addProperty("taskIdA", a.claim.taskId);
                seam.addProperty("taskIdB", b.claim.taskId);
                analyzeSeam(a, b, ax[0], ax[1] == 1, gap, maxSamples, seam);
                seamGaps += Json.integer(seam, "gapColumns", 0);
                seamMismatches += Json.integer(seam, "heightMismatchColumns", 0);
                seamArr.add(seam);
            }
        }
        out.add("seams", seamArr);
        out.addProperty("adjacentPairs", pairs);
        out.addProperty("seamGapColumns", seamGaps);
        out.addProperty("seamHeightMismatchColumns", seamMismatches);
        out.addProperty("totalFloatingBlocks", totalFloating);
        out.addProperty("unfinishedRegions", unfinished);
        boolean pass = seamGaps == 0 && seamMismatches == 0 && unfinished == 0 && totalFloating == 0;
        out.addProperty("pass", pass);
        StringBuilder advice = new StringBuilder();
        if (active.size() < 2) {
            advice.append("ACTIVE 认领不足 2 个，未形成分区；多 Agent 建造应先由主 Agent 划分子区并各自认领。");
        } else if (pass) {
            advice.append("邻区接缝对齐、无悬空、各区均已完工：验收通过。建议再 capture(mode=world, view=around) 人眼复核外观。");
        } else {
            advice.append("验收未通过：");
            if (seamGaps > 0) {
                advice.append("有 ").append(seamGaps).append(" 列邻区接缝断开（见 seams.samples 可修坐标），派对应子 Agent 补缝；");
            }
            if (seamMismatches > 0) {
                advice.append("有 ").append(seamMismatches).append(" 列邻区高度错位，按 samples.offset 对齐标高；");
            }
            if (unfinished > 0) {
                advice.append("有 ").append(unfinished).append(" 个子区未完工（builtBlocks=0），催办或接管；");
            }
            if (totalFloating > 0) {
                advice.append("有 ").append(totalFloating).append(" 格悬空需补支撑；");
            }
            advice.append("修复后重新 review_build 直到 pass=true。");
        }
        out.addProperty("advice", advice.toString());
    }

    /** 一个认领区在验收里的干净建造数据。 */
    private static final class ReviewRegion {
        BuildClaim claim;
        int version;
        final Map<Long, Placement> blocks = new HashMap<>();
        final Map<Long, Integer> colTop = new HashMap<>();
        final Map<Long, Integer> colBottom = new HashMap<>();
        Bounds occupied;
        int floating;
        int components;
    }

    private static long columnKey(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    /** 逐区质量：6 邻接连通分量数 + 悬空（无支撑路径）方块数。 */
    private static void regionQuality(ReviewRegion r) {
        if (r.blocks.isEmpty()) {
            return;
        }
        int[][] dirs = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
        Set<Long> seen = new HashSet<>();
        int components = 0;
        for (Long start : r.blocks.keySet()) {
            if (!seen.add(start)) {
                continue;
            }
            components++;
            java.util.ArrayDeque<Long> queue = new java.util.ArrayDeque<>();
            queue.addLast(start);
            while (!queue.isEmpty()) {
                long k = queue.removeFirst();
                Placement p = r.blocks.get(k);
                for (int[] d : dirs) {
                    long nk = VoxelWorld.key(p.x + d[0], p.y + d[1], p.z + d[2]);
                    if (r.blocks.containsKey(nk) && seen.add(nk)) {
                        queue.addLast(nk);
                    }
                }
            }
        }
        r.components = components;
        Set<Long> supported = new HashSet<>();
        java.util.ArrayDeque<Long> queue = new java.util.ArrayDeque<>();
        int bottom = r.occupied == null ? 0 : r.occupied.y1;
        for (Map.Entry<Long, Placement> e : r.blocks.entrySet()) {
            Placement p = e.getValue();
            boolean below = r.blocks.containsKey(VoxelWorld.key(p.x, p.y - 1, p.z));
            if (below || p.y == bottom) {
                if (supported.add(e.getKey())) {
                    queue.addLast(e.getKey());
                }
            }
        }
        while (!queue.isEmpty()) {
            long k = queue.removeFirst();
            Placement p = r.blocks.get(k);
            for (int[] d : dirs) {
                long nk = VoxelWorld.key(p.x + d[0], p.y + d[1], p.z + d[2]);
                if (r.blocks.containsKey(nk) && supported.add(nk)) {
                    queue.addLast(nk);
                }
            }
        }
        r.floating = r.blocks.size() - supported.size();
    }

    /** 判定两认领是否相邻：返回 {axis, aLow}（0=x/1=y/2=z，aLow=1 表示 A 在低侧），取间距最小的轴；不相邻返回 null。 */
    private static int[] seamAxis(Bounds a, Bounds b, int gap) {
        int[] best = null;
        int bestDist = Integer.MAX_VALUE;
        boolean oy = a.y1 <= b.y2 && b.y1 <= a.y2;
        boolean oz = a.z1 <= b.z2 && b.z1 <= a.z2;
        boolean ox = a.x1 <= b.x2 && b.x1 <= a.x2;
        if (oy && oz) {
            int d = b.x1 - a.x2 - 1;
            if (d >= 0 && d <= gap && d < bestDist) {
                bestDist = d;
                best = new int[]{0, 1};
            }
            d = a.x1 - b.x2 - 1;
            if (d >= 0 && d <= gap && d < bestDist) {
                bestDist = d;
                best = new int[]{0, 0};
            }
        }
        if (ox && oy) {
            int d = b.z1 - a.z2 - 1;
            if (d >= 0 && d <= gap && d < bestDist) {
                bestDist = d;
                best = new int[]{2, 1};
            }
            d = a.z1 - b.z2 - 1;
            if (d >= 0 && d <= gap && d < bestDist) {
                bestDist = d;
                best = new int[]{2, 0};
            }
        }
        if (ox && oz) {
            int d = b.y1 - a.y2 - 1;
            if (d >= 0 && d <= gap && d < bestDist) {
                bestDist = d;
                best = new int[]{1, 1};
            }
            d = a.y1 - b.y2 - 1;
            if (d >= 0 && d <= gap && d < bestDist) {
                bestDist = d;
                best = new int[]{1, 0};
            }
        }
        return best;
    }

    /** 接缝分析：X/Z 缝比高度轮廓（错位），Y 缝比 footprint 覆盖（衔接），回报可修坐标。 */
    private static void analyzeSeam(ReviewRegion a, ReviewRegion b, int axis, boolean aLow,
                                    int gap, int maxSamples, JsonObject seam) {
        ReviewRegion lo = aLow ? a : b;
        ReviewRegion hi = aLow ? b : a;
        Bounds lb = lo.claim.bounds;
        Bounds hb = hi.claim.bounds;
        int slab = gap + 2;
        int aligned = 0;
        int mismatch = 0;
        int gapCols = 0;
        int empty = 0;
        int maxOffset = 0;
        JsonArray samples = new JsonArray();
        seam.addProperty("axis", axis == 0 ? "x" : axis == 1 ? "y" : "z");
        seam.addProperty("lowAgent", lo.claim.agentName);
        seam.addProperty("highAgent", hi.claim.agentName);
        if (axis == 0 || axis == 2) {
            int freeLo;
            int freeHi;
            int loFace;
            int hiFace;
            if (axis == 0) {
                freeLo = Math.max(lb.z1, hb.z1);
                freeHi = Math.min(lb.z2, hb.z2);
                loFace = lb.x2;
                hiFace = hb.x1;
            } else {
                freeLo = Math.max(lb.x1, hb.x1);
                freeHi = Math.min(lb.x2, hb.x2);
                loFace = lb.z2;
                hiFace = hb.z1;
            }
            seam.addProperty("interfaceCoord", (loFace + hiFace) / 2);
            if (freeLo > freeHi) {
                seam.addProperty("gapColumns", 0);
                seam.addProperty("heightMismatchColumns", 0);
                seam.addProperty("note", "另两轴无重叠，不构成有效接缝");
                return;
            }
            int len = freeHi - freeLo + 1;
            int step = Math.max(1, (len + maxSamples - 1) / maxSamples);
            for (int f = freeLo; f <= freeHi; f += step) {
                Integer aTop = null;
                Integer bTop = null;
                for (int s = 0; s < slab; s++) {
                    int lx = axis == 0 ? loFace - s : f;
                    int lz = axis == 0 ? f : loFace - s;
                    Integer t = lo.colTop.get(columnKey(lx, lz));
                    if (t != null && (aTop == null || t > aTop)) {
                        aTop = t;
                    }
                    int hx = axis == 0 ? hiFace + s : f;
                    int hz = axis == 0 ? f : hiFace + s;
                    t = hi.colTop.get(columnKey(hx, hz));
                    if (t != null && (bTop == null || t > bTop)) {
                        bTop = t;
                    }
                }
                int ix = axis == 0 ? (loFace + hiFace) / 2 : f;
                int iz = axis == 0 ? f : (loFace + hiFace) / 2;
                if (aTop != null && bTop != null) {
                    int diff = Math.abs(aTop - bTop);
                    if (diff > 1) {
                        mismatch++;
                        maxOffset = Math.max(maxOffset, diff);
                        addSeamSample(samples, ix, Math.max(aTop, bTop), iz, "heightMismatch", diff, aTop, bTop);
                    } else {
                        aligned++;
                    }
                } else if (aTop != null || bTop != null) {
                    gapCols++;
                    addSeamSample(samples, ix, aTop != null ? aTop : bTop, iz, "gap", 0,
                            aTop == null ? -1 : aTop, bTop == null ? -1 : bTop);
                } else {
                    empty++;
                }
            }
        } else {
            int xLo = Math.max(lb.x1, hb.x1);
            int xHi = Math.min(lb.x2, hb.x2);
            int zLo = Math.max(lb.z1, hb.z1);
            int zHi = Math.min(lb.z2, hb.z2);
            seam.addProperty("interfaceCoord", (lb.y2 + hb.y1) / 2);
            if (xLo > xHi || zLo > zHi) {
                seam.addProperty("gapColumns", 0);
                seam.addProperty("heightMismatchColumns", 0);
                seam.addProperty("note", "footprint 无重叠，不构成有效接缝");
                return;
            }
            int area = (xHi - xLo + 1) * (zHi - zLo + 1);
            int step = Math.max(1, (int) Math.ceil(Math.sqrt((double) area / maxSamples)));
            int iy = (lb.y2 + hb.y1) / 2;
            for (int x = xLo; x <= xHi; x += step) {
                for (int z = zLo; z <= zHi; z += step) {
                    long ck = columnKey(x, z);
                    Integer lt = lo.colTop.get(ck);
                    Integer hb2 = hi.colBottom.get(ck);
                    boolean lp = lt != null && lt >= lb.y2 - slab + 1;
                    boolean hp = hb2 != null && hb2 <= hb.y1 + slab - 1;
                    if (lp && hp) {
                        aligned++;
                    } else if (lp || hp) {
                        gapCols++;
                        addSeamSample(samples, x, iy, z, "gap", 0, lp ? 1 : 0, hp ? 1 : 0);
                    } else {
                        empty++;
                    }
                }
            }
        }
        seam.addProperty("alignedColumns", aligned);
        seam.addProperty("heightMismatchColumns", mismatch);
        seam.addProperty("gapColumns", gapCols);
        seam.addProperty("emptyColumns", empty);
        seam.addProperty("maxOffset", maxOffset);
        seam.add("samples", samples);
        seam.addProperty("verdict", mismatch == 0 && gapCols == 0 ? "connected"
                : mismatch > 0 ? "misaligned" : "disconnected");
    }

    private static void addSeamSample(JsonArray samples, int x, int y, int z,
                                      String kind, int offset, int aTop, int bTop) {
        if (samples.size() >= 32) {
            return;
        }
        JsonObject s = new JsonObject();
        s.add("pos", Json.GSON.toJsonTree(new int[]{x, y, z}));
        s.addProperty("kind", kind);
        s.addProperty("offset", offset);
        s.addProperty("lowTop", aTop);
        s.addProperty("highTop", bTop);
        samples.add(s);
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
                x = cursor.get(0).getAsLong();
                y = cursor.get(1).getAsLong();
                z = cursor.get(2).getAsLong();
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
                if (!state.isAir()) {
                    JsonArray one = new JsonArray();
                    one.add((int) x);
                    one.add((int) y);
                    one.add((int) z);
                    one.add(String.valueOf(net.minecraft.core.registries.BuiltInRegistries.BLOCK
                            .getKey(state.getBlock())));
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
    private void querySurveyTerrain(ServerPlayer player, BuildMemory memory, String payload, JsonObject out) {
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
            out.addProperty("error", "地形勘测范围必须位于根建造区内");
            return;
        }
        if (box.volume() <= 0) {
            out.addProperty("error", "地形勘测范围不能为空");
            return;
        }
        TerrainSurvey.survey(player.serverLevel(), box, args, out);
    }

    /** 逐列精确地表（1 格 groundY/surface/water），供地基/平整/墙体做地形自适应。 */
    private void queryGroundColumns(ServerPlayer player, BuildMemory memory, String payload, JsonObject out) {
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
        // columns 自己解析 args.bounds / args.footprint；这里把已解析的区域作为兜底。
        TerrainSurvey.columns(player.serverLevel(), args, box, out);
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

    private void queryBuildStatus(String taskId, JsonObject out) {
        BuildMemory m = memories.get(taskId);
        if (m == null) {
            out.addProperty("error", "任务记忆不存在：" + taskId);
            return;
        }
        CommitJob job = commitJobs.get(taskId);
        int pending = job == null ? 0 : job.pending.size();
        out.addProperty("version", m.version);
        out.addProperty("status", m.status);
        out.addProperty("stage", m.stage);
        out.addProperty("blocksPlacedTotal", m.blocksPlacedTotal);
        out.addProperty("pendingWrites", pending);
        out.addProperty("writing", pending > 0);
        out.addProperty("pendingCapacity", BuilderConfig.maxPendingSubmitBlocks());
        out.addProperty("throttled", pending >= BuilderConfig.maxPendingSubmitBlocks());
        // done 只在「队列清空 + 归档已落盘」时为真：崩溃安全语义下，
        // 仅仅世界写完不算完成，必须 WAL 已关闭、方块图已归档。
        boolean durable = job == null || job.durable;
        out.addProperty("durable", durable && pending == 0);
        out.addProperty("done", "DONE".equals(m.status) && pending == 0 && durable);
        if (job != null) {
            out.addProperty("received", job.total);
            out.addProperty("written", job.written);
            out.addProperty("vanished", job.vanished);
            out.addProperty("journalPending", !job.durable);
            out.addProperty("recoveredFromJournal", job.recovered);
        }
    }

    /**
     * 对账：拿归档方块图逐格比对真实世界，返回缺失 / 被改 / 未加载的坐标。
     *
     * <p>这是「崩溃后确定性补差」的入口：生成器是确定性的，但世界可能回滚到 autosave。
     * 与其让 Agent 凭记忆重建，不如直接 diff(归档, 世界) 并把缺失部分重新排队。
     * {@code repair=true} 时把缺失方块写回队列（走同一套 WAL + 预算），幂等可重复调用。
     */
    private void queryReconcile(ServerPlayer player, BuildMemory m, String payload, JsonObject out) {
        JsonObject args = parseObject(payload);
        int version = Json.integer(args, "version", m.version);
        String regionId = Json.str(args, "regionId", "");
        Bounds filter = null;
        if (!regionId.isBlank()) {
            BuildRegion region = m.region(regionId);
            if (region == null) {
                out.addProperty("error", "区域不存在：" + regionId);
                return;
            }
            filter = region.bounds();
        }
        List<Placement> archive = loadPlacements(m.taskId, version);
        if (archive.isEmpty()) {
            out.addProperty("error", "该版本没有归档方块图，无法对账：v" + version);
            return;
        }
        var level = player == null ? null : player.serverLevel();
        if (level == null) {
            out.addProperty("error", "无法解析玩家所在维度");
            return;
        }
        int match = 0;
        int unloaded = 0;
        List<CommitBlock> missing = new ArrayList<>();
        JsonArray samples = new JsonArray();
        int limit = Math.max(1, Math.min(2000, Json.integer(args, "sampleLimit", 200)));
        for (Placement p : archive) {
            if (filter != null && !filter.contains(p.x, p.y, p.z)) {
                continue;
            }
            BlockPos pos = new BlockPos(p.x, p.y, p.z);
            if (!level.isLoaded(pos)) {
                unloaded++;
                continue;
            }
            String wanted = p.state == null || p.state.isBlank() ? p.block : p.block + "[" + p.state + "]";
            var actual = level.getBlockState(pos);
            String actualId = String.valueOf(net.minecraft.core.registries.BuiltInRegistries.BLOCK
                    .getKey(actual.getBlock()));
            String wantedBase = p.block.contains(":") ? p.block.substring(p.block.indexOf(':') + 1) : p.block;
            if (actualId.equals(wantedBase) || actualId.equals(p.block)) {
                match++;
                continue;
            }
            missing.add(new CommitBlock(p.x, p.y, p.z, wanted));
            if (samples.size() < limit) {
                JsonObject one = new JsonObject();
                one.addProperty("x", p.x);
                one.addProperty("y", p.y);
                one.addProperty("z", p.z);
                one.addProperty("expected", wanted);
                one.addProperty("actual", actual.isAir() ? "minecraft:air" : actualId);
                samples.add(one);
            }
        }
        out.addProperty("version", version);
        out.addProperty("archiveBlocks", archive.size());
        out.addProperty("matched", match);
        out.addProperty("missing", missing.size());
        out.addProperty("unloaded", unloaded);
        out.add("samples", samples);
        boolean repair = Json.bool(args, "repair", false);
        if (repair && !missing.isEmpty()) {
            CommitJob job = commitJobs.get(m.taskId);
            if (job == null) {
                job = new CommitJob(m.taskId, m.dimension);
                job.regionId = regionId.isBlank() ? m.activeRegionId : regionId;
                job.journal = new baocup.builder.memory.BuildJournal(store.journalDir(), m.taskId);
                job.journal.open(m.dimension, job.regionId,
                        filter == null ? null : filter.toArray(), "对账补差 v" + version);
                commitJobs.put(m.taskId, job);
            }
            List<baocup.builder.memory.BuildJournal.Entry> entries = new ArrayList<>();
            for (CommitBlock block : missing) {
                job.pending.put(commitSortKey(block.x(), block.y(), block.z()), block);
                entries.add(new baocup.builder.memory.BuildJournal.Entry(
                        block.x(), block.y(), block.z(), block.fullState()));
            }
            job.journal.batch(entries, true);
            job.total += missing.size();
            job.last = true;
            m.status = "BUILDING";
            m.stage = "对账补差 · v" + version;
            out.addProperty("repairQueued", missing.size());
            log(m.taskId, "提交", "WARN", "对账发现 " + missing.size()
                    + " 格与归档不一致，已重新排队补写（幂等，可重复调用）");
        } else {
            out.addProperty("repairQueued", 0);
        }
        out.addProperty("hint", missing.isEmpty()
                ? "世界与归档一致，无需补差"
                : "传 repair=true 可把缺失方块重新排队写回；未加载区块请先靠近或 load_world");
    }

    /**
     * 回读方块图，客户端重启后用它恢复本地 VoxelWorld。
     *
     * <p>{@code mode} 显式决定数据来源，不再靠「归档为空就偷偷扫世界」的隐式回退：
     * <ul>
     *   <li>{@code archive}（默认）：只读归档版本；</li>
     *   <li>{@code world}：确定性扫描指定区域的真实世界，按列用高度图界定 Y 范围，
     *       并回报未加载列数 —— 大盒不会再静默返回 0；</li>
     *   <li>{@code auto}：归档优先，归档为空再扫世界。</li>
     * </ul>
     * {@code regionId} 写错时直接报错，绝不静默回落到 root。
     */
    private void queryResume(ServerPlayer player, String taskId, String payload, JsonObject out) {
        BuildMemory m = memories.get(taskId);
        if (m == null) {
            out.addProperty("error", "任务记忆不存在：" + taskId);
            return;
        }
        JsonObject args = parseObject(payload);
        String requestedRegion = Json.str(args, "regionId", m.activeRegionId);
        BuildRegion region = m.region(requestedRegion);
        if (region == null) {
            out.addProperty("error", "区域不存在：" + requestedRegion + "（不会回落到 root）");
            return;
        }
        Bounds filter = region.bounds();
        String mode = Json.str(args, "mode", "auto").trim().toLowerCase();
        if (!mode.equals("archive") && !mode.equals("world") && !mode.equals("auto")) {
            out.addProperty("error", "mode 只能是 archive / world / auto");
            return;
        }
        int version = Json.integer(args, "version", m.version);
        List<Placement> matches = new ArrayList<>();
        String source = "archive";
        if (!mode.equals("world")) {
            for (Placement placement : loadPlacements(taskId, version)) {
                if (filter == null || filter.contains(placement.x, placement.y, placement.z)) {
                    matches.add(placement);
                }
            }
        }
        int unloadedColumns = 0;
        int scannedColumns = 0;
        boolean truncated = false;
        if ((mode.equals("world") || (mode.equals("auto") && matches.isEmpty()))
                && filter != null && player != null) {
            source = "world";
            matches.clear();
            var level = player.serverLevel();
            int maxBlocks = Math.max(1024, Math.min(2_000_000,
                    Json.integer(args, "maxBlocks", 400_000)));
            maxBlocks = Math.min(maxBlocks, BuilderConfig.maxLoadedWorldBlocks());
            // 按列扫描：先用高度图把 Y 范围收窄到「地表以下 8 格 ~ 区域顶」，
            // 避免整盒体积遍历；未加载的列单独计数，不再表现为「返回 0」。
            outer:
            for (int x = filter.x1; x <= filter.x2; x++) {
                for (int z = filter.z1; z <= filter.z2; z++) {
                    BlockPos surface = new BlockPos(x, level.getMaxBuildHeight() - 1, z);
                    if (!level.isLoaded(surface)) {
                        unloadedColumns++;
                        continue;
                    }
                    scannedColumns++;
                    int ground = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types
                            .MOTION_BLOCKING_NO_LEAVES, x, z);
                    int from = Math.max(filter.y1, Math.min(filter.y2, ground - 8));
                    for (int y = from; y <= filter.y2; y++) {
                        var state = level.getBlockState(new BlockPos(x, y, z));
                        if (state.isAir()) {
                            continue;
                        }
                        String base = String.valueOf(net.minecraft.core.registries.BuiltInRegistries.BLOCK
                                .getKey(state.getBlock()));
                        matches.add(new Placement(x, y, z, base, ""));
                        if (matches.size() >= maxBlocks) {
                            truncated = true;
                            break outer;
                        }
                    }
                }
            }
        }
        out.addProperty("source", source);
        out.addProperty("scannedColumns", scannedColumns);
        out.addProperty("unloadedColumns", unloadedColumns);
        out.addProperty("truncated", truncated);
        if (source.equals("world") && matches.isEmpty()) {
            out.addProperty("hint", unloadedColumns > 0
                    ? "该区域有 " + unloadedColumns + " 列区块未加载：请先靠近，或用 load_world 加载后再读"
                    : "该区域真实世界没有非空气方块");
        }
        int offset = Math.max(0, Json.integer(args, "offset", 0));
        int limit = Math.max(1, Math.min(8192, Json.integer(args, "limit", 4096)));
        int start = Math.min(offset, matches.size());
        int end = start + Math.min(limit, matches.size() - start);
        JsonArray blocks = new JsonArray();
        for (int i = start; i < end; i++) {
            Placement p = matches.get(i);
            JsonArray one = new JsonArray();
            one.add(p.x);
            one.add(p.y);
            one.add(p.z);
            one.add(p.state == null || p.state.isBlank()
                    ? p.block : p.block + "[" + p.state + "]");
            blocks.add(one);
        }
        out.add("blocks", blocks);
        out.addProperty("version", m.version);
        out.addProperty("count", blocks.size());
        out.addProperty("total", matches.size());
        out.addProperty("offset", start);
        out.addProperty("nextOffset", end);
        out.addProperty("hasMore", end < matches.size());
        out.addProperty("regionId", region == null ? m.activeRegionId : region.id);
        if (filter != null) {
            out.add("bounds", Json.GSON.toJsonTree(filter.toArray()));
        }
    }

    /** 列出有归档方块图的版本，供回滚前选择。 */
    private void queryListVersions(String taskId, JsonObject out) {
        BuildMemory m = memories.get(taskId);
        if (m == null) {
            out.addProperty("error", "任务记忆不存在：" + taskId);
            return;
        }
        JsonArray versions = new JsonArray();
        for (int v = 0; v <= m.version; v++) {
            if (!loadPlacements(taskId, v).isEmpty()) {
                versions.add(v);
            }
        }
        out.add("versions", versions);
        out.addProperty("current", m.version);
    }

    /** 回滚：把指定版本的方块图重新排进写入队列，逐 tick 覆盖回去。 */
    private void queryRevert(String taskId, String payload, JsonObject out) {
        BuildMemory m = memories.get(taskId);
        if (m == null) {
            out.addProperty("error", "任务记忆不存在：" + taskId);
            return;
        }
        JsonObject args = Json.GSON.fromJson(payload, JsonObject.class);
        int target = args == null ? -1 : Json.integer(args, "version", -1);
        if (target < 0) {
            target = Math.max(0, m.version - 1);
        }
        List<Placement> placements = loadPlacements(taskId, target);
        if (placements.isEmpty()) {
            out.addProperty("error", "v" + target + " 没有可用的方块图，无法回滚");
            return;
        }
        CommitJob job = commitJobs.computeIfAbsent(taskId,
                id -> new CommitJob(id, m.dimension));
        for (Placement p : placements) {
            String full = p.state == null || p.state.isBlank()
                    ? p.block : p.block + "[" + p.state + "]";
            job.pending.put(commitSortKey(p.x, p.y, p.z),
                    new CommitBlock(p.x, p.y, p.z, full));
        }
        job.total += placements.size();
        job.last = true;
        job.summary = "回滚到 v" + target;
        m.version++;
        out.addProperty("revertedTo", target);
        out.addProperty("queued", placements.size());
        out.addProperty("note", "方块按 blocksPerTick 排队写入；用 get_build_status 确认是否完成");
    }

    private void finishCommitJob(CommitJob job) {
        BuildMemory m = memories.get(job.taskId);
        if (m == null) {
            return;
        }
        m.dimension = job.dimension;
        // 归档：把本次实际写入的方块并入上一版本完整方块图。外部提交链路此前从不归档，
        // 导致 resume / 物品 UI 局部预览 / 回滚 / 版本列表读到的方块图永远为空。
        List<Placement> merged = mergePlacements(loadPlacements(job.taskId, m.version), job.committed);
        m.version++;
        savePlacements(job.taskId, m.version, merged);
        m.status = "DONE";
        m.stage = "外部 Agent 提交完成";
        m.blocksPlacedTotal += job.written;
        m.linkMode = "external";
        BuildRegion region = m.region(job.regionId);
        if (region != null) {
            region.blocksPlaced += job.written;
            if (!BuildRegion.DONE.equals(region.status)) {
                region.status = BuildRegion.IN_PROGRESS;
            }
            region.touch();
            m.stage = "已提交 · " + region.name;
        }
        if (!job.summary.isBlank()) {
            m.notes = job.summary;
            m.addInstruction("外部 Agent", job.summary);
        }
        saveMemory(m);
        markDirty(job.taskId);
        // 归档方块图与任务记忆都已落盘，才关闭并删除 WAL。
        // 此后即使世界回滚到 autosave，也能用归档 + reconcile 确定性补差。
        if (job.journal != null) {
            job.journal.done(m.version, job.written);
        }
        job.durable = true;
        StringBuilder report = new StringBuilder()
                .append("外部 Agent 建造完成 v").append(m.version).append("：实际写入 ")
                .append(job.written).append(" 格 / 收到 ").append(job.total).append(" 格");
        if (job.failedState > 0) {
            report.append("，状态解析失败 ").append(job.failedState).append(" 格");
            if (!job.sampleRaw.isBlank()) {
                report.append("（示例 ").append(job.sampleRaw).append("）");
            }
        }
        if (job.vanished > 0) {
            report.append("，写入后消失 ").append(job.vanished).append(" 格");
        }
        if (job.forbiddenSkipped > 0) {
            report.append("，禁建区拦截 ").append(job.forbiddenSkipped).append(" 格");
        }
        if (job.outsideRegion > 0) {
            report.append("，区域外拦截 ").append(job.outsideRegion).append(" 格");
        }
        if (!job.pending.isEmpty()) {
            report.append("，仍有 ").append(job.pending.size()).append(" 格未写入");
        }
        report.append("（客户端建模与渲染，0 次模型调用）");
        log(job.taskId, "提交", "INFO", report.toString());
        if (job.written == 0 && job.total > 0) {
            log(job.taskId, "提交", "ERROR",
                    "收到 " + job.total + " 格但一格都没写进世界：检查上面那条日志里的"
                            + "「状态解析失败 / 未写入」与首个方块示例");
        }
        pushState(m, false, null);
    }

    /** 把本次提交的方块并入上一版本方块图：同坐标覆盖，air 表示删除。结果按坐标去重。 */
    private static List<Placement> mergePlacements(List<Placement> previous, List<CommitBlock> committed) {
        Map<Long, Placement> map = new LinkedHashMap<>();
        for (Placement p : previous) {
            if (p == null) {
                continue;
            }
            p.normalize();
            map.put(p.key(), p);
        }
        for (CommitBlock c : committed) {
            String full = c.fullState();
            int bracket = full.indexOf('[');
            String base = bracket > 0 ? full.substring(0, bracket) : full;
            String state = bracket > 0 && full.endsWith("]")
                    ? full.substring(bracket + 1, full.length() - 1) : "";
            Placement p = new Placement(c.x(), c.y(), c.z(), base, state);
            if ("minecraft:air".equals(base)) {
                map.remove(p.key());
            } else {
                map.put(p.key(), p);
            }
        }
        return new ArrayList<>(map.values());
    }

    private static net.minecraft.server.level.ServerLevel resolveAnyLevel(
            MinecraftServer server, String dimension) {
        try {
            var key = net.minecraft.resources.ResourceKey.create(
                    net.minecraft.core.registries.Registries.DIMENSION,
                    net.minecraft.resources.ResourceLocation.parse(dimension));
            var level = server.getLevel(key);
            return level == null ? server.overworld() : level;
        } catch (Exception e) {
            return server.overworld();
        }
    }

    /**
     * 玩家掉线 / 退出：立刻回收其名下所有空间认领，而不是等 300 秒租约到期。
     *
     * <p>实测问题：客户端重启后 agentId 变了，旧认领仍以 ACTIVE 占着空间，
     * QA 的新认领只能排在一个已经死掉的 Agent 后面。这里按任务归属即时释放并晋升排队者。
     * 未完成提交不受影响 —— WAL 已经落盘，重启后会自动补写。
     */
    public void onPlayerLogout(Player player) {
        if (server == null || player == null) {
            return;
        }
        String uuid = player.getUUID().toString();
        long now = System.currentTimeMillis();
        List<BuildClaim> mine = new ArrayList<>();
        for (BuildClaim claim : claims.all()) {
            BuildMemory m = memories.get(claim.taskId);
            if (m != null && uuid.equals(m.ownerUuid)) {
                mine.add(claim);
            }
        }
        for (BuildClaim claim : mine) {
            List<BuildClaim> promoted = new ArrayList<>();
            claims.release(claim.id, claim.taskId, "owner_offline", now, promoted);
            log(claim.taskId, "认领", "WARN", "玩家离线，认领 " + claim.id
                    + " 已即时释放（不必等租约到期）；未完成提交由 WAL 在重启后补写");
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
        tickClientCommits(currentServer);
        // 每秒巡检一次租约：崩掉/退出的 Agent 到期自动让出空间，排队者立刻顶上
        if (tickCounter % 20 == 0 && claims.size() > 0) {
            long now = System.currentTimeMillis();
            for (BuildClaim expired : claims.expire(now)) {
                if (memories.containsKey(expired.taskId)) {
                    log(expired.taskId, "认领", "WARN", "Agent " + expired.agentId + " 租约到期，认领 "
                            + expired.id + " 已自动释放，空间让给排队者");
                    markDirty(expired.taskId);
                }
            }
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
                if (m.dirty) {
                    saveMemory(m);
                }
                updateItemPointer(m);
            }
        }
    }

}
