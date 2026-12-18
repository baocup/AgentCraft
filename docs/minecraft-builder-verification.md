# Minecraft Builder 实施与验收记录

2026-12-18 · [修改方案](minecraft-builder-improvement-plan.md) · [工具定义](minecraft-builder-tools.md) · [执行器手册](../tools/README.md)

**适用范围**　AgentCraft `0.1.0-alpha.10`，Minecraft 1.21.1，NeoForge 21.1.265，JDK 21，技能插件 2.0.0。Mod 网络协议升至 `2`，客户端与服务端须匹配，升级与回退前先排空在途提交并备份世界、旧配置和草稿。旧存储只读备份与导出，不会自动并入新世界。

**验收边界**　验证使用独立的 NeoForge GameTest 世界、临时目录和本机历史样本。未进入玩家正在使用的客户端，未改写原存档、历史样本和个人技能目录。服务端事务、游戏方块与碰撞使用真实实现。跨层测试用无界面客户端适配器替代窗口、键鼠、实际网络连接和图形线程。实际 GUI、多机联机体验、真人步行和相同条件下的模型任务成本仍需单独验证。

## 分批交付与回归

| 方案 | 项目内实现 | 核查要点 |
|---|---|---|
| A · 技能和工具 | [唯一技能源](../Agent-plugins/minecraft-builder/skills/minecraft-builder/SKILL.md)、安装指纹、按需参考与三种首次施工示例，[本地执行器](../tools/builder/) | 安装保护、示例参数、回执投影与失败保真、按事务轮询、续租、固定机位拼图、离线计量 |
| B · 请求和验收 | [主线程队列](../src/main/java/baocup/builder/client/RequestQueue.java)、[草稿](../src/main/java/baocup/builder/client/Draft.java)、[项目清单](../src/main/java/baocup/builder/agent/ProjectReview.java)、统一 MCP 错误与 Schema | 64、65、129 条请求，超时取消与结果查询，同值覆写，空气不能连桥，纯删仍受限，动态禁建、过期租约、零覆盖、截断、无关认领和清单并发变更 |
| C · 提交和恢复 | [事务协调器](../src/main/java/baocup/builder/agent/CommitCoordinator.java)、[写前日志](../src/main/java/baocup/builder/memory/BuildJournal.java)、世界隔离、全量归档指纹、分页恢复、双向回滚 | 同号回执错区或错版、拒收与写入矛盾、缺片和重复分片，检查点中断，文件写入与替换故障，已生成归档但未发布指针，归档损坏、关闭归档、提交后继续编辑、分页间变版与玩家改建 |
| D · 地形和可达性 | [地形勘测](../src/main/java/baocup/builder/agent/TerrainSurvey.java)、[支撑](../src/main/java/baocup/builder/agent/StructureCheck.java)、[通行](../src/main/java/baocup/builder/agent/Walkability.java)、[属性与净空](../src/main/java/baocup/builder/agent/ArchiveChecks.java)、[世界预览](../src/main/java/baocup/builder/agent/VisualRenderer.java) | 树冠、含水实体、熔岩、地下空洞、直跑和折返、螺旋梯、门与梯顶、缺桥面、家具操作面、相机穿模、半砖与楼梯轮廓、地形实际命中和缺样降级 |
| E · 生成复用 | [组合构件](../tools/builder/geometry.py)、[跨区桥面](../tools/examples/crossing.json)、[庭院](../tools/examples/courtyard.json) | 种子、旋转、材料、地形依赖、端口和占用检查，坏缓存重算，已确认区域及坐标不得静默省略，未变区零写入，完成后全范围读回 |

**状态含义**　`ARCHIVED` 和 `durable=true` 说明方块归档及版本指针已发布。Minecraft 区块何时写盘仍为 `worldSaved=UNKNOWN`。禁用归档时可确认 `APPLIED` 与世界读回，执行器最终返回 `INCOMPLETE`。`PARTIAL`、`UNKNOWN` 或失联都保留现场，禁止用上批的成功回执推进本批。`repair` 只列差异，`revert` 预演后须带相同 `previewHash` 确认，实际写入前再次核验前镜像、范围、维度、租约和禁建。方块图不含物品栏等方块实体数据，直接改写已有方块实体会被拦截。

## 可复现的隔离场景

| 场景 | 操作与断言 |
|---|---|
| 首次建造 | 手杖单人、不持杖注册、两个不同注册身份分别提交。已写 8 格的子区在根区上显示去重后的子树占用，重复同步同一根区不重置子树。提交期间切区、改根区和释放认领被拒绝 |
| 暂存 → 纯删 → 拒收 → 重试 → 切区 | 道路四机位审图后写 8 格。提交纯删时插入外部修改，得到 `WORLD_CONFLICT`，恢复现场并确认重试 1 格，再写东区 8 格。共 17 次写入、4 笔回执、3 个版本，释放认领后复核接口和全程往返 |
| 双桥增量 | 两区首版各 30 格。只改西段材料，重算 `west/left`，西段写 18 格，东段写 0 格。累计写 78 格、3 个版本，东段保留已确认版本，跨区路线及接口通过 |
| 庭院实用性 | 6 个部件生成 751 个触及坐标，含 34 格显式空气。逐格读回、对账，检查入口至床、箱子、工作台、熔炉及塔楼三个楼层站位的往返。草稿和落地各检查 7 个目标，重开执行器再做一次只读复核 |
| 恢复与冲突 | 4,800 格事务在写至 4,096 格后重建协调器，按清单复核全批并还原丢失的已写位置。故障注入模拟存储失败，不实际填满磁盘。另在回滚确认读取现场后、后台编码完成前替换一格，整笔拒收、版本不变、玩家改动保留 |

[Java 回归](../src/regression/java/baocup/builder/client/)覆盖协议与故障注入。[游戏场景](../src/gametest/java/baocup/builder/)使用隔离服务器。[跨层夹具](../src/runnerTest/java/baocup/builder/agent/RunnerGameTests.java)为每个场景启动临时授权回环端口、Python 进程和独立存储，结果留在 `build/game-test-world/integration-*/`。原始回执含坐标与本地路径，不应作为匿名指标共享。

## 云冠山城回放

只读历史记录，不打开或修复玩家存档。用限制对象类型的[本地转换器](../tools/tests/ridge_fixture.py)读取既有 `actual.pkl`、`staged0–2.pkl`、`terrain.pkl` 和可选的 `surround.pkl`，输出 TSV 与覆盖统计。[山城用例](../src/ridge/java/baocup/builder/RidgeGameTests.java)在已记录的三个读回盒中运行与游戏相同的碰撞和通行代码。读回范围外一律按未知处理。旧样本只有方块 ID，其中 11,355 处使用相同 ID 的设计属性补齐方向等信息，无法据此独立确认实建属性。

| 检查 | 结果与限制 |
|---|---|
| 坐标覆盖 | 读回记录 196,837 格，分区计划 176,517 格。计划内 139,663 格非空气 ID 一致，3 格 ID 有差异，16,889 格清除位置无冲突，另有 19,962 个计划坐标在读回范围外。覆盖范围内未发现计划非空气缺失 |
| 具体差异 | `(-121,125,-307)`、`(-121,125,-271)` 计划泥土，读回草方块。`(-158,124,-240)` 计划石砖楼梯，读回磨制闪长岩。记录未证实差异的发生时间和原因，未自动覆盖 |
| 主路线 | 山脚 `(-155,70,-99)` 往返城门 `(-155,117,-160)` 各 62 个站位。经城门和区界 `(-155,121,-225)` 到观景层 `(-161,179,-298)`，禁跳往返各 280，允许跳跃各 278，长度均含端点。近路使用跳跃，绕行路线证明跳跃可选 |
| 交互与覆盖 | 按记录识别的 82 处床旁、箱子、工作台与熔炉操作点可往返。搜索边缘涉及 19 个未覆盖区块，已找到的路径无须经过未知位置。未枚举全部开放房间或证明整个选区可达 |
| 四机位 | 远景、入口、庭院、山脊各 1280×800，世界模式棋盘占位像素为 0。仅画图时在读回盒外使用周围记录、原计划和按高程补绘的 38,688 列坡面，共补绘 64,477 格。3,685 列未知高程不推断，补绘不参与通行。图片使用方块轮廓和程序配色，照明和实体有简化 |

回放产物位于 `build/reports/builder/` 下。`ridge-counts.json` 为覆盖统计，`ridge-access.json` 保留双向路径，`ridge-interactions.json` 保留逐点检查，`ridge-views.txt` 和 `ridge-preview.png` 对应相机报告与拼图。这里的路线通过不能代替整个山城的版本对账、真人步行或美术盲评。

## 成本与覆盖的口径

工具集快照 `ef68f8d982a4582edb8abcde393cf532ae61dc395a9edee06131bda0abe78004`，技能目录指纹 `1d3c09fbf44579daeaae7accbacf8552793e86cc7cc680942be2dc48c33a1c5a`。加载主入口按 `tiktoken 0.14.0` 的 `o200k_base` 计为 **706 token**，含头部说明，低于 1,200 的目标。安装校验使用 `build/skill-preview/` 的临时副本。

### 历史样本的离线文本投影

| 成功样本 | 紧凑原文 | 执行器投影 |
|---|---:|---:|
| 地形 `terrain.json` | 6,410 | 322 |
| 校验 `val2.json` | 612 | 58 |
| 预览 `world.json` | 1,939 | 50 |
| 状态 `end-get_build_status.json` | 72 | 33 |
| 审查 `end-review_build.json` | 216 | 56 |
| 对账 `end-reconcile.json` | 66 | 33 |
| **合计** | **9,315** | **552** |

离线文本估算减少 **8,763 token，约 94.07%**。这里保留了实际执行器的风险信号和报告引用规则，与方案附录中的示意白名单略有差异。`replay.json` 逐项列出原文、摘要、字节数、删减字段和遗漏信号。六份成功样本为 `losslessSignals=true`，失败保真另有注入拒收、缺片、截断、未加载、缺档和机位降级的回归。该比例不涵盖模型输入历史、生成代码、缓存、图片或整场施工费用。

### 本轮协议与集成实测

普通构建通过 **175 项 Java 回归**，校验 49 个工具、521 条 Schema 规则及全部技能示例。Python 37 项、Node 4 项和 NeoForge 23 项游戏测试均通过。游戏测试含 19 项基础场景、3 项跨层施工和 1 项山城回放。发行包 `agentcraft-0.1.0-alpha.10.jar` 的 SHA-256 为 `490967d3413419ae48ffe07c6fc395d09537e93a7e4cecf0d43f4d339a555d3b`，压缩条目校验通过，未混入测试类和测试结构。

道路场景额外用 `detail=summary` 抽取 Java 实际回执。按同一词表计，完成状态 **92 / 120**、8 格草稿校验 **172 / 250**、75 列地形勘测 **397 / 500**，斜杠后为本例断言的上限。包含返回的事务编号或详情引用，坐标、编号和异常数量会影响长度。这组数字与前表的历史 JSON 离线投影分开统计。

| 真实服务端场景 | HTTP 次数 | 确认写入坐标数 | 原图数 | 各会话累计用时 | 单事务单 tick 峰值 | 故障与核验 |
|---|---:|---:|---:|---:|---:|---|
| 道路与纯删 | 197 | 17 | 12 | 25.40 s | 14.473 ms | 1 次外部改动，同笔拒收出现 2 条冲突回执，重试后两区通过 |
| 双桥增量 | 157 | 78 | 3 | 11.85 s | 14.621 ms | 无错误，第二版只改西段，两个分区均读回 30 格 |
| 带家具庭院 | 71 | 751 | 5 | 6.30 s | 13.961 ms | 7 个目标通过，额外设在实心城墙内的目标按预期返回 `BLOCKED` 并生成局部图 |

每行仅为一次隔离测试。HTTP 包含握手、工具发现、轮询、重试和单独复核。确认写入按事务累计，含重复修订和显式空气。原图均为 1024×640，包含局部取证。用时按各次命令起点至末条回执相加，探测会话与施工会话可能重叠。峰值覆盖该笔事务在服务端的一次调度，含终态发布，不含整帧其他工作、异步 I/O 等待时长或网络往返。计时修订随普通任务保存刷新，突然关服可能只保留终帧计数和此前的耗时。

这三组经临时回环 HTTP 和无界面适配器执行，未测图形客户端的排队耗时。轮询次数和耗时随启动、机器负载及调度变化。输出 `runner-meter.json`、`bridge-meter.json`、`courtyard-meter.json` 的 `host` 均为空。它们可用来复核工具行为，不能推算模型请求数、服务端整体帧率或稳定的性能上限。

### 完整任务的后续对照

1. 从同一种子、选区和相同加载范围分出独立世界副本，固定模型、推理档、任务与画质。基线、仅 A、A+B+C、全部改造每组至少五次，冷缓存、热缓存、无法控制的缓存分开统计。`--group` 和 `--cache` 是计量标签，实际代码版本与缓存条件需按试验安排固定。
2. 每次独立试验生成一个匿名 UUID，所有暂停、续跑、失败与验收命令使用相同 `--run-id`，宿主的模型记录用同一关联号。记录未缓存输入、缓存命中率、输出、最长轮次、模型请求数、图像数、审图轮数与人工质量结果。`meter` 保留各次结果、中位数和范围，无宿主记录时 `host=null`。
3. 保持必查范围、版本、接口、稳定属性、净空、交互点与往返路线一致，使用相同机位做盲评。失败及重试计入试验成本。本次没有这四组完整任务和独立盲评数据，无法判定模型请求数、输入、未缓存输入和输出的降幅目标。

## 复现步骤

在项目根目录使用 PowerShell。常规检查只需 Java、Node 和 Python 依赖，Git 仓库不分发私人样本。首次 Gradle 构建需下载依赖，已有缓存可附加 `--offline`。`build/` 可能含仅存的实建记录，执行清理任务前须单独备份。

```powershell
python -m pip install -r tools/requirements.txt
node --test Agent-plugins/minecraft-builder/test.js
node Agent-plugins/minecraft-builder/install-skill.js --dest build/skill-preview
node Agent-plugins/minecraft-builder/install-skill.js --dest build/skill-preview --check
python -X utf8 -m unittest discover -s tools/tests
python -X utf8 -m tools.builder plan tools/examples/crossing.json
python -X utf8 -m tools.builder plan tools/examples/courtyard.json
.\gradlew.bat build
.\gradlew.bat -PbuilderGameTests -PbuilderRunner runGameTestServer
```

本机存在原始山城记录时，再增加以下回放。只有可信的本机历史文件适合作为夹具。转换器只接受由内置值组成的样本，文件保持只读。

```powershell
python -X utf8 -m tools.builder replay build/ridgefort1218 --out build/reports/builder/replay.json
python -X utf8 -m tools.tests.ridge_fixture build/ridgefort1218
.\gradlew.bat -PbuilderGameTests -PbuilderRunner -PbuilderRidge runGameTestServer
python -X utf8 -m tools.builder montage build/reports/builder/ridge/ridge-overview.png build/reports/builder/ridge/ridge-entry.png build/reports/builder/ridge/ridge-court.png build/reports/builder/ridge/ridge-ridge.png --out build/reports/builder/ridge-preview.png
```

确认最近一次带 `-PbuilderRunner` 的运行全部通过后，在项目根目录复算三组指标。脚本按各场景最近生成的 `verified.json` 定位工作目录。若本次运行中途失败，旧目录可能仍在，不能将其作为本次结果。缺少词表时，摘要 token 数留空。

```powershell
foreach ($scenario in 'runner','bridge','courtyard') {
    $file = Get-ChildItem -Path "build/game-test-world/integration-*/$scenario/verified.json" -File |
        Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1
    if (-not $file) { throw "Missing verification for $scenario" }
    $dir = $file.DirectoryName
    $report = "build/reports/builder/$scenario-meter.json"
    python -X utf8 -m tools.builder meter "$dir/metrics.jsonl" --out $report | Out-Null
    if ($LASTEXITCODE) { throw "Meter failed for $scenario" }
    $run = (Get-Content -LiteralPath $report -Raw -Encoding UTF8 | ConvertFrom-Json)[0].runs[0]
    [pscustomobject]@{
        Scenario = $scenario
        Calls = $run.calls
        Errors = $run.errors
        Photos = $run.photos
        Writes = $run.mod.observedWriteCount
        WallMs = $run.wallMs
        PeakTickMicros = $run.mod.peakTickMicros
    } | Format-Table
    if ($scenario -eq 'runner') {
        (Get-Content -LiteralPath "$dir/summary.json" -Raw -Encoding UTF8 | ConvertFrom-Json).sizes
    }
}
```

检查发行包时用 `jar tf build/libs/agentcraft-0.1.0-alpha.10.jar` 查看条目。`GameTests`、`RunnerClient`、`BuilderRegression`、`CatalogSnapshot` 和测试结构 `empty.nbt` 应全部缺席。新版本网络连接由 NeoForge 校验协议，已有世界的备份与回退见[项目首页](../README.md#升级和恢复)。
