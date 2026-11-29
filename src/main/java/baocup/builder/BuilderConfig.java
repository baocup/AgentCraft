package baocup.builder;

import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * 建造执行速率、工具限额、离屏拍照与 MCP 接入的可调参数。
 *
 * 本模组不内置模型，因此没有任何 API Key / 模型名 / 思考参数配置：
 * 造型决策由外部 Agent 经 MCP 完成，这里只约束本地执行与落盘。
 */
public final class BuilderConfig {
    private static final ModConfigSpec.Builder B = new ModConfigSpec.Builder();

    public static final ModConfigSpec.IntValue BLOCKS_PER_TICK;
    public static final ModConfigSpec.BooleanValue ECHO_TO_CHAT;
    public static final ModConfigSpec.BooleanValue SAVE_PLACEMENTS;

    /** 外部 Agent 单次工具调用的本地限额，防止一次请求卡服。 */
    public static final ModConfigSpec.IntValue AGENT_MAX_CELLS_PER_CALL;
    public static final ModConfigSpec.IntValue AGENT_MAX_BLOCKS_PER_CALL;
    public static final ModConfigSpec.IntValue AGENT_MAX_READ_BLOCKS;

    /** 离屏拍照：独立虚拟相机渲染 PNG 落盘，由外部 Agent 自行打开核对。 */
    public static final ModConfigSpec.IntValue VISUAL_WIDTH;
    public static final ModConfigSpec.IntValue VISUAL_HEIGHT;
    public static final ModConfigSpec.IntValue VISUAL_VIEWS;
    public static final ModConfigSpec.IntValue VISION_MAX_IMAGES;
    public static final ModConfigSpec.IntValue VISION_INSPECTION_IMAGES;

    /** MCP：外部 Agent 通过 tool calling 直连建造，不读文件、不调用模型 API。 */
    public static final ModConfigSpec.BooleanValue MCP_ENABLED;
    public static final ModConfigSpec.ConfigValue<String> MCP_HOST;
    public static final ModConfigSpec.IntValue MCP_PORT;
    public static final ModConfigSpec.ConfigValue<String> MCP_TOKEN;
    public static final ModConfigSpec.IntValue MCP_TOOL_TIMEOUT_SECONDS;
    /** 多 Agent：认领租约秒数，Agent 需周期性 renew_claim 续租，到期自动释放空间。 */
    public static final ModConfigSpec.IntValue CLAIM_LEASE_SECONDS;
    /** 多 Agent：全服每 tick 写入方块总预算，在各 Agent 提交队列间公平轮转。 */
    public static final ModConfigSpec.IntValue GLOBAL_BLOCKS_PER_TICK;

    /**
     * 准入与背压：宁可慢，不可崩、不可丢。
     * 实测 5 路 Agent 各持 20 万–100 万格本地世界 + 一次载入 150 万格 + 每 tick 4096 格写入，
     * 直接 Can't keep up! 141 ticks behind 后崩溃。这里在入口就限制体量，而不是等崩。
     */
    public static final ModConfigSpec.IntValue MAX_CONCURRENT_AGENTS;
    /** 多 Agent（≥2 个注册 Agent）时强制划分子区域：禁止直接在根区建模，必须先 create_region + focus_region。 */
    public static final ModConfigSpec.BooleanValue REQUIRE_SUBREGIONS_MULTIAGENT;
    public static final ModConfigSpec.IntValue MAX_LOCAL_VOXELS_PER_AGENT;
    public static final ModConfigSpec.IntValue MAX_LOADED_WORLD_BLOCKS;
    public static final ModConfigSpec.IntValue MAX_PENDING_SUBMIT_BLOCKS;
    public static final ModConfigSpec.IntValue WRITE_BUDGET_MS;

    public static final ModConfigSpec SPEC;

    static {
        B.comment("建造执行与限制").push("build");
        BLOCKS_PER_TICK = B.comment("单个提交队列每 tick 写入多少格方块")
                .defineInRange("blocksPerTick", 512, 16, 8192);
        ECHO_TO_CHAT = B.comment("把建造过程输出同步发到玩家聊天栏")
                .define("echoToChat", false);
        SAVE_PLACEMENTS = B.comment("保存每个版本的完整方块图（gzip），用于修改时做差量对比与回滚")
                .define("savePlacements", true);
        B.pop();

        B.comment("外部 Agent 工具调用的本地限额：本地只编译并执行体素，不做造型决策").push("agent");
        AGENT_MAX_CELLS_PER_CALL = B.comment("单次 draw_shape 最多枚举多少个候选体素，防止卡服")
                .defineInRange("agentMaxCellsPerCall", 200000, 1000, 2000000);
        AGENT_MAX_BLOCKS_PER_CALL = B.comment("单次工具调用最多写入多少格方块")
                .defineInRange("agentMaxBlocksPerCall", 60000, 100, 500000);
        AGENT_MAX_READ_BLOCKS = B.comment("read_state 单次最多返回多少个体素（超出会返回分层摘要）")
                .defineInRange("agentMaxReadBlocks", 20000, 100, 200000);
        B.pop();

        B.comment("离屏拍照：独立虚拟相机渲染 PNG 落盘，MCP 回执给绝对路径，不发送给任何模型").push("visual");
        VISUAL_WIDTH = B.comment("每张照片宽度（像素）。高清才能看清门窗、砖缝、栏杆等建筑细节")
                .defineInRange("visualWidth", 1024, 64, 2048);
        VISUAL_HEIGHT = B.comment("每张照片高度（像素）。建议与宽度保持 16:10")
                .defineInRange("visualHeight", 640, 64, 2048);
        VISUAL_VIEWS = B.comment("view=all 时建筑周围的环绕相机数量（另加俯视与人眼高度各 1 台）")
                .defineInRange("visualViews", 8, 4, 16);
        VISION_MAX_IMAGES = B.comment("单次 capture 最多渲染几台机位，避免一次写盘过多高清图")
                .defineInRange("visionMaxImages", 8, 1, 16);
        VISION_INSPECTION_IMAGES = B.comment("view=around 时默认拍几张（环绕主视角 + 俯视 + 人眼高度优先）")
                .defineInRange("visionInspectionImages", 3, 1, 8);
        B.pop();

        B.comment("MCP：外部 Agent 通过 tool calling 直连建造，不轮询文件、不调用模型 API").push("mcp");
        MCP_ENABLED = B.comment("启用游戏内 MCP 服务端（streamable HTTP，端点 /mcp）")
                .define("mcpEnabled", true);
        MCP_HOST = B.comment("监听地址；建议保持 127.0.0.1，只对本机 Agent 开放")
                .define("mcpHost", "127.0.0.1");
        MCP_PORT = B.comment("监听端口，外部 Agent 连 http://<host>:<port>/mcp")
                .defineInRange("mcpPort", 8765, 1024, 65535);
        MCP_TOKEN = B.comment("访问 token；留空不校验（仅本机可用），填了则客户端需带 Authorization: Bearer <token>")
                .define("mcpToken", "");
        MCP_TOOL_TIMEOUT_SECONDS = B.comment("单个 MCP 工具调用最长等待秒数（submit_build 要等世界写完）")
                .defineInRange("mcpToolTimeoutSeconds", 120, 10, 1800);
        CLAIM_LEASE_SECONDS = B.comment("多 Agent 选区认领的租约秒数；Agent 要在此期限内 renew_claim 续租，"
                        + "到期未续租则认领自动释放、空间让给排队者（防止崩掉的 Agent 永久霸占选区）")
                .defineInRange("claimLeaseSeconds", 300, 30, 86400);
        GLOBAL_BLOCKS_PER_TICK = B.comment("多 Agent 全服每 tick 写入方块的总预算，在所有提交队列间公平轮转；"
                        + "单 Agent 时仍按 blocksPerTick 写入，Agent 越多越要防止写爆服务端")
                .defineInRange("globalBlocksPerTick", 4096, 16, 65536);
        B.pop();

        B.comment("准入与背压：宁可慢，不可崩、不可丢。超限在入口就拒绝并给出可执行建议").push("limits");
        MAX_CONCURRENT_AGENTS = B.comment("同时在线的外部 Agent 上限；超过则 agent_register 直接拒绝，"
                        + "而不是让 5 路各持百万格本地世界把客户端压崩")
                .defineInRange("maxConcurrentAgents", 3, 1, 16);
        REQUIRE_SUBREGIONS_MULTIAGENT = B.comment("多 Agent（≥2 个注册 Agent）并行建造时强制划分子区域："
                        + "禁止直接在根区 place_blocks / draw_shape / build_component / replay_intents，"
                        + "必须先 create_region 划出互不重叠的子区并 focus_region 聚焦；根区只作工程总范围。"
                        + "单次调用传 force=true 可临时绕过（不推荐）。单 Agent / 魔杖路径不受影响")
                .define("requireSubregionsMultiAgent", true);
        MAX_LOCAL_VOXELS_PER_AGENT = B.comment("单个 Agent 本地 VoxelWorld 的体素上限；"
                        + "达到后拒绝继续写入，提示先 submit 落盘再清空局部世界")
                .defineInRange("maxLocalVoxelsPerAgent", 300000, 10000, 4000000);
        MAX_LOADED_WORLD_BLOCKS = B.comment("load_world / read_world / resume(mode=world) 单次载入真实世界的方块上限")
                .defineInRange("maxLoadedWorldBlocks", 400000, 10000, 4000000);
        MAX_PENDING_SUBMIT_BLOCKS = B.comment("单个任务待写入队列的背压阈值；超过则 submit_build 返回 throttle=true "
                        + "与 retryAfterMs，让 Agent 减速而不是无限堆积")
                .defineInRange("maxPendingSubmitBlocks", 200000, 1000, 4000000);
        WRITE_BUDGET_MS = B.comment("服务端每 tick 用于写方块的时间预算（毫秒）；超出立即停写，"
                        + "下一 tick 继续，避免 Can't keep up 累积到崩溃")
                .defineInRange("writeBudgetMs", 20, 2, 200);
        B.pop();

        SPEC = B.build();
    }

    private BuilderConfig() {
    }

    public static boolean mcpEnabled() {
        return MCP_ENABLED.getAsBoolean();
    }

    public static String mcpHost() {
        String value = MCP_HOST.get();
        return value == null || value.isBlank() ? "127.0.0.1" : value.trim();
    }

    public static int mcpPort() {
        return MCP_PORT.getAsInt();
    }

    public static String mcpToken() {
        String value = MCP_TOKEN.get();
        return value == null ? "" : value.trim();
    }

    public static int mcpToolTimeoutSeconds() {
        return MCP_TOOL_TIMEOUT_SECONDS.getAsInt();
    }

    public static int claimLeaseSeconds() {
        return CLAIM_LEASE_SECONDS.getAsInt();
    }

    public static int globalBlocksPerTick() {
        return GLOBAL_BLOCKS_PER_TICK.getAsInt();
    }

    public static int agentMaxCellsPerCall() {
        return AGENT_MAX_CELLS_PER_CALL.getAsInt();
    }

    public static int agentMaxBlocksPerCall() {
        return AGENT_MAX_BLOCKS_PER_CALL.getAsInt();
    }

    public static int agentMaxReadBlocks() {
        return AGENT_MAX_READ_BLOCKS.getAsInt();
    }

    /** 单次 capture 的机位上限。 */
    public static int visionMaxImages() {
        return VISION_MAX_IMAGES.getAsInt();
    }

    /** view=around 的默认机位数。 */
    public static int visionInspectionImages() {
        return VISION_INSPECTION_IMAGES.getAsInt();
    }

    public static int maxConcurrentAgents() {
        return MAX_CONCURRENT_AGENTS.getAsInt();
    }

    public static boolean requireSubregionsMultiAgent() {
        return REQUIRE_SUBREGIONS_MULTIAGENT.getAsBoolean();
    }

    public static int maxLocalVoxelsPerAgent() {
        return MAX_LOCAL_VOXELS_PER_AGENT.getAsInt();
    }

    public static int maxLoadedWorldBlocks() {
        return MAX_LOADED_WORLD_BLOCKS.getAsInt();
    }

    public static int maxPendingSubmitBlocks() {
        return MAX_PENDING_SUBMIT_BLOCKS.getAsInt();
    }

    public static int writeBudgetMs() {
        return WRITE_BUDGET_MS.getAsInt();
    }
}
