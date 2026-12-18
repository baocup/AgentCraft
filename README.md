# AgentCraft · Minecraft 1.21.1 / NeoForge

玩家用手杖划定范围，外部 Agent 通过客户端的本机 MCP 服务读取地形、生成草稿、检查路线和预览建筑。模组不接入模型 API。`submit_build` 发起事务，服务端核验选区、租约与禁建区，逐批落块并发布回执。

**0.1.0-alpha.10 使用网络协议 2，客户端和服务端请安装同一版本。** 升级前排空在途提交，备份世界、原 `config/agentcraft/` 和客户端草稿。新版本按世界隔离存储，保留旧档原件。详见[升级和恢复](#升级和恢复)、[工具清单](docs/minecraft-builder-tools.md)、[执行器手册](tools/README.md)和[实施验收记录](docs/minecraft-builder-verification.md)。

## 示例作品

**1.建造一个完整的以公园为中心的城镇，公园里面要有一颗巨大的樱花树，以及其他设施，城镇里要有多个写字楼，街道，商业街等等，地面为 y -61
坐标范围：x -100~99 / z -100~99 / y -64~96**

使用 GPT-6.3 Astra 与外部技能生成的城镇效果图。
<p>
  <img src="docs/images/town-gpt6.3.png" width="49%" alt="以公园为中心的城镇 · 总览 (渲染)">
  <img src="docs/images/sakura-tree-gpt6.3.png" width="49%" alt="樱花树下方的街道视角">
</p>

**2.在当前区域内建造一座精美的别墅，非常特别的创意建筑，创意且实用**
<p>
  <img src="docs/images/postcard-rgb-gpt6.3.png" width="49%" alt="别墅· 总览 （渲染）">
  <img src="docs/images/2.png" width="49%" alt="内部实拍">
</p>
## 物品

| 物品 | 用途 |
| --- | --- |
| 外部建造手杖 `external_build_wand` | 选坐标 + 让本地 MCP 读到任务 id；模组本身不调用任何模型 |

## 连接与安装

1. 在独立测试存档中，右键外部建造手杖，点「选根区」后左键点两个角，或在界面直接输入边界。坐标均为绝对整数，边界含两端。先确认根区、维度和禁建区。只有获准设界时才调用 `request_bounds`，以服务端同步后的 `get_context` 为准。
2. 将[仓库技能目录](Agent-plugins/minecraft-builder/skills/minecraft-builder/)导入宿主，或用下方安装命令生成带指纹的副本。DeepSeek Harness 可直接在 **Plugins → Add plugin** 选择 [Agent-plugins/minecraft-builder](Agent-plugins/minecraft-builder/README.md)，插件一并注册技能和 MCP 连接。
3. 独立安装技能时，在宿主中加入下方 MCP 配置。游戏日志出现本地监听地址后，调用 `get_capabilities` 核对工具指纹与实际限额，通过 `get_context` 核对身份和选区。常规调用可用 `detail=summary`，遇到异常时通过 `get_report` 或完整回执检查。完整参数来自 [JSON Schema](docs/minecraft-builder-tools.json)，单项可查 `get_tool_help`。

```json
{"mcpServers":{"minecraft-builder":{"type":"http","url":"http://127.0.0.1:8765/mcp"}}}
```

```powershell
node Agent-plugins/minecraft-builder/install-skill.js --dest "$HOME/.codex/skills"
node Agent-plugins/minecraft-builder/install-skill.js --dest "$HOME/.codex/skills" --check
```

安装器默认保护旧安装与本地定制。确认要替换时追加 `--replace`，原目录会备份到同一父目录。多开客户端应使用不同端口，令牌通过 `MINECRAFT_MCP_TOKEN` 或宿主凭据配置提供。

## 三条首次施工路径

以下均假设已授权、区块已加载、Y=63 有可靠实地、目标位置为空，实际坐标必须按现场替换。JSON 文件是按顺序调用的模板，逐项读取回执后替换身份、区域、事务、版本和修订号。只在前一项检查成功后继续。

| 路径 | 建立身份与施工范围 | 首次提交与验收 |
|---|---|---|
| [持杖单栋](Agent-plugins/minecraft-builder/skills/minecraft-builder/examples/02_build_house.json) | 保持手持，省略 `agentId`。核对 `held=true`，用 `create_region` 在根区下建房间子区并聚焦 | 登记单区计划，精扫足迹，生成房间与台阶，检查门内外可达，再执行下方共同步骤 |
| [放下手杖后注册](Agent-plugins/minecraft-builder/skills/minecraft-builder/examples/04_registered.json) | 同一玩家在该世界选好根区后可放下手杖。`agent_register({"name":"path"})` 返回代理和任务标识，后续传 `agentId`。`claim_bounds` 认领根区内的施工范围，等 `state=ACTIVE` | 认领自动建立或复用一级子区。示例沿 X 铺三格步道，两端设置往返站位。施工和排队期间提前续租 |
| [双代理共建](Agent-plugins/minecraft-builder/skills/minecraft-builder/examples/03_multi_agent_partition.json) | 同一玩家以不同名称注册两个代理，各自认领不重叠的西段和东段。检查两者 `worldId` 和 `projectId` 一致，`taskId` 不同 | 负责人用 `set_project_plan` 登记两区版本及相邻脚底站位。两个任务各自提交、核验和完工，释放后仍按同一清单检查接口与整条路线 |

**每区共同步骤**　`read_world` 先核实现场，`ground_columns` 按足迹定位可靠支撑。`place_blocks`、`draw_shape` 和 `build_component` 修改本地草稿，显式 `air` 会在提交时清除世界方块。同一修订做 `validate_build`、`check_access(mode=draft)` 和 `capture(mode=world)`。审图并核对差量后，带 `expectedRevision`、`expectedVersion` 调 `submit_build`，按本笔 `commitId` 等待。启用归档时要求 `ARCHIVED`、`done=true`、`durable=true`、版本恰好加一、`pendingWrites=0`、`writing=false`，完整回执中的接收数、写入数与复核数均等于本批差量。

用 `read_world(includeAir=true,includeState=true)` 和 `reconcile` 核对目标状态及净空，分页须查全。确认后才把子区设为 `DONE/100`。用 `review_build(projectId,planId)` 检查分区与接口，`check_access(mode=world)` 复核往返和家具交互，最后人工审看外观。已登记的清单由 `list_regions.planId` 标识，变更时传 `expectedPlanId`，避免覆盖别人刚更新的版本。独立建筑可显式指定 `independent=true`。

**批量施工**　[本地执行器](tools/README.md)能完成增量生成、续租、按事务等待、读回、拼图和跨区复核。先用 `python -m tools.builder plan tools/examples/crossing.json` 离线检查[双区桥面](tools/examples/crossing.json)，或换用[庭院清单](tools/examples/courtyard.json)查看门洞、家具和塔楼的组合。实建时使用自己的清单和独立工作目录，只有 `run --apply` 会启动在线施工。`--pause-for-review` 会在各区提交前暂停。

## 构建与测试

需要 JDK 21，编译目标 NeoForge 21.1.265。Windows 使用 `.\gradlew.bat`，其他平台可用 `./gradlew`。普通构建会运行 Java 回归和工具快照核查，测试结构与适配器不进入常规发行包。

```powershell
.\gradlew.bat build
.\gradlew.bat -PbuilderGameTests runGameTestServer
python -m pip install -r tools/requirements.txt
python -m unittest discover -s tools/tests
node --test Agent-plugins/minecraft-builder/test.js
.\gradlew.bat -PbuilderGameTests -PbuilderRunner runGameTestServer
```

发行包位于 `build/libs/`，开发客户端可用 `.\gradlew.bat runClient` 启动。隔离测试在 `build/game-test-world/` 运行。`-PbuilderRunner` 还会启动临时回环端口和 Python 子进程，测试执行器、协议与真实服务端世界。技能和工具改动需同步检查示例，契约变更后用 `.\gradlew.bat generateBuilderCatalog` 更新快照。

## 配置

游戏目录中的 `config/agentcraft-common.toml`，开发环境在 `run/config/`。下面是常用默认值，实际服务端容量与归档开关以同步后的任务为准。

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
claimLeaseSeconds   = 300    # 认领租约，无在途事务时过期释放
globalBlocksPerTick = 4096   # 全服每 tick 写入总预算，在各队列间公平轮转
[limits]
maxConcurrentAgents = 3          # 每个客户端可保留的代理身份，范围 1–16
maxLocalVoxelsPerAgent = 300000  # 单个本地草稿格数
maxLoadedWorldBlocks = 400000    # 单次服务器世界读取上限
maxPendingSubmitBlocks = 200000  # 单任务差量上限
writeBudgetMs = 20               # 每 tick 写入时间预算，不含所有服务器工作
```

## 升级和恢复

- **存储**　服务端的 `<世界目录>/config/agentcraft/memory/` 包含 `world.id`、`tasks/`、`blocks/`、`journal-v2/` 和 `selections.json`。客户端 `config/agentcraft/` 下的 `agents-v2/` 按世界与玩家区分身份，`drafts/` 和 `intents/` 保存草稿与构件记录。预览位于 `agentcraft-captures/<taskId>/<regionId>/`。
- **旧档**　停写后用 `python -m tools.builder legacy <旧memory目录> --out <全新报告目录>` 备份和只读查看。无世界标识的记录不会自动归属当前世界。旧档缺少的前镜像、属性和删除信息保留为未知。回退前排空事务，保存新日志，并使用与旧版匹配的世界和配置备份。
- **持久性**　`durable=true` 确认归档和任务版本指针已发布。区块的实际存盘时间由 Minecraft 控制，`worldSaved` 返回 `UNKNOWN`。关掉归档时只能确认 `APPLIED` 与内存读回，缺失历史的项目无法完成归档验收。回滚须先预演 `revert`，核对变更与冲突后带 `previewHash` 和 `confirm=true` 重新提交。方块实体中的物品等内容无法靠方块图恢复，系统会拦截直接改写。

## 常见问题

| 现象 | 处理 |
|---|---|
| 连不上端口或无法加入服务器 | 核对两端 Mod 版本、客户端监听日志、端口和令牌。模组无需模型 API Key |
| `held=false` 或无选区 | 注册模式检查 `agentId`、源项目与认领状态。手杖模式等任务同步后确认根区和当前子区 |
| `NO_CHANGE`、`BUSY`、`SPLIT_REQUIRED` | 空差量不增版。暂时占用按 `retryAfterMs` 等待，超过空队列容量须拆分区域。`force` 无法增加容量 |
| 超时、断线、`PARTIAL` 或 `UNKNOWN` | 保留草稿，按 `requestId` 查 `get_request_result`，按 `commitId` 查本批。缺片时用 `resend_missing`。核对现场与日志后再决定是否续写。避免重发整批 |
| 权限或范围变化、过期认领 | 用 `export_draft` 导出冻结差量。原租约失效且事务未完时只能按原范围复认领。默认租期 300 秒，按返回时长提前续租 |
| `INCOMPLETE` 或 `FAIL` | 查缺失区域、接口、未加载列、预算和冲突样本。补足必查覆盖后复核。`load_world` 只影响服务端，客户端预览仍依赖视距 |

在独立存档先试建。重要世界请先备份，尤其要核对清除、替换和回滚范围。详见[恢复手册](Agent-plugins/minecraft-builder/skills/minecraft-builder/references/recovery.md)。

## 许可

[MIT](LICENSE)。

- 本项目不包含 Minecraft / NeoForge 的代码或素材，二者的使用遵循各自条款。
- 建造照片由本地软件渲染生成，只使用方块调色板，不使用 Mojang 贴图资源。
