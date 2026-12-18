---
name: minecraft-builder
description: 通过本地 MCP 在运行中的 Minecraft 里勘测、建造、修改、预览和验收建筑。适用于用户要求在游戏选区施工、修复建筑、检查通路或使用外部建造手杖的任务。
---

# Minecraft Builder

先调 `get_capabilities`、`get_context`，核对协议、世界、维度、项目、任务、选区、禁建和版本。已载入的技能与定义无需回显。常规调用传 `detail=summary`，只查需要的 `get_tool_help(name)`。按缺失能力调整流程。

**权限**　只在用户授权范围内施工，坐标是绝对整数，边界含两端。持杖单人可省略 `agentId`。注册模式用 `agent_register` 绑定玩家已选项目，随后每次带返回的 `agentId`。先 `claim_bounds`，仅 ACTIVE 可写，排队和施工期间都要续租。权限、选区或维度改变就停写并 `export_draft`。不要替玩家扩大选区、移除禁区或清空未知内容。

**设计**　平地小改先读目标位置。复杂地形先粗勘再按足迹精扫，未知高度、地下风险、保护对象单独核实。用 `build_component`、`draw_shape`、`place_blocks` 暂存，检查拒收、截断和修订。显式 air 会删世界方块。多区先用 `set_project_plan` 登记各任务、区域和接口。仓库可用时优先复用 `python -m tools.builder` 处理坐标、轮询、对账与拼图，保留本地回执。

**提交**　同一修订做 `validate_build`，可游览区域做 `check_access(mode=draft)` 往返检查，审看 `capture(mode=world)` 和覆盖信息。核实保护与清除后，带 `expectedRevision`、`expectedVersion` 调 `submit_build`，按本笔 `commitId` 查 `get_build_status`。核对版本、done、剩余写入和归档策略。NO_CHANGE 不增版。BUSY 按提示等待，SPLIT_REQUIRED 分区。超时、拒收、部分落地或结果未知时保留草稿，先查原请求和事务，禁止盲目重发或换区。

**验收**　读回所有必查坐标、稳定属性和净空，核实 `reconcile` 各页。确认后才标记子区 DONE/100。最终复查世界通路、交互点、项目接口和外观。`review_build` 仅 PASS 算完整通过。说明缺样、降级、冲突与未验证项，交付版本、路线和图片引用。完成后释放认领。

按需查阅 [地形与构件](references/geometry.md)、[分区协作](references/projects.md)、[提交恢复](references/recovery.md)、[执行器和审图](references/runner.md)。安装指纹见同目录 `skill-manifest.json` 或插件入口。
