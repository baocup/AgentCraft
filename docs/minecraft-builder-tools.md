# Minecraft Builder 工具清单

适用版本 `0.1.0-alpha.10`，网络协议 `2`，MCP `2025-06-18`，共 49 个工具。完整参数和约束见 [JSON 清单](minecraft-builder-tools.json)，运行环境的实际限额与归档状态以 `get_capabilities` 为准。

工具集 SHA-256 为 `ef68f8d982a4582edb8abcde393cf532ae61dc395a9edee06131bda0abe78004`。通过 `get_tool_help(name)` 按需查询单个定义。如需精简发现，可在 `tools/list` 的 params 中传 `detail=summary`。

| 工具 | 只读 | 必填参数 | 用途 |
|---|---|---|---|
| `read_state` | 是 | — | 查看本地草稿、材料和范围，可按 region 取坐标。 |
| `list_materials` | 是 | — | 按关键词或分页查询材料与物理属性。 |
| `place_blocks` | 否 | `blocks` | 按绝对坐标四元组或五元组暂存本地方块。检查 rejected 后再提交。 |
| `draw_shape` | 否 | `region`, `block` | 在 region 内使用 where 数学谓词或快捷 shape 建模。语法见 get_tool_help。 |
| `remove_blocks` | 否 | — | 删除本地体素，scope=world 时读取实际方块并提交清除。 |
| `capture` | 否 | — | 按指定机位渲染预览。mode=world 叠加地形，返回图片路径和覆盖信息。 |
| `agent_register` | 否 | — | 注册并绑定服务器确认的玩家项目，后续携带 agentId 并先 claim_bounds。并发上限见 get_capabilities。 |
| `agent_heartbeat` | 否 | `agentId` | Agent 心跳：刷新活跃时间，并在已认领时顺带续租（等价 renew_claim）。按 leaseSeconds 提前续租。无在途事务时过期释放，排队者可晋升。 |
| `agent_leave` | 否 | `agentId` | 注销 Agent：释放它的全部认领并晋升排队者，清掉本地会话。已提交到世界的方块保留，接手的 Agent 用 resume 载入继续建。还有未提交改动时会被拒绝，确要放弃传 force=true。 |
| `list_agents` | 是 | — | 列出全部在线 Agent：agentId / 名字 / taskId / claimId / 空闲秒数 / 本地格数 / 是否有未提交改动。用于多 Agent 协作时查看谁在建哪块、谁还占着空间。 |
| `claim_bounds` | 否 | `agentId`, `bounds` | 认领根区内的施工范围并聚焦一级子区。仅 ACTIVE 可写，记得续租。 |
| `renew_claim` | 否 | `agentId` | 续租认领（心跳）。返回 state / queuePosition / leaseSecondsLeft；排队中的认领同样要续租，否则会被判死释放。认领已被回收时报错，需重新 claim_bounds。 |
| `release_claim` | 否 | `agentId` | 释放认领，把空间让给排队者（立即晋升）。已提交的方块留在世界里；建完一个区域务必释放，否则别的 Agent 只能一直排队。 |
| `list_claims` | 是 | — | 列出全部认领与排队情况：claimId / agentId / taskId / bounds / state(ACTIVE\|WAITING) / queuePosition / 租约剩余秒数。用于判断空间是否空闲、前面排了几个人。 |
| `get_context` | 是 | — | 读取当前身份、世界、项目、选区、版本和草稿状态。 |
| `list_regions` | 是 | — | 列出根建造区与所有递归细分区（名称、描述、parentId、状态、进度、边界），并返回 activeRegionId。 |
| `create_region` | 否 | `name`, `bounds` | 在父区域内创建细分区；bounds 必须完整位于父区域。默认聚焦新区域，后续建模只载入它。嵌套最多 2 层：根区→一级子区（L1）→二级子区（L2），二级子区不能再创建子区（会被拒绝）。claim_bounds 已自动建好一级子区，通常只需在其下再划二级子区。focus=true 会切换聚焦并卸载旧区本地会话：有未提交增量时会被拒绝，先提交并按 commitId 确认终态再建下一区；只想登记区域不切聚焦就传 focus=false。 |
| `update_region` | 否 | — | 更新区域名称、描述、PLANNED/IN_PROGRESS/DONE 状态、0..100 进度；也可调整非根区域 bounds。根区（root）玩家专属：agent 不能修改根区的任何字段，只能改一级/二级子区。 |
| `focus_region` | 否 | — | 聚焦一个区域并建立独立局部体素会话；不会加载整个根工程。可直接从 A 区切到 B 区，不必先退出。退出聚焦回根建造区：传 id="root" 或 root=true。切换会卸载旧区的本地会话：有未提交增量时会被拒绝，正确顺序是submit_build 落盘 → get_build_status 等到 done → update_region 标 DONE/100 → 再切下一区；需保留未提交草稿并切换可传 force=true。回执带 previousRegionId 与 commitBusy 提示。 |
| `delete_region` | 否 | `id` | 删除一个非根区域及其全部后代；不会删除已经放入世界的方块。若删的是当前聚焦区或其祖先，聚焦会回退到父级并卸载本地会话：有未提交增量时会被拒绝，先 submit_build 或 clear_local(force=true) 明确放弃。 |
| `list_forbidden_zones` | 是 | — | 列出所有独立禁建区；禁建区可以超出根建造区。 |
| `create_forbidden` | 否 | `bounds` | 创建独立禁建区。建模时过滤，服务端实际放置时再次强制拦截。 |
| `delete_forbidden` | 否 | `id` | 按 id 删除禁建区。 |
| `validate_build` | 是 | — | 提交前确定性校验局部体素：区域/禁建区、预期包围盒、X/Z 镜像对称、连通分量与孤立方块；建筑学校验额外查悬空（floatingBlocks + floatingSamples 给出可修坐标）；度量层返回 development（土地开发率 developmentRate/regionDevelopmentRate + 构件完整度 componentCounts/hasWall/hasRoof/hasFloor），取代裸覆盖率。发现错位、悬空或方向问题时先按可修坐标修正，不要直接提交。 |
| `request_bounds` | 否 | `bounds` | 带 agentId 时等价于 claim_bounds：在玩家总根区下认领一块空间并自动建一级子区聚焦（根区玩家专属、agent 不能改）。不带 agentId 是玩家单人手杖链路：设定手杖根建造范围（绝对世界坐标），写回物品并刷新选区，成功返回 approved=true 与生效 bounds；status=pending 说明还没同步完，稍后用 get_context 复查。agent 要施工请用 claim_bounds 认领总根区内的一级子区，不要试图改根区。 |
| `survey_terrain` | 是 | — | 按范围勘测地表、坡度和风险。显式 step 优先，预算调粗见 actualStep。 |
| `read_world` | 是 | — | 分页读取真实世界。hasMore 时续传 nextCursor，可选完整状态和空气。 |
| `get_build_status` | 是 | — | 按 commitId 取本次状态。done、版本、归档和待写量必须同时符合预期。 |
| `resume` | 否 | — | 自动分页验证当前区域后整体装入。默认 archive，world 全高度扫描，auto 只在无归档时扫描。旧版本只读。 |
| `list_versions` | 是 | — | 列出该任务所有可回滚的归档版本与当前版本，回滚前先用它确认版本号。 |
| `revert` | 否 | — | 预演当前区域的双向差量，核查无冲突后带 confirm 与 previewHash 执行。 |
| `submit_build` | 否 | — | 冻结当前差量并分片发送，按返回的 commitId 查询终态。未确认前保留基线。 |
| `submit_admission` | 是 | — | 预检实际差量，超过容量须拆批，BUSY 按 retryAfterMs 等待。 |
| `review_build` | 是 | — | 核查已登记的项目清单、版本、区域完成状态与双向接口。仅 PASS 完整通过。 |
| `build_component` | 否 | `type` | 按绝对坐标生成构件。楼梯用 from/to，墙用 path，拱用 center=[x,y,z]，塔用 center=[x,z]。示例见 get_tool_help。 |
| `replay_intents` | 否 | — | 用原地形快照整体重放，跨版本须核对并传 expectedVersion。 |
| `ground_columns` | 是 | — | 单列精扫地表和基础支撑，不使用未知高度。 |
| `load_world` | 否 | — | 显式加载服务端区块，受体积与区块数限制。客户端预览仍受视距影响。 |
| `reconcile` | 是 | — | 按区域版本对账方块、属性和显式空气。offset 和 cursor 一同续页。修复仅预演。 |
| `clear_local` | 否 | — | 只清空当前本地草稿。存在未提交差量须 force=true，未确认事务不能清空。 |
| `get_capabilities` | 是 | — | 获取 Mod 协议、工具指纹、当前限额和归档状态。 |
| `get_tool_help` | 是 | `name` | 查看一个工具的完整参数与示例。 |
| `get_request_result` | 是 | `requestId` | 查询排队超时后已开始执行的请求。 |
| `get_report` | 是 | `detailRef` | 按 detailRef 分页读取同一任务的完整回执。 |
| `export_draft` | 是 | — | 分页导出本地差量，含删除和被冻结的改动。 |
| `resend_missing` | 否 | `commitId` | 核对服务端 RECEIVING 清单后仅补传缺失片。 |
| `resolve_commit` | 否 | `commitId`, `action` | 处置事务。cancel 仅取消写入前的事务，retry 复核后续写，close_partial 保留现场并终止续写。 |
| `set_project_plan` | 否 | `projectId`, `regions` | 保存预期区域和必接站位。version 是区域最后确认版本，0 绑定验收时已确认版本。 |
| `check_access` | 是 | `start`, `targets` | 按双脚站位检查往返路径或床、箱子、工作台、熔炉交互。默认世界碰撞，可选草稿叠加。 |

本页由 `gradlew generateBuilderCatalog` 生成，运行 `gradlew check` 校验一致性。
