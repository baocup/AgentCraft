# 分区与验收

手杖右键打开面板，选择根区后左键点两角。持杖模式省略 agentId。在游戏里事先选过根区的玩家可以放下手杖，注册代理会由服务端核对该玩家在当前世界的项目。没有有效项目时先完成选区。注册后核对 agentId、taskId、projectId、worldId 与 rootBounds，后续不要混用手杖路由。

一个客户端默认最多 3 个注册代理，配置范围 1–16。每个代理用稳定且不同的名字，`claim_bounds` 认领不重叠范围后会聚焦一级区，内层可再建二级区。WAITING 时定期查 `renew_claim`，状态变为 ACTIVE 再施工。按实际租期提前续租，默认 300 秒，可每 35 秒心跳。已有活跃代理的项目先核对 `list_agents`、`list_claims`、`list_regions` 和已登记项目，避免覆盖别人的计划。

由项目负责人维护一次完整的 `set_project_plan`。每个区域记录 taskId、regionId、version，规划时可先用 0 跟随已确认区域版本，最终用确切版本固定。接口用相邻的脚底站位 `from` 和 `to`，指明 fromRegion、toRegion、maxStep。独立建筑才设 independent。修改前核实 list_regions 的 planId，将原值作为 expectedPlanId 提交，遇到 PLAN_CHANGED 重新核对完整范围。保留更新后返回的 planId，审查时同时传 projectId 和 planId。见 [双代理示例](../examples/03_multi_agent_partition.json)。

阶段交接只传本段所需的以下信息，原始表格与坐标存文件。示例中的数值和引用须换成实测值。

```json
{"projectId":"…","taskId":"…","regionId":"…","version":0,"revision":0,"bounds":[0,63,0,5,72,6],"interface":[[5,65,3],[6,65,3]],"style":"石拱","seed":42,"palette":"palette.json","terrain":"terrain.json","checks":["双向通行","箱盖净空"],"openIssues":[]}
```

每区先通过局部检查、提交、读回和对账，再标 DONE/100。最终 `check_access(mode=world)` 从同一入口检查所有目标，可用 `{"pos":[x,y,z],"kind":"chest"}` 声明交互，支持 bed、chest、crafting_table、furnace。封闭装饰空间需在清单中明确 exempt。默认不跳跃，可手动开启木门，可攀梯，禁用游泳。检查 oneWay、blocker、reason 和覆盖。usesJump 表示选定路线实际使用跳跃，requiresJump 需要禁跳复核，jumpRequirement=UNKNOWN 表示证据不足。通行失败时用最近站位朝阻塞坐标取景，世界验收传 includeDraft=false，避免叠加草稿。项目审查与通路检查分别执行。释放后的区域仍可通过已登记项目和版本核查。
