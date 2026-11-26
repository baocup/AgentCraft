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
        BuilderMod.LOGGER.info("[建造] 记忆已从 {} 恢复，共 {} 个建造任务",
                m.store.root(), m.memories.size());
        selfCheck();
        // 外部 Agent 的 MCP 接口已下沉到客户端（ClientBuildHost）：每个客户端独立端口，
        // 几何编译 / VoxelWorld / 拍照渲染都在本地，服务端只负责接收方块提交。
        BuilderMod.LOGGER.info("[建造] 外部 Agent 接口在客户端开放，服务端只接收 C2SCommit 方块提交");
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
        // Agent 自建任务不继承玩家手杖选区：空间必须由 claim_bounds 显式认领，
        // 否则多个 Agent 会一上来就共用玩家那块选区，认领隔离形同虚设。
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
                case "update_region" -> applyUpdateRegion(sp, m, data, null);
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

    private void applyUpdateRegion(ServerPlayer player, BuildMemory m, String data, JsonObject out) {
        JsonObject args = parseObject(data);
        String id = Json.str(args, "id", m.activeRegionId);
        BuildRegion region = m.region(id);
        if (region == null) {
            regionError(m, out, "区域不存在：" + id);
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
        CommitJob job = commitJobs.get(taskId);
        if (job == null) {
            job = new CommitJob(taskId, m.dimension == null || m.dimension.isBlank()
                    ? payload.dimension() : m.dimension);
            job.regionId = region.id;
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
        int received = 0;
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
                    job.pending.put(commitSortKey(x, y, z), new CommitBlock(x, y, z, state));
                    received++;
                } catch (Exception ignored) {
                    // 跳过坏条目
                }
            }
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
            if (job.last && job.pending.isEmpty()) {
                verifyPlacements(job, level);
                finishCommitJob(job);
                iterator.remove();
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
            PacketDistributor.sendToPlayer(sp,
                    new ModPackets.S2CQueryResult(requestId, Json.GSON.toJson(out)));
            return;
        }
        m.ensureRegions();
        try {
            switch (payload.query()) {
                case "read_world" -> queryReadWorld(sp, m, payload.payload(), out);
                case "survey_terrain" -> querySurveyTerrain(sp, m, payload.payload(), out);
                case "get_build_status" -> queryBuildStatus(taskId, out);
                case "resume" -> queryResume(sp, taskId, payload.payload(), out);
                case "list_versions" -> queryListVersions(taskId, out);
                case "revert" -> queryRevert(taskId, payload.payload(), out);
                case "list_regions" -> {
                    out.add("regions", Json.GSON.toJsonTree(m.safeRegions()));
                    out.addProperty("total", m.safeRegions().size());
                    out.addProperty("activeRegionId", m.activeRegionId);
                }
                case "create_region" -> applyCreateRegion(sp, m, payload.payload(), out);
                case "update_region" -> applyUpdateRegion(sp, m, payload.payload(), out);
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
        PacketDistributor.sendToPlayer(sp,
                new ModPackets.S2CQueryResult(requestId, Json.GSON.toJson(out)));
    }

    // ------------------------------------------------------------------
    // 多 Agent：选区认领 / 排队 / 租约
    // ------------------------------------------------------------------

    /**
     * 认领一块建造空间并设为本任务根建造区。空间被占时可 wait=true 排队；
     * 排队期间不能提交方块，先到先得晋升为 ACTIVE 后才可写入世界。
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
        // 认领成功（含排队）才改根区：排队者先拿到几何范围，晋升后即可建模
        m.resetRegions(bounds);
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
        out.add("conflicts", claimsJson(outcome.conflicts, now));
        if (outcome.queued) {
            out.addProperty("hint", "空间被占用，已排队第 " + position + " 位；排队期间不能 submit_build。"
                    + "继续 renew_claim 续租并轮询 state，变 ACTIVE 后即可建模");
        } else {
            out.addProperty("hint", "已认领并设为根建造区；每 " + Math.max(15, ttl / 2000)
                    + " 秒内 renew_claim 续租一次，建完 release_claim 把空间让给排队者");
        }
        log(m.taskId, "认领", "INFO", "Agent " + agentId + " 认领 " + bounds.display()
                + "（" + claim.state + (outcome.queued ? "，排队第 " + position + " 位" : "") + "）");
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
        out.addProperty("done", "DONE".equals(m.status) && pending == 0);
        if (job != null) {
            out.addProperty("received", job.total);
            out.addProperty("written", job.written);
            out.addProperty("vanished", job.vanished);
        }
    }

    /** 回读归档版本，客户端重启后用它恢复本地 VoxelWorld。 */
    private void queryResume(ServerPlayer player, String taskId, String payload, JsonObject out) {
        BuildMemory m = memories.get(taskId);
        if (m == null) {
            out.addProperty("error", "任务记忆不存在：" + taskId);
            return;
        }
        JsonObject args = parseObject(payload);
        BuildRegion region = m.region(Json.str(args, "regionId", m.activeRegionId));
        Bounds filter = region == null ? m.activeRegion().bounds() : region.bounds();
        List<Placement> placements = loadPlacements(taskId, m.version);
        List<Placement> matches = new ArrayList<>();
        for (Placement placement : placements) {
            if (filter != null && filter.contains(placement.x, placement.y, placement.z)) {
                matches.add(placement);
            }
        }
        // 归档为空时（例如修复前已建造、或方块直接写进世界但未归档）回退扫描真实世界，
        // 让局部预览 / resume 对"已经造好的区域"依然可用。仅扫描已加载区块、限定体积避免卡顿。
        if (matches.isEmpty() && filter != null && player != null) {
            long volume = filter.volume();
            if (volume > 0 && volume <= 2_000_000L) {
                var level = player.serverLevel();
                for (int x = filter.x1; x <= filter.x2; x++) {
                    for (int z = filter.z1; z <= filter.z2; z++) {
                        for (int y = filter.y1; y <= filter.y2; y++) {
                            BlockPos pos = new BlockPos(x, y, z);
                            if (!level.isLoaded(pos)) {
                                continue;
                            }
                            var state = level.getBlockState(pos);
                            if (state.isAir()) {
                                continue;
                            }
                            String base = String.valueOf(net.minecraft.core.registries.BuiltInRegistries.BLOCK
                                    .getKey(state.getBlock()));
                            matches.add(new Placement(x, y, z, base, ""));
                        }
                    }
                }
            }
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
