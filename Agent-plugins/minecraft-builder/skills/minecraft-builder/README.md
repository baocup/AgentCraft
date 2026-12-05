# Minecraft Builder 技能（MCP，0 次模型调用）

给本地 Agent 用的完整说明在 [`SKILL.md`](SKILL.md)。这里只讲怎么连、怎么确认它在工作。

## 它是什么

游戏内置了一个 **MCP（Model Context Protocol）服务端**，跑在**玩家客户端**上。任意支持 MCP 的本地 Agent（WorkBuddy / DeepSeekHarness / Codex / Claude Code / Cursor）连上 `http://127.0.0.1:8765/mcp`，就能通过 `tools/call` 直接读状态、建模、拍照、提交。

**整条链路不调用任何 LLM API**：没有 API Key、没有 token 费用、没有模型超时。决策与几何全部由外部 Agent 输出，客户端只做几何编译、坐标校验、离屏渲染，最后把方块通过 `C2SCommit` 分批提交给服务端写入世界。

游戏里只有一个建造物品：**外部建造手杖**（`external_build_wand`）。GUI 武装后左键选坐标（默认不选点）、右键只看外部动作日志。模组本身不内置模型，因此没有任何游戏内 token 消耗。

## 快速开始

1. 启动游戏（单人世界或多人服务器均可），手持**外部建造手杖**：右键开 GUI 点「选根区」武装，再左键两点选好**总根区**（第二点落下自动退出选点），并**一直保持手持**。总根区玩家专属：多 Agent 注册时继承它（只读），再各自 `claim_bounds` 认领一级子区施工。单 Agent 不必注册或认领；不带 `agentId` 就能在当前手杖任务内建造，也可先调用 `request_bounds` 设界。
2. 确认客户端日志有 `[建造] 本地 MCP 已监听 http://127.0.0.1:8765/mcp`。
3. 在 Agent 里配置 MCP server：

   ```json
   {"mcpServers":{"minecraft-builder":{"type":"http","url":"http://127.0.0.1:8765/mcp"}}}
   ```

4. 让 Agent 调 `get_context` 确认 `bounds`。平坦场地上的单体可直接建模；贴坡、跨水或需避让既有建筑时再调 `survey_terrain`。
5. 常见结构用 `build_component`，自由造型用 `draw_shape`，细节用 `place_blocks`；需要检查外观时调用 `capture`，按回执迭代修正。
6. 最后 `submit_build`，服务端按 `blocksPerTick` 分批写入并归档新版本。

## 目录

| 路径 | 内容 |
| --- | --- |
| `SKILL.md` | 给外部 Agent 的完整技能说明（连接方式、根区/细分区/禁建区、铁律、工具、形状表达式、拍照局限） |
| `examples/01_handshake.json` | MCP 握手与 `tools/list` 的请求示例 |
| `examples/02_build_house.json` | 一轮完整建造的批量 `tools/call` 示例（单人链路） |
| `examples/03_multi_agent_partition.json` | 多 Agent 分区施工 + 主 Agent `review_build` 验收的批量 `tools/call` 示例 |
| `README.md` | 本文件 |

参数 schema 不在本地文件里：`tools/list` 返回的就是权威定义，与代码里的 `AgentTools` + `ClientBuildHost` 同步。

## 工具一览

共 40 个，按用途分组：

- **多 Agent / 认领**：`agent_register`、`agent_heartbeat`、`agent_leave`、`list_agents`、`claim_bounds`、`renew_claim`、`release_claim`、`list_claims`
- **入口 / 范围**：`get_context`、`request_bounds`
- **区域 / 禁建区**：`list_regions`、`create_region`、`update_region`、`focus_region`、`delete_region`、`list_forbidden_zones`、`create_forbidden`、`delete_forbidden`
- **地形 / 状态**：`survey_terrain`、`ground_columns`、`load_world`、`read_world`、`read_state`、`get_build_status`
- **建模**：`list_materials`、`place_blocks`、`draw_shape`、`remove_blocks`、`build_component`
- **校验 / 预览 / 验收**：`validate_build`、`capture`、`review_build`
- **版本 / 提交 / 恢复**：`resume`、`list_versions`、`revert`、`submit_build`、`submit_admission`、`replay_intents`、`clear_local`、`reconcile`

**没有任何工具接受 `taskId`**：多 Agent 并行时每个调用带 `agent_register` 返回的 `agentId`，路由到该 Agent 独占的任务；不带 `agentId` 则作用在"玩家当前手持的那根手杖"上（单人旧链路，行为不变）。早期服务端版的那套工具已全部移除，现在是上面这 40 个。

新增工具要点：

- `build_component`：语义构件（墙 / 屋顶 / 楼梯 / 台地 / 塔 / 拱 / 房间 / 地板），构造即正确、自动贴地闭合，记入参数化意图日志。
- `replay_intents` / `reconcile` / `clear_local`：崩溃安全三件套——幂等重放意图日志确定性重建、对账本地与服务端差异、清空本地会话与提交基线（不动世界）。
- `ground_columns` / `load_world`：1 格分辨率逐列地形（groundY / surface / water / tree + 土方估算）、强制加载指定区块供 resume / read_world / capture(world) 读到未加载地形。
- `submit_admission`：提交前预检背压闸门（allowed / pendingBlocks / capacity / retryAfterMs）。
- `review_build`：**主 Agent 验收**——跨区检查邻区衔接 / 错位 / 建造质量，返回 regions / seams（可修坐标）/ pass / advice。
- `capture(mode=world)`：合并真实地形渲染周边环境；`remove_blocks(scope=world)`：直接清除真实世界方块（含自然地形）。

### 多 Agent 并行：认领、排队、公平写入

同一个 MCP 端点可同时服务任意多个 Agent，**数量不设上限**。`agent_register` 给每个 Agent 一个专属 taskId，于是各有独立的局部体素世界、区域树、聚焦区、提交队列与截图目录，互不踩踏。

- **总根区玩家专属**：玩家手杖选定总根区，Agent 注册新任务时继承（只读），不能改根区。`claim_bounds` 在总根区下认领空间并**自动建一级子区（L1）聚焦**（根区不变）；可再 `create_region` 建二级子区，**最多嵌套 2 层**。同维度内 ACTIVE 认领的包围盒**互不相交**，这是"两个 Agent 不会写同一格"的硬保证；提交前还会再校验一次重叠。
- **排队**：空间被占时传 `wait=true` 进入 WAITING，按**先到先得**晋升；排队期间 `submit_build` 被拒绝。`list_claims` 看全局占用与位次。
- **租约**：默认 300 秒（配置 `claimLeaseSeconds`），靠 `agent_heartbeat` / `renew_claim` 续租。服务端每秒巡检，到期自动释放并晋升排队者 —— 崩掉的 Agent 不会永久霸占选区。
- **公平写入**：全服每 tick 总预算 `globalBlocksPerTick`（默认 4096）在所有有活的提交队列间均分；单 Agent 时仍按 `blocksPerTick` 写入。Agent 越多每份越小，但人人有份，不会饿死后来者，也不会写爆服务端。
- **接力协作**：认领是空间独占的，合作建一栋楼用接力 —— A 建完 `submit_build` 等 `done` 后 `release_claim`，早已排队的 B 自动晋升，`resume` 载入 A 的成果继续建。或把建筑拆成互不重叠的分区并行施工。

### 多 Agent 必须分区，主 Agent 必须验收

**≥2 个注册 Agent 并行时禁止直接在根区（root）建模**：`place_blocks / draw_shape / build_component / replay_intents` 聚焦在根区会被代码直接拒绝。必须用 `claim_bounds` 在总根区下认领互不重叠的一级子区（自动创建并聚焦，按结构缝切分：翼楼 / 楼层 / 塔段），需要更细再 `create_region` 建二级子区（最多 2 层）。这是实测教训——不强制分区时所有 Agent 都图省事在根区堆方块、只靠自写脚本约束坐标，结果区域树空空如也、邻区接缝无人负责。开关 `limits.requireSubregionsMultiAgent`（默认 true）；单 Agent / 魔杖路径不受限，`force=true` 可临时绕过（不推荐）。

设一个**主 Agent**统筹分区、派单、验收，其余**子 Agent**只在分到的子区施工：

0. **玩家选定总根区**：玩家手杖左键两点（或 GUI 输入坐标）选定整个工程总根区；根区玩家专属、对 Agent 只读，所有 Agent 继承同一个总根区。
1. 主 Agent `agent_register`（继承总根区）→ `claim_bounds` 认领整个工程范围（在总根区下建一级子区）→ `survey_terrain(root=true)` → 按结构缝规划互不重叠子区（可 `create_region(parentId="root", focus=false)` 登记作参考），子区边界在结构缝上对齐（共享墙 / 楼板标高一致）。
2. **主 Agent `release_claim` 让出整个工程范围**：ACTIVE 认领互不相交，主 Agent 占着整个范围时子 Agent 认领子区会因重叠被拒。释放后主 Agent 保留 `agentId` 用于验收（`review_build` 读全局 ACTIVE 认领，不需主 Agent 持有认领）。
3. 派单：每个子区的 `bounds / 标高基准 / 共用 palette` 分给一个子 Agent。子 Agent `agent_register`（继承总根区）→ `claim_bounds` 认领**自己那个互不重叠的子区**（自动在总根区下建一级子区并聚焦）→ 建模（需要更细就 `create_region` 建二级子区，最多 2 层）→ `validate_build` → `submit_build` 等 `done` → `update_region` 标 `DONE/100`。**聚焦的必须是认领的子区不能是 root；施工期间保持认领 ACTIVE**（每 30~60 秒 `agent_heartbeat` 续租），**不要提前 release**。
4. **全部子区提交后主 Agent 必跑 `review_build`**：以各任务归档的建造方块为干净数据源（无地形噪声），返回 `regions[]`（builtBlocks / floatingBlocks / components / finished）与 `seams[]`（相邻区接缝：gapColumns 断开 / heightMismatchColumns 错位 / maxOffset / samples 可修坐标 / verdict），顶层 `pass=true` 才算完工。不通过就按 `advice` 派单修复（补缝 / 对齐标高 / 补支撑 / 催办），重跑直到 `pass=true`。
5. `pass=true` 后主 Agent `capture(mode=world, view=around)` 人眼复核整体外观与邻区过渡；**确认通过后**各子 Agent 才 `release_claim` + `agent_leave`，主 Agent `agent_leave` 收尾。

`review_build` 依赖各子区**已 `submit_build` 归档**且认领仍 ACTIVE（租约未过期），所以子 Agent **先验收、后释放**；验收前先 `list_claims` / `list_agents` 确认，租约快到期就 `renew_claim`，否则该区会从验收里消失。完整流程见 [`SKILL.md`](SKILL.md)「多 Agent 并行建造」，批量调用示例见 [`examples/03_multi_agent_partition.json`](examples/03_multi_agent_partition.json)。

### 地形勘测：让建筑与地形结合

`survey_terrain` 一次调用就把选区原始地形压成可规划模型，不必翻几十页原始方块：

- **ASCII 俯瞰地形图**（海拔色带 + 水域 `~` / 岩浆 `!` / 树 `T` / 既有建筑 `#`）、**每列地表高度图** `heightmap`、**覆盖码** `cover`；
- **起伏与坡度**：`elevation`（min/max/relief/mean/median）、`slope`（flat/gentle/steep/cliff 占比、最大局部落差）；
- **水域 / 植被 / 既有建筑**：列数、占比、水平范围、平均水面 Y、最大水深；
- **两条过中心剖面** `sections`，以及 **最大近似平整台地** `platform`（建议基准面 Y、水平范围、挖方/填方估算）与 `advice` 落地建议。

大区域自动按 `step` 降采样（每格代表 step×step），`maxGrid` 上限 96、`detail=compact` 可省 token；
`columnsAboveRegion > 0` 表示真实地表高于选区顶部，需要请玩家抬高总根区（根区玩家专属）或先挖方。
Agent 据此选择分层落地、台阶式地基、嵌岩或悬挑，而不是整片拉平；精确尺寸再用 `read_world` 逐格复核。

### 区域推进：建完一区自己切下一区

聚焦由 Agent 自主控制，无需玩家进 GUI。`focus_region` 可直接从 A 区切到 B 区，不必先退出；
传 `id="root"` 或 `root=true` 即退出聚焦回根建造区。

安全顺序：`validate_build` → `submit_build` → `get_build_status` 等 `done=true` → `update_region` 标 `DONE/100` → `focus_region` 切下一区。

切聚焦会卸载旧区的本地体素会话，因此**有未提交增量时切区/建区/删区会被拒绝**（与 `request_bounds` 一致），
避免静默丢掉刚建好的成果；确要放弃才传 `force=true`。另外服务端同一提交队列不能混合区域，
上一区还在写入时（回执 `commitBusy=true`）必须等 `done` 再提交本区。

## 配置

`config/agentcraft-common.toml`（开发环境 `run/config/agentcraft-common.toml`）：

```toml
[mcp]
mcpEnabled   = true        # 总开关
mcpHost      = "127.0.0.1" # 只对本机 Agent 开放
mcpPort      = 8765        # 同机多开客户端时每个实例必须不同
mcpToken     = ""          # 留空不校验；填了客户端需带 Authorization: Bearer <token>
mcpToolTimeoutSeconds = 120  # 单个工具调用最长等待

[build]
blocksPerTick = 512        # 单个提交队列每 tick 写入上限，提交后按这个速度落地

[mcp]
claimLeaseSeconds   = 300   # 认领租约，到期自动释放空间
globalBlocksPerTick = 4096  # 全服每 tick 写入总预算，在各队列间公平轮转
```

## 选区（重点）

- **选区完全由玩家用手杖决定**：手持默认不选点，需在 GUI 点「选根区/选子区/选禁建区」（或区域行「子区」）武装后左键两点设定起终点，第二点落下自动退出；`get_context` 读到的 `bounds` 就是 Agent 能写的全部空间。
- **总根区只能由玩家设定/修改**：玩家 GUI 武装后左键两点、或玩家在 GUI 手动输入坐标。Agent 注册新任务时继承该总根区（只读），不能改根区。
- **Agent 的施工范围靠认领**：`claim_bounds`（或带 `agentId` 的 `request_bounds`）在总根区下认领一块空间，自动建一级子区（L1）并聚焦；可再 `create_region` 建二级子区（L2），最多嵌套 2 层。单人链路（不带 `agentId`）的 `request_bounds` 才直接设定手杖根区。
- 写入超出 `bounds`、`y` 越界或方块 id 非法的条目会被逐条拒绝，回执里给出 `rejected` 计数与前 10 条样例，不会静默改世界。
- 手杖选区没有体积上限；单次工具调用的写入量由 `agentMaxBlocksPerCall` / `agentMaxCellsPerCall` 约束。

## 作为插件使用（DeepSeek Harness）

本技能文件夹就位于 DSH 插件 bundle `Agent-plugins/minecraft-builder/` 内（`skills/minecraft-builder/`），是技能的**唯一基准来源**。装一行插件即同时注册本技能并接好客户端 MCP（工具命名 `mcp__minecraft_builder__<tool>`），无需再手动配技能目录与 MCP server。插件安装与配置见上层 [`README.md`](../../README.md)。其它 Agent（Claude Code / Cursor / Codex 等）仍按上文手动导入本目录 + 配置 MCP。

## 多 Agent 并行

- MCP 端口开在客户端，**每个客户端实例一套独立端口与独立体素世界**。想在多块地上同时建，就多开客户端并各配不同 `mcpPort`。
- **同一个客户端可同时服务任意多个 Agent**：每个 Agent `agent_register` 取得专属 taskId，各有独立局部世界与提交队列，经同一玩家连接写入世界；不带 `agentId` 的调用才回退到"当前手持手杖"的单人任务。
- 多 Agent 并行**必须划分子区域**（见上文「多 Agent 必须分区，主 Agent 必须验收」），建完由主 Agent `review_build` 验收。
- 多人服务器上只有任务所有者能提交方块，非所有者提交会被拒绝并记日志。

## 注意

- **建模只在客户端**：`draw_shape` / `place_blocks` / `capture` 都只改本地体素，每轮回执带 `localOnly:true`，必须调用 `submit_build` 才会写进世界。
- `submit_build` 之后本地世界**保留**，服务端是覆盖写入，重复提交同一批安全，也可以继续加建后再提交。
- `capture` 在 MCP 下只回文本（机位、`localReport`、张数），不返回图片字节；PNG 落盘在 `<客户端目录>/agentcraft-captures/<taskId 前 8 位>/`，环境能读本地文件时可自行查看。
- 照片只渲染本次建造的方块；天空渐变与绿色棋盘格草地是占位背景，不代表真实地形。
- 客户端宿主每 tick 处理 MCP 请求队列，游戏卡住时工具调用会超时（默认 120 秒）。
