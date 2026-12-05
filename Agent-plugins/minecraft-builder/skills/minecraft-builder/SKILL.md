---
name: minecraft-builder
description: 通过 MCP 连接正在运行的 Minecraft 客户端，在游戏内建造建筑。当用户要求"在 Minecraft 里建/搭/盖某个东西""用外部建造手杖建个房子""修改游戏里的建筑"或提到 minecraft-builder 时使用。
---

# Minecraft Builder 技能（外部 Agent / MCP）

把本文件夹导入任意本地 Agent（WorkBuddy、DeepSeekHarness、Codex、Claude Code、Cursor，或任何支持 MCP 的客户端），通过 **MCP（Model Context Protocol）** 连接正在运行的 Minecraft，直接在游戏内建造。

**只使用外部 Agent。** 游戏内不再有内部 LLM Agent 物品；所有决策、几何与坐标都由你输出。游戏只负责几何编译、坐标校验、禁建区拦截、逐 tick 写入世界与版本归档。没有 API Key、没有 token 费用、没有模型超时。

## 连接

> 端口开在**玩家客户端**，不是服务器。几何编译、`VoxelWorld` 与拍照渲染都在客户端完成，只有最终方块通过 `C2SCommit` 分批发给服务端写入世界。每个客户端实例有独立端口与独立体素会话。

```
POST http://127.0.0.1:8765/mcp        JSON-RPC 2.0，streamable HTTP
```

- 协议版本 `2025-06-18`；实现 `initialize` / `ping` / `tools/list` / `tools/call`
- 若配置了 `mcpToken`，请求头需带 `Authorization: Bearer <token>`
- 启动日志出现 `[建造] 本地 MCP 已监听 http://127.0.0.1:8765/mcp` 即就绪
- 端口 / 地址 / token 在 `config/agentcraft-common.toml` 的 `[mcp]` 段（开发环境是 `run/config/`）
- 同机多开客户端时，每个实例必须配不同 `mcpPort`

**Claude Code**（项目根 `.mcp.json`）：

```json
{"mcpServers":{"minecraft-builder":{"type":"http","url":"http://127.0.0.1:8765/mcp"}}}
```

**Cursor**（`.cursor/mcp.json`）：与上面相同的 `mcpServers` 结构。

**Codex**（`~/.codex/config.toml`）：

```toml
[mcp_servers.minecraft_builder]
url = "http://127.0.0.1:8765/mcp"
```

## 核心模型：根区、细分区、禁建区

- **根建造区（总根区，玩家专属）**：玩家手持手杖**默认不选点**（左键只挥手）；需先在 GUI 点「选根区/选子区/选禁建区」武装，再左键两点，第二点落下后**自动退出选点**。也可 GUI 输入坐标设定。**没有体积上限**，可以覆盖超大工程。**根区只能由玩家设定与修改**：Agent 注册新任务时继承玩家手杖当前选定的总根区（对 Agent 只读），不能改根区的边界/名称/状态；多 Agent 用 `claim_bounds` 在根区下认领一级子区。单 Agent 手杖链路可直接在根区施工，无需注册或认领。
- **细分区（最多嵌套 2 层）**：总根区下可建一级子区（L1），一级子区下可再建二级子区（L2），**二级子区不能再建子区**（`create_region` 会拒绝）。每个区域有 `id / name / description / parentId / status / progress / bounds`。`claim_bounds` 会自动在总根区下建好一级子区并聚焦；用 `create_region` 在其下再划二级子区、`delete_region` 删除（含后代）、`update_region` 改边界/状态（根区除外）、`focus_region` 聚焦。**建模与恢复只加载当前聚焦区域**，不会把整个根工程灌进客户端。
- **区域与地形完全由你自主管理**：`create_region / delete_region / update_region / focus_region` 与 `survey_terrain / read_world` 都不需要玩家操作 GUI，建造过程中随时可调。地形工具传 `regionId` 可检测**任意已存在区域**的真实地形，不必先聚焦它；只有 `place_blocks / draw_shape / submit_build` 这类建模动作才受当前聚焦区约束。
- **禁建区**：独立于建造区，可超出根区。用 `create_forbidden` 创建，`delete_forbidden` 删除。建模时过滤，服务端实际放置时再次强制拦截。
- 玩家手持手杖时会看到实时线框：根区蓝色、一级子区（L1）橙黄、二级子区（L2）黄白、禁建区红色。根区与非聚焦子区**只画线框**，仅当前聚焦区/禁建区/待选区画淡半透明面（避免多盒重叠面混出斜切伪影）。物品 UI 可管理所有区域/禁建区并一键传送。**子区只有提交到服务端区域树（`claim_bounds`/`create_region`）玩家才看得到**——只在本地脚本里私下分区不会显示。
- **玩家 GUI 选点是「武装式」**：手持默认 `NONE`（左键只挥手、不落点）。在概览点「选根区/选子区/选禁建区」，或在区域行点「子区」（以该行为父级，可嵌套）武装后，左键两点；第二点落下**无论成败都自动回到 `NONE` 并清除待选点**。删除区域也会清除手持待选点，避免旧坐标污染下次选区。这些是玩家侧操作；**总根区由玩家这样选定**，你（Agent）继承后用 `claim_bounds / create_region` 在总根区下划一级/二级子区施工，不能改根区。

## 铁律

1. **按协作方式选择入口。** 单 Agent 建造可让玩家手持手杖并省略 `agentId`，直接使用当前任务，无需 `agent_register / claim_bounds`；放下手杖前先完成提交。需要任务隔离或多 Agent 并行时，先 `agent_register`，此后每个工具调用都带返回的 `agentId`，不要传 `taskId`。
2. **坐标是绝对世界整数坐标**，与 `get_context` / `read_state` / `survey_terrain` / `read_world` 返回一致。不要用相对坐标，也不要按“建筑中心”猜。
3. **先聚焦，再建模；先提交，再切区。** 超大工程必须拆成细分区；每次只在一个区域里建模、校验、提交。跨区混写会被服务端拒绝。**切换聚焦会卸载旧区的本地会话**，未提交的建模会丢失，所以有未提交增量时 `focus_region / create_region(focus=true) / delete_region` 会被拒绝——必须先 `submit_build`。
4. **本地世界只装当前区域的方块。** 客户端不会自动把世界里已有建筑读进来；需要已有成果时先 `resume`（按区域分页恢复）。`resume` 优先读 `submit_build` 归档的方块图，无归档时回退扫描真实世界。
5. **建模只在客户端，`submit_build` 才是放进世界。** 每轮工具回执带 `localOnly:true`。提交只发增量变化，本地会话保留，可继续加建。
6. **按需勘测地形。** 平坦地面上的单体建筑可直接建模；需要贴坡、跨水、避让树木/既有建筑，或选区起伏明显时，先 `survey_terrain`。需要逐格原始方块时再用 `read_world`。
7. **按风险校验。** 大型、多区域、修改已有建筑或多 Agent 工程，在提交前用 `validate_build` 并修正错误；简单单体可先预览或直接提交，不要求为每个小构件单独跑完整校验。
8. **注册 Agent 先认领；手杖单人链路无需认领。** 注册 Agent 用 `claim_bounds` 在玩家总根区下认领并聚焦一级子区，等状态为 ACTIVE 后再施工；被占时可 `wait=true` 排队。施工期间每 30~60 秒 `agent_heartbeat` 续租，租约会自动回收。单人手杖链路直接使用当前根区。
9. **多 Agent 必须划分子区域，主 Agent 必须验收。** ≥2 个注册 Agent 并行时**禁止直接在根区（root）建模**：`place_blocks / draw_shape / build_component / replay_intents` 聚焦在根区会被直接拒绝。必须用 `claim_bounds` 在总根区下认领**互不重叠**的一级子区（自动创建并聚焦，按结构缝切分：翼楼 / 楼层 / 塔段各自独立子区），需要更细就在其下 `create_region` 建二级子区（最多 2 层）；根区是玩家选定的工程总范围、对 Agent 只读，由主 Agent 统筹分区。**全部子区建完后主 Agent 必须 `review_build` 验收**邻区衔接 / 错位 / 质量，`pass=true` 才算完工。单 Agent / 魔杖路径不受此限；`force=true` 可临时绕过（不推荐）。开关 `limits.requireSubregionsMultiAgent`（默认 true）。详见「多 Agent 并行建造」。

## 建造流程：按规模选择

**简单单体的快捷流程**：`get_context` 确认选区 → 直接选 `build_component`、`draw_shape` 或 `place_blocks` 建模 → 需要看外观时 `capture` → 确认后 `submit_build`。平坦场地、单个构件不必先建区域树或跑完整地形分析；多次小调整可先在本地累积，再提交一个完整可用版本。

**大型、地形敏感或多人协作时再启用完整流程**：

1. **规划区域**：用 `list_regions / create_region` 按独立建筑、楼层或景观分区；切换聚焦会卸载本地会话，先提交未提交改动。注册 Agent 需先 `claim_bounds`；≥2 个注册 Agent 必须互不重叠分区。
2. **需要时勘测**：`survey_terrain` 可返回地形图、高度、坡度、水域、植被、既有结构和可建台地。大区域可用 `detail=compact`；需要逐格核对时再分页调用 `read_world`。
3. **选择建模工具**：常见墙、屋顶、楼梯、房间等先用 `build_component`；自由曲面、重复纹样和程序化造型用 `draw_shape` 的 `where / vars / clone / mirror / shell`；精细局部用 `place_blocks`。`draw_shape` 的快捷形状见工具说明；不在快捷表中的新造型直接写 `where`。
4. **迭代检查**：大型或多人建造用 `validate_build`；按需 `capture` 检查比例、遮挡和材质。回执里的错误先修，警告按设计意图判断。
5. **提交与续建**：完成一个可独立使用的部分后 `submit_build`；需要切区时等 `get_build_status` 返回 `done=true` 再切。重启后用 `resume` 恢复已提交成果。

地形信息：`survey_terrain` 默认读取聚焦区；`root=true` 读取根区，`regionId` 可指定已有区域。大区域会按 `step` 降采样；需要更细时调小 `step` 或调大 `maxGrid`（上限 96）。`columnsAboveRegion > 0` 表示地表高于选区顶部，需调整根区高度或先处理地形。

## 工具

| 工具 | 说明 |
| --- | --- |
| `agent_register` | 注册 Agent，取得 `agentId` 与专属 taskId；数量不设上限。新建任务时继承玩家手杖总根区（只读）；可传 `taskId` 独占复用已有任务 |
| `agent_heartbeat` | 心跳：刷新活跃时间并顺带续租认领，建议 30~60 秒一次 |
| `agent_leave` | 注销：释放全部认领并晋升排队者、清本地会话；有未提交改动需 `force=true` |
| `list_agents` | 列出在线 Agent：taskId / claimId / 空闲秒数 / 本地格数 / 是否有未提交改动 |
| `claim_bounds` | 在玩家总根区下认领空间，自动建一级子区（L1）并聚焦（根区不变）；ACTIVE 包围盒互不相交，被占可 `wait=true` 排队 |
| `renew_claim` | 续租认领，返回 `state / queuePosition / leaseSecondsLeft` |
| `release_claim` | 释放认领并立即晋升排队者；已提交方块保留在世界 |
| `list_claims` | 全局认领与排队情况：bounds / state / 位次 / 租约剩余 |
| `get_context` | 入口：任务、根区、当前聚焦区、地表采样、本地累计与待提交增量；带 `agentId` 读自己的任务 |
| `request_bounds` | 带 `agentId` 时等价于 `claim_bounds`（在总根区下建一级子区）；不带 `agentId` 是玩家单人手杖链路设定根区。根区玩家专属，agent 不能改 |
| `list_regions` | 列出根区与所有递归细分区，返回 `activeRegionId` |
| `create_region` | 在父区域内创建细分区；`bounds` 必须完整位于父区域；最多嵌套 2 层（二级子区不能再建子区） |
| `update_region` | 更新名称、描述、状态、进度；也可调整非根区域边界。根区玩家专属，agent 不能改根区任何字段 |
| `focus_region` | 聚焦区域并建立独立局部体素会话；可直接 A→B 切换，`id="root"` 或 `root=true` 退出聚焦回根区；有未提交增量时拒绝，`force=true` 才强行切 |
| `delete_region` | 删除非根区域及后代；不删除已放入世界的方块 |
| `list_forbidden_zones` | 列出所有禁建区 |
| `create_forbidden` | 创建禁建区；可超出根区 |
| `delete_forbidden` | 按 id 删除禁建区 |
| `validate_build` | 提交前确定性校验：区域/禁建区、预期包围盒、镜像对称、连通分量 |
| `read_state` | 读本地真实方块；`detail=summary` 带全量 layers |
| `survey_terrain` | 一次调用读懂选区原始地形：高度图 / ASCII 地形图 / 坡度 / 水域植被建筑 / 剖面 / 可建台地与挖填土方 |
| `read_world` | 分页读取逐格原始非空气方块（细节核对）；支持 `regionId / root / region / cursor / limit / scanBudget` |
| `get_build_status` | 服务端归档版本、状态、实际写入与队列 |
| `resume` | 按区域分页恢复本地 VoxelWorld；优先读提交归档，无归档时回退扫描真实世界；支持 `regionId / offset / limit` |
| `list_versions` | 列出可回滚版本 |
| `revert` | 回滚到指定版本 |
| `list_materials` | 方块检索与物理/生物群系着色标注 |
| `place_blocks` | 放单个/一批方块；写 `minecraft:air` 即删除 |
| `draw_shape` | 区域谓词/内置形状；支持 `vars / clone / mirror / shell` |
| `remove_blocks` | 坐标列表、区域谓词或按类型删除 |
| `capture` | 离屏渲染 PNG；回执给绝对路径；`mode=world` 合并真实地形渲染周边环境 |
| `submit_build` | 只提交相对上次的变化，可选 `summary` |
| `build_component` | 语义构件（墙/屋顶/楼梯/台地/塔/拱/房间/地板），构造即正确、自动贴地闭合，记入意图日志 |
| `replay_intents` | 幂等重放本任务参数化意图日志，崩溃后确定性重建 |
| `clear_local` | 清空本地体素会话与提交基线（不动服务端世界）；有未提交改动需 `force=true` |
| `ground_columns` | 逐列地形查询：groundY / surface / water / tree + 土方估算（1 格分辨率） |
| `load_world` | 强制加载指定范围区块，供 resume / read_world / capture(world) 读到未加载地形 |
| `submit_admission` | 提交前预检背压闸门：allowed / pendingBlocks / capacity / retryAfterMs |
| `reconcile` | 对账本地意图/体素与服务端归档/真实世界，列差异供崩溃后修复 |
| `review_build` | **主 Agent 验收**：跨区查邻区衔接 / 错位 / 质量，返回 regions / seams（可修坐标）/ pass / advice |

`tools/list` 返回权威参数 schema，以它为准。所有工具回执都是扁平 JSON，没有 `{"result": ...}` 包装。

## 多 Agent 并行建造

同一个 MCP 端点可同时服务**任意多个** Agent，数量不设上限。隔离单位是任务（taskId）：`agent_register` 给每个 Agent 分配一个专属任务，于是各有独立的局部体素世界、区域树、聚焦区、提交队列与截图目录，互不踩踏。所有 Agent 的方块都经由同一个玩家连接写入世界。

**每个 Agent 的标准流程**（每一步都要带 `agentId`）

```json
{"name":"agent_register","arguments":{"name":"地基组"}}
{"name":"claim_bounds","arguments":{"agentId":"<上一步返回>","bounds":[0,64,0,31,96,31],"wait":true}}
{"name":"survey_terrain","arguments":{"agentId":"...","root":true}}
{"name":"create_region","arguments":{"agentId":"...","name":"地基","bounds":[0,64,0,31,72,31],"focus":true}}
{"name":"place_blocks","arguments":{"agentId":"...","blocks":[]}}
{"name":"validate_build","arguments":{"agentId":"..."}}
{"name":"submit_build","arguments":{"agentId":"..."}}
{"name":"agent_heartbeat","arguments":{"agentId":"..."}}
{"name":"release_claim","arguments":{"agentId":"..."}}
{"name":"agent_leave","arguments":{"agentId":"..."}}
```

> `claim_bounds` 已自动在玩家总根区下建好**一级子区（L1）并聚焦**（回执带 `regionId`），认领 ACTIVE 后可直接建模。要在认领区内再细分，就 `create_region` 建**二级子区（L2）**——最多嵌套 2 层，L2 不能再建子区。多 Agent 聚焦在根区直接 `place_blocks` 仍会被拒绝：必须聚焦在认领的子区，不能裸建在 root。上例 `create_region` 的「地基」是认领 L1 内的一个 L2 细分。

**选区认领与排队**

- 同一维度内 **ACTIVE 认领的包围盒互不相交** —— 这是「两个 Agent 不会写同一格」的硬保证。
- 空间被占时 `claim_bounds` 直接失败并回 `conflicts`（占用者名单）；传 `wait=true` 则进入 WAITING 排队，按**先到先得**晋升。**排队期间 `submit_build` 会被拒绝。**
- 认领带**租约**（默认 300 秒，配置 `claimLeaseSeconds`）。必须周期性 `agent_heartbeat` 或 `renew_claim` 续租；到期未续租，服务端每秒巡检自动释放，空间立刻让给排队者 —— 崩掉的 Agent 不会永久霸占选区。
- `release_claim` 主动让出空间并立即晋升排队者；`list_claims` 看全局占用与排队位次。
- 已提交到世界的方块**不会**因释放认领而消失。接手的 Agent `resume` 载入即可继续建。

**写入排队与公平调度**

- 每个任务一条提交队列，服务端逐 tick 写入；同一队列不能混合区域。
- 全服每 tick 有总预算 `globalBlocksPerTick`（默认 4096），在所有有活的队列间**均分**；单 Agent 时仍按 `blocksPerTick` 写入，行为不变。Agent 越多每份越小，但**人人有份，不会饿死后来者**，也不会 N 个 Agent 各写满预算把服务端写爆。

**协作同一栋建筑：必须分区，不能都挤在根区**

认领是空间独占的，多个 Agent 不能同时写同一块空间。合作建一栋楼有两条路：

- **接力**（同一空间先后施工）：A 认领并建完地基 → `submit_build` 等 `done` → `release_claim`；B 早已 `wait=true` 排在同一 bounds 上，自动晋升 ACTIVE → `resume` 载入 A 的成果 → 接着建墙体。
- **分区并行**（大规模工程首选）：把建筑拆成**互不重叠**的子区，各 Agent 同时认领各自子区并行施工。

**铁律：多 Agent（≥2 个注册 Agent）并行时必须划分子区域，禁止直接在根区建模；规划子区必须提交到服务端。** 实测教训：不强制分区时，所有 Agent 都会图省事直接在根区堆方块、只靠自己写的脚本约束坐标，甚至「私下」在本地规划子区却不提交，结果区域树空空如也、玩家看不到子区、邻区接缝无人负责、错位与断开无法定位。因此**前后端双重强制**：①客户端聚焦在根区时 `place_blocks / draw_shape / build_component / replay_intents` 直接拒绝；②**服务端兜底**——只要存在 ≥2 个 ACTIVE 认领，往根区 `submit_build` 也会被拒（`partition_required`），绕过客户端守卫也写不进去。**优先用 `claim_bounds` 认领子区**（自动在总根区下建一级子区并聚焦、玩家可见），需要更细再 `create_region` 建二级子区；任何分区规划都必须落到服务端区域树，不能只留在本地脚本/脑子里。（`force=true` 可临时绕过，不推荐；单 Agent / 魔杖路径不受限。）

**主 Agent 分区与验收工作流（多 Agent 必做）**

设一个**主 Agent**（总协调），其余为**子 Agent**（施工）。主 Agent 负责分区、派单、验收，子 Agent 只在分到的子区里建模。

0. **玩家选定总根区**：玩家手持手杖左键两点（或 GUI 输入坐标）选定整个工程的总根区。根区玩家专属、对 Agent 只读；所有 Agent 都继承这同一个总根区。
1. **主 Agent 规划分区**：`agent_register`（主，继承玩家总根区）→ `claim_bounds` 认领整个工程范围（在总根区下建一级子区）→ `survey_terrain(root=true)` 读懂地形 → 按结构缝规划互不重叠的子区（翼楼 / 楼层 / 塔段 / 地基各自独立子区），写清各子区 `bounds / 标高基准 / 共用 palette`。**子区边界要在结构缝上对齐**（共享墙 / 楼板标高一致），避免把一根连续墙切成两半还各建各的。**规划必须提交**：每个划出的子区都要用 `create_region(parentId="root", focus=false)` 登记到服务端区域树（玩家手杖立刻可见），不能只在本地脚本里私下分区——未提交的分区玩家看不到、服务端也不认。子 Agent 施工时**优先 `claim_bounds` 认领对应子区**（自动建一级子区并聚焦），而非裸建在 root。
2. **主 Agent 让出空间**：规划完成后主 Agent **`release_claim` 释放整个工程范围的认领**。认领是空间独占且 ACTIVE 互不相交的——主 Agent 若一直占着整个范围，子 Agent 认领子区会因重叠被拒。释放后主 Agent 保留 `agentId` 用于后续验收（`review_build` 读全局 ACTIVE 认领，不需要主 Agent 自己持有认领）。
3. **子 Agent 认领并分区施工**：把每个子区分给一个子 Agent。子 Agent `agent_register`（继承玩家总根区）→ `claim_bounds` 认领**自己那个互不重叠的子区**（不是整个工程范围）——**自动在总根区下建一级子区并聚焦**（回执 `regionId`）→ `survey_terrain` → `build_component / draw_shape / place_blocks` 建模（需要更细就 `create_region` 在认领区内建二级子区，最多 2 层）→ `validate_build` → `submit_build` 等 `done` → `update_region` 标 `DONE/100`。**子 Agent 聚焦的必须是认领的子区，不能是 root；施工期间保持认领 ACTIVE**（每 30~60 秒 `agent_heartbeat` 续租），**不要提前 `release_claim`**——验收要靠这些 ACTIVE 认领定位各区。
4. **主 Agent 验收（全部子区提交后必跑）**：

```json
{"name":"review_build","arguments":{"agentId":"<主>","gap":1}}
```

   - 以各任务**归档的建造方块**为干净数据源（无地形噪声），按当前维度 ACTIVE 认领逐区载入。
   - `regions[]`：每区 `builtBlocks / floatingBlocks / components / finished / occupiedBounds`；`builtBlocks=0` 说明该区未完工或未提交。
   - `seams[]`：相邻子区接缝分析——`axis / interfaceCoord / alignedColumns / gapColumns（断开）/ heightMismatchColumns（错位）/ maxOffset / samples（可修坐标）/ verdict`。
   - 顶层 `pass=true` 表示接缝对齐、无悬空、各区完工；`advice` 给可执行修复建议。
   - **不通过就派单修复**：`gapColumns>0` 让对应子 Agent 在接缝补方块；`heightMismatch` 按 `samples.offset` 对齐标高；`unfinishedRegions>0` 催办或接管；`totalFloatingBlocks>0` 补支撑。修复后重跑 `review_build` 直到 `pass=true`。
5. **人眼复核与收尾**：`pass=true` 后主 Agent `capture(mode=world, view=around)` 拍整体外观（合并真实地形），核对风格 / 比例 / 邻区过渡是否自然，必要时再精修。**确认验收通过后**各子 Agent 才 `release_claim` 让出空间并 `agent_leave`，主 Agent `agent_leave` 收尾。批量调用示例见 `examples/03_multi_agent_partition.json`。

**注意**：`review_build` 依赖各子区**已 `submit_build` 归档**且认领仍 ACTIVE（租约未过期）——所以子 Agent 必须**先验收、后释放**。验收前主 Agent 先 `list_claims` 确认各区认领都在、`list_agents` 确认子 Agent 都提交了；租约快到期就 `renew_claim` 续上，否则认领被回收后该区会从验收里消失。主 Agent 规划完要 `release_claim` 让出整个根区，子 Agent 才能认领互不重叠的子区（ACTIVE 认领不能相交）。

**注意**

- `agent_register` 传 `taskId` 可独占复用手杖已建立的任务；已被别的 Agent 占用则拒绝。复用模式下玩家 GUI 仍能改聚焦区，需自行协调。
- Agent 新任务**继承玩家手杖总根区（对 Agent 只读）**：玩家须先手持手杖选好总根区，Agent 再 `agent_register`。根区玩家专属、Agent 不能改；必须 `claim_bounds` 在总根区下认领一级子区（自动创建并聚焦）后才能建模。
- 客户端退出 / 玩家掉线时所有 Agent 身份清空，服务端认领靠租约到期自动回收。

## 区域推进：建完一区，主动切下一区

聚焦完全由你自主控制，不需要玩家进 GUI。**可以直接从 A 区切到 B 区，不必先退出**；想回到根区总览就退出聚焦。

```json
{"name":"focus_region","arguments":{"id":"<B 区 id>"}}
{"name":"focus_region","arguments":{"root":true}}
```

`id:"root"` 与 `root:true` 等价，都是退出聚焦回根建造区。

**安全顺序（务必遵守）**

1. `validate_build` 校验本区。
2. `submit_build` 把本区落进世界。
3. `get_build_status` 轮询到 `done=true`（`pendingWrites=0`）。
4. `update_region` 把本区标 `status=DONE`、`progress=100`。
5. `focus_region` 切下一区；回执带 `previousRegionId`、`exitedToRoot`、`commitBusy`。
6. 需要下一区已有成果时 `resume` 分页恢复，再 `survey_terrain` 复核地形，然后建模。

**为什么不能颠倒**

- 切聚焦会**卸载旧区的本地体素会话**。还有未提交改动时，`focus_region / create_region(focus=true) / delete_region` 会直接返回错误「当前聚焦区还有未提交的建模改动」，避免静默丢掉刚建好的东西。确实要放弃这些改动才传 `force=true`。
- **纯删除也算未提交改动**：`get_context` 的 `pendingChanges=true` 就表示本地还有没落盘的变化。`pendingDelta` 只是净增格数，删方块时可能为 0，别只看它。
- 服务端**同一提交队列不能混合区域**。上一区还在写入（`commitBusy=true`）时对本区 `submit_build` 会被拒收，而客户端提交回执是乐观返回的，所以必须先用 `get_build_status` 等到 `done`。
- `create_region` 默认 `focus=true` 会立刻切聚焦；只想登记区域、稍后再建就传 `focus=false`。
- `delete_region` 删掉当前聚焦区或其祖先时，聚焦会回退到父级，同样受未提交增量守卫保护。

## survey_terrain 地形勘测

```json
{"name":"survey_terrain","arguments":{"root":true}}
```

回执关键字段：

| 字段 | 含义 |
| --- | --- |
| `grid / step / cellSize` | 采样网格 `nx×nz`，原点 `originX/originZ`；格子真实坐标 = origin + 索引×step，每格代表 step×step 区域 |
| `ascii` | 俯瞰地形图：行=Z 由北到南、列=X 由西到东；海拔色带 `.:-=+*oO@%`（低→高），叠加 `~`水 `!`岩浆 `T`树 `#`既有建筑 `?`未加载 |
| `heightmap` | 每列地表 Y（最高自然地形或既有建筑表面，水/树不计入）；`null`=无地表或未加载 |
| `cover` | 每列俯瞰覆盖码：`g`草 `d`土 `a`沙 `r`岩 `i`冰雪 `n`下界 `e`末地 `c`黏土 `v`植被 `T`树 `#`人工 `~`水 `!`岩浆 |
| `elevation / slope` | 起伏 min/max/relief/mean/median；坡度 flat/gentle/steep/cliff 占比、最大局部落差与坡度 |
| `water / lava` | 列数、占比、范围 `bounds=[x1,z1,x2,z2]`、平均水面 Y、最大水深 |
| `vegetation / structures` | 树木/植被列数与树木范围；既有建筑或人工方块列数与范围 |
| `sections` | 两条过中心剖面（沿 X 与沿 Z），`profile=[[坐标,地表Y],...]` |
| `platform` | `recommended` 最大近似平整台地：`y` 基准面、`bounds=[x1,z1,x2,z2]`、`approxAreaBlocks`、`approxCutBlocks` 挖方、`approxFillBlocks` 填方；`candidates` 为备选基准面 |
| `advice` | 据实测地形给出的落地建议 |
| `columnsAboveRegion` | 真实地表高于选区顶部的列数，>0 说明选区偏低 |
| `truncated / hint` | 扫描预算用尽只测了部分列，按提示增大 step 或分区勘测 |
| `biome / dimension` | 中心生物群系与维度 |

规划用法：先看 `ascii` 判断坡向与水域/树木分布，再用 `sections` 确认剖面，用 `platform` 选基准面；
土方过大就改顺应地形的方案（分层、台阶、嵌岩、悬挑）。精确尺寸再用 `read_world` 逐格复核。
`groundY` 可直接作为该列落地基准；水域/树木不计入 `groundY`，需单独处理。

## read_world 分页

```json
{"name":"read_world","arguments":{"root":true,"limit":4096,"scanBudget":32768}}
```

回执包含 `blocks / returned / scanned / loaded / truncated / hasMore / nextCursor / region / volume`。`hasMore=true` 时：

```json
{"name":"read_world","arguments":{"root":true,"cursor":[x,y,z],"limit":4096,"scanBudget":32768}}
```

不要试图一次读完超大根区；按游标推进，或先 `create_region` 缩小检测范围。

## validate_build

```json
{"name":"validate_build","arguments":{
  "expectedBounds":[x1,y1,z1,x2,y2,z2],
  "symmetry":"BOTH",
  "maxComponents":1
}}
```

关注：
- `errors`：越界、禁建区、包围盒不符、对称错误等，必须修正。
- `warnings`：悬空、孤立块、方向属性异常等，按设计判断。
- `violationSamples`：前若干问题坐标，直接用于定位修正。
- `components / largestComponent`：6 邻接连通分量；主体建筑通常应为 1。

## 形状语法

`draw_shape` 的 `where` 是任意数学谓词，逐体素求值，为真的格子被填充。

```text
变量  : x y z, cx cy cz, rx ry rz, x0 y0 z0 x1 y1 z1, t, i, n, pi, e
运算符: + - * / % ^, == != > < >= <=, && || !, 括号, 逗号
函数  : abs min max floor ceil round sqrt pow sin cos tan atan2 hypot
        clamp step smoothstep mod sign lerp fract dist dist2 length mix
        grid(v,n) hash3(x,y,z) rand(x,y,z) noise3(x,y,z)
```

- `^` 是幂运算，不是异或。
- `!` 是逻辑取反；`&& || !` 组合可做并集/交集/差集。
- `grid(v,n)` 返回 v 到最近 n 倍数的距离，适合柱网/窗格。
- `hash3 / rand` 是确定性伪随机；`noise3` 是平滑 value noise。

复用示例：

```json
{"region":[0,64,0,15,80,15],"block":"minecraft:stone_bricks",
 "vars":{"H":"-52+grid(x,9)*3"},
 "where":"y<=H && y>=H-4",
 "clone":{"offset":[20,0,0],"count":4},
 "mirror":{"axis":"z","at":7.5}}
```

`shell:true` 只留外表面；`mode` 可选 `set/add/erase/replace`；也可用 `shape + params` 走内置快捷形状。

## 拍照局限

`capture` 在 MCP 下只返回文本，不把图片字节发给你。回执给 `photos / cameras / localReport / captureDir / photoPaths`。照片落盘在：

```
<客户端游戏目录>/agentcraft-captures/<taskId>/<regionId>/...
```

能读本地文件就打开 PNG；不能读就用 `read_state` 核对体素。相机给绝对坐标，`lookAt` 最直观；`view:"plan"` 或 `orthographic:true` 适合大范围俯视。照片只渲染当前区域方块，背景地面不代表真实地形。

## 分段提交

每完成一个能独立成立的建造部分，就立刻 `submit_build`：

- 地基 → 校验 → 提交 → 墙体 → 校验 → 提交 → 屋顶 → 校验 → 提交 → 装饰。
- 服务端覆盖写入，分多次提交不会破坏已有成果。
- 攒着不提交会在上下文超限/中断时丢失本地体素，世界一格都没有。
- 提交后本地会话保留，可增量续建；重复提交同一状态返回 `submitted:0`。
- 想彻底重来请换一根手杖（新 taskId）。

## 会“自己消失”的方块

服务端写入已处理：
- 树叶自动 `persistent=true`。
- 重力方块从下往上写入，支撑先到位；设计上真悬空的仍会被原版规则拉下。
- 需要支撑的方块写入不触发邻居更新，但玩家之后手动更新仍可能掉落。
- 随机刻变化方块归档前校验并补写。

别用悬空重力方块做设计；需要悬空装饰时选不受影响的方块。

## 排错

| 现象 | 原因与处理 |
| --- | --- |
| 连不上 | 游戏没开、`mcpEnabled=false`、端口被占；看日志，冲突改 `mcpPort` |
| 401 | 配了 `mcpToken` 但没带 Bearer |
| 请手持外部建造手杖 | 没带 `agentId` 且玩家没拿手杖；多 Agent 请先 `agent_register` |
| 未知 agentId | 身份表里没有（客户端重启会清空）；重新 `agent_register`，或 `list_agents` 查在线 Agent |
| 本 Agent 还没有认领选区 | 先 `claim_bounds`；被占传 `wait=true` 排队 |
| 空间已被 N 个认领占用 | 看 `conflicts` 占用者；改不重叠的 bounds，或 `wait=true` 排队 |
| 认领仍在排队第 N 位 | 还没轮到你的空间；`renew_claim` 续租并轮询 `state` 变 ACTIVE |
| 没有可续租的认领 | 租约到期已被回收；重新 `claim_bounds`（可能需要排队） |
| 与 Agent X 的 ACTIVE 认领重叠 | 别的 Agent 正占着这块空间；改区域或等对方 `release_claim` |
| 任务已被 Agent X 独占 | 一个 Agent 独占一个任务；留空 `taskId` 新建自己的任务 |
| 物品还没有选区 | GUI 点「选根区」武装后左键两点 / GUI 输入坐标 / `request_bounds` |
| 区域外拦截 | 建模超出当前聚焦区；`focus_region` 或调整区域边界 |
| 多 Agent 必须先划分子区域 | ≥2 个 Agent 并行时聚焦在根区建模被拒；`create_region` 划子区 + `focus_region` 聚焦后再建，确需根区建模传 `force=true` |
| review_build 里某区消失 | 该区认领租约到期被回收或未 ACTIVE；`renew_claim` 续租 / 重新 `claim_bounds`，并确认已 `submit_build` 归档 |
| 还有未提交的建模改动 | 切聚焦/建区/删区/改选区会卸载本地会话；先 `submit_build` 并等 `done`，确要放弃才 `force=true` |
| 同一提交队列不能混合区域 | 上一区还没写完；`get_build_status` 等到 `done=true` 再提交本区 |
| 禁建区拦截 | 坐标落入禁建区；修改设计或 `delete_forbidden` |
| `rejected` 很大 | 越界、非法 id、禁建区；看 `rejectionSamples` |
| `read_state` 看不到已有建筑 | 先 `resume` 恢复当前区域 |
| UI 预览提示「暂无可预览方块」 | 该区域既无本地体素也无归档、且世界扫描为空；先 `resume`，或确认区域边界正确、所在区块已加载 |
| 工具超时 | 客户端卡住或不在存档里；检查 `mcpToolTimeoutSeconds` |
