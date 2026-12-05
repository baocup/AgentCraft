# AgentCraft（NeoForge 1.21.1）

给一句话 + 一个坐标范围，在游戏里自动建造 3D 建筑。**外部 Agent（Skill + MCP）**。外部链路的技能既可直接导入 `skills/`，也已打包成 DeepSeek Harness 插件（`Agent-plugins/`，见下文「Agent 插件」）。

## 测试指令

**建造一个完整的以公园为中心的城镇，公园里面要有一颗巨大的樱花树，以及其他设施，城镇里要有多个写字楼，街道，商业街等等，地面为 y -61
坐标范围：x -100~99 / z -100~99 / y -64~96**

效果图（Qwen4-Max）：
外部Agent Skill建造
<p>
  <img src="docs/images/town-overview.png" width="49%" alt="以公园为中心的城镇 · 总览">
  <img src="docs/images/sakura-tree.png" width="49%" alt="樱花树下方的街道视角">
</p>

## 物品

| 物品 | 用途 |
| --- | --- |
| 外部建造手杖 `external_build_wand` | 选坐标 + 让本地 MCP 读到任务 id；模组本身不调用任何模型 |

## 用法

### 外部 Agent（MCP）

1. 手持**外部建造手杖**。右键开 GUI 点「选根区」武装，再左键两点选好范围——第二点落下自动退出选点；**保持手持**。也可以不选点，直接让 Agent 调 `request_bounds` 自主设界。
2. 在本地 Agent（Codex / Claude Code / Cursor / WorkBuddy / DeepSeekHarness）里导入 `skills/minecraft-builder/`，连 `http://127.0.0.1:8765/mcp`（DeepSeek Harness 也可改装打包好的插件，见下文「Agent 插件」）：

   ```json
   {"mcpServers":{"minecraft-builder":{"type":"http","url":"http://127.0.0.1:8765/mcp"}}}
   ```

3. Agent 调 `get_context` 确认选区后即可开始单体建造；平坦场地可省略 `survey_terrain`，要贴坡、跨水或避让既有建筑时再勘测。常见构件用 `build_component`，自由造型用 `draw_shape`，细节用 `place_blocks`；需要检查外观时 `capture`，完成后 `submit_build`。
4. 右键手杖，在「Agent 输出」页可看外部 Agent 的动作日志。

工具清单、坐标规则、形状表达式都在 `skills/minecraft-builder/SKILL.md`，参数 schema 由 MCP 的 `tools/list` 实时返回。

单 Agent 手持手杖时省略 `agentId` 即可直接建造，无需注册或认领区域。只有任务隔离或多 Agent 并行时才调用 `agent_register`；多 Agent 必须先认领互不重叠的区域。

### 多 Agent 同时建造

同一个 MCP 端点可接**任意多个** Agent，不设上限，不需要玩家拿多根手杖：

1. 每个 Agent 调 `agent_register` 取得 `agentId` 与专属任务，此后每个工具调用都带上它。
2. `claim_bounds` 认领一块空间（被占传 `wait=true` 排队）。同维度内 ACTIVE 认领的包围盒互不相交，保证两个 Agent 不会写同一格。
3. 各自 `survey_terrain` → 建模 → `validate_build` → `submit_build`，全程并行；期间每 30~60 秒 `agent_heartbeat` 续租。
4. 建完 `release_claim` 让出空间，排队者自动晋升；`agent_leave` 注销。

每个 Agent 独占一个任务，因此各有独立的局部体素世界、区域树、聚焦区与提交队列。服务端每 tick 的写入总预算（`globalBlocksPerTick`，默认 4096）在所有队列间均分，Agent 越多每份越小但人人有份，不会饿死也不会写爆服务端。认领带租约（`claimLeaseSeconds`，默认 300 秒），到期自动回收，崩掉的 Agent 不会永久霸占选区。详见 SKILL 的「多 Agent 并行建造」。

## Agent 插件（Agent-plugins）

除了手动导入 `skills/`，外部链路技能还打包成了一个 **DeepSeek Harness（DSH）插件 bundle**，位于 `Agent-plugins/minecraft-builder/`。装一行插件就同时拿到「技能说明 + 客户端 MCP 连接」，不必再分别配技能目录和 MCP server。

- **它做了什么**：`index.js` 从随包的 `skills/minecraft-builder/SKILL.md` 注册技能（名称 / 描述 / 触发时机取自 frontmatter，与游戏项目里的技能保持一致），并把客户端本地 MCP（`http://127.0.0.1:8765/mcp`，Streamable HTTP）贡献给 Harness 的 MCP 管理器。工具随之暴露为 `mcp__minecraft_builder__<tool>`（共 32 个建造工具）。
- **安装**：Web GUI **Plugins > Add plugin** 选择本地目录（填 `Agent-plugins/minecraft-builder/` 的绝对路径）；插件管理器工具也可用绝对路径安装。列表里显示为 **Minecraft builder**，可按 profile 启用 / 禁用。
- **连接自愈**：MCP 管理器负责重连——游戏没开时保留技能并持续重试，游戏重启无需重启 Harness。
- **可选配置**（插件行 `config`，均可省略）：`url`（默认 `http://127.0.0.1:8765/mcp`）、`serverName`（默认 `minecraft_builder`，决定工具命名空间）、`token`（游戏配了 `mcpToken` 时作为 `Authorization: Bearer`）、`headers`、`startupTimeoutMs`（默认 15000）、`toolCallTimeoutMs`（默认 120000）。未显式配置时读环境变量 `MINECRAFT_MCP_URL` / `MINECRAFT_MCP_TOKEN`；token 也可写成 `${credential:MINECRAFT_MCP_TOKEN}` 交给凭据管理器解析。
- **前提**：客户端 `mcpEnabled = true` 且日志出现监听提示；玩家手持外部建造手杖；多开客户端各配不同 `mcpPort`，一行插件驱动一个实例。
- 详细说明见插件自带 [`Agent-plugins/minecraft-builder/README.md`](Agent-plugins/minecraft-builder/README.md)。

> 其它 Agent（Codex / Claude Code / Cursor / WorkBuddy）仍按上一节手动导入 `skills/` + 配置 MCP；插件目前面向 DeepSeek Harness。

## 运行逻辑

- **接口在客户端**：MCP 服务、几何编译、`VoxelWorld`、拍照渲染全部跑在玩家客户端；建模完成后只把最终方块分批发给服务端写世界。所以多玩家 / 多 Agent 并行不会互相覆盖，服务端也不做离屏渲染。
- **模组不内置模型**：没有 API Key、模型名、提示词与思考参数；造型决策完全由外部 Agent 负责，本地只把几何编译成体素、做空间仲裁并写进世界。
- 每个 Agent 按任务 id 隔离，各有独立的局部体素世界与提交队列；同一块空间由认领板保证只有一个 ACTIVE 认领。
- 坐标范围有三种确定方式：玩家在 GUI 武装后左键两点（默认不选点，第二点落下自动退出）、玩家在 GUI 里手动输入坐标、或外部 Agent 调用 `request_bounds` 自主设定（会写回手杖并立即生效）。写入仍受 `bounds` 约束，超出会被逐条拒绝。
- 形状没有白名单：`draw_shape` 的 `where` 是任意数学谓词（`x y z`、`cx cy cz`、`rx ry rz` 等变量，`abs/sin/clamp/lerp` 等函数），`&& || !` 即任意并集 / 交集 / 差集。

## 构建

需要 JDK 21。

```bash
./gradlew build          # 产物在 build/libs/
./gradlew runClient      # 本地开发，游戏目录在 run/（已被 git 忽略）
```

## 配置

`run/config/agentcraft-common.toml`，最常改的几项：

```toml
[build]
blocksPerTick   = 512     # 单个提交队列每 tick 写入世界的格数
echoToChat      = false   # 是否把过程输出同步到聊天栏
savePlacements  = true    # 保存每版完整方块图，用于差量对比与回滚

[agent]                   # 外部 Agent 单次工具调用的本地限额
agentMaxCellsPerCall  = 200000   # draw_shape 最多枚举多少候选体素
agentMaxBlocksPerCall = 60000    # 单次调用最多写入多少格
agentMaxReadBlocks    = 20000    # read_state 单次最多返回多少体素

[visual]                  # 离屏拍照：PNG 落盘给外部 Agent 自行查看
visualWidth   = 1024      # 照片分辨率
visualHeight  = 640
visualViews   = 8         # view=all 的环绕机位数
visionMaxImages = 8       # 单次 capture 的机位上限

[mcp]
mcpEnabled = true
mcpHost    = "127.0.0.1"
mcpPort    = 8765       # 同机多开客户端时每个实例要改不同端口
mcpToken   = ""         # 填了则客户端需带 Authorization: Bearer <token>
claimLeaseSeconds   = 300    # 认领租约，到期自动释放空间
globalBlocksPerTick = 4096   # 全服每 tick 写入总预算，在各队列间公平轮转
```

其余字段与含义见配置文件里的注释。

## 常见问题

- **外部 Agent 连不上**：确认客户端日志有 `[建造] 本地 MCP 已监听 http://127.0.0.1:8765/mcp`。端口被占用会打 WARN，改 `mcpPort`。
- **`get_context` 返回 `held=false`**：玩家没拿外部建造手杖，或还没选好坐标。
- **`submit_build` 超时**：单个 MCP 调用最长等待由 `mcpToolTimeoutSeconds`（默认 120 秒）决定；批次太大时调高它，或让 Agent 分多次提交。
- **写入很慢**：调 `blocksPerTick`；多 Agent 同时施工时总速率还受 `globalBlocksPerTick` 限制。
- **认领被释放**：Agent 超过 `claimLeaseSeconds` 没有 `renew_claim` 续租，空间会让给排队者。
- 不需要任何 API Key：模组不内置模型，模型能力由你接入的外部 Agent 提供。

## 协议与文件

- 网络载荷：`C2SAction`（GUI 动作）、`C2SCommit`（客户端提交方块）、`S2CState`（状态快照）。
- 任务记忆：`run/config/agentcraft/memory/`（`tasks/*.json` 任务、`blocks/*.gz` 每版方块图、`selections.json` 选区）。
- 照片：客户端 `gameDirectory/agentcraft-captures/<taskId>/`。

## 免责

模型输出不可控，可能出现造型不符预期、坐标浪费，或在自动修正时改动周围方块的情况。建议：

- 在**独立的创造模式存档**里试用，重要建筑先备份 `run/config/agentcraft/memory/`；
- 外部 Agent 链路的选区完全由玩家手杖决定，只授予你信任的范围。

## 许可

[MIT](LICENSE)。

- 本项目不包含 Minecraft / NeoForge 的代码或素材，二者的使用遵循各自条款；
- 建造照片由本地软件渲染生成，只使用方块调色板，不使用 Mojang 贴图资源。
