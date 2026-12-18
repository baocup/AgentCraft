# 提交、恢复与对账

每次只等待当前 `taskId + commitId`。保存提交前的 worldId、dimension、projectId、regionId、permissionVersion、version、revision、真实差量和预期写入数。确认本地的 `export_draft` 覆盖精确差量，包括纯删除。支持 clientCommitId 时可在发包前生成小写 UUID 并保存，以 commitId 传入。将按 y、x、z 排序的差量与前镜像各自计算 SHA-256，分别传 expectedDeltaHash、expectedWorldHash。每行采用 UTF-8 编码的 x,y,z,完整状态加换行符，属性按名称排序。读取快照到实际写入之间还会再查一次版本和权限。仅需拆批决策时才单独预检，`requestedBlocks` 传实际差量。

| 结果 | 后续动作 |
|---|---|
| NO_CHANGE | 对照基线与在途情况。没有新事务，也不会增版 |
| CANCELLED | 尚未执行的排队请求已取消。若有 requestId 且状态 UNKNOWN，先 `get_request_result` 查询原请求 |
| RECEIVING | 清单尚未收齐。核对事务后 `resend_missing(commitId)` 只补缺片 |
| ACCEPTED / APPLYING | 维持续租与任务身份，按重试间隔查同一事务，不依据其他批次的 DONE 切区 |
| APPLIED / ARCHIVED | 等待 done 为真，version 恰好增加 1，pendingWrites 为 0，writing 为假，written 等于总量。启用归档须 ARCHIVED 且 durable 为真。归档关闭时仅确认世界内存，worldSaved 未知 |
| BUSY / SPLIT_REQUIRED | BUSY 等 retryAfterMs 并核查前批。超过空队列容量应按区域拆分，force 不能增加容量 |
| REJECTED / PARTIAL / UNKNOWN | 查原事务和世界。只有明确拒收且 accepted=0 才能复核后重试。部分写入、缺少证据或冲突均先保留原始状态与导出差量 |

`resolve_commit` 的 cancel 只取消尚未落地的事务，retry 复核原日志后续写，close_partial 固定部分落地并停止续写。后两种都要先核实冲突和授权。切区 force 会保存草稿，`clear_local(force=true)` 会放弃本地改动。两者都不能绕过在途事务保护。

`resume` 在原任务当前区自动读取所有页，再整体换入。默认 archive，旧版本只读。归档缺失且明确需要真实世界时，使用 mode=world 按全高度扫描，超预算或未加载不得作为基线。构件重放要求原作用域及快照，跨版本核对后带 expectedVersion 与 expectedRevision。

`reconcile` 逐页传同一版本、regionId、offset 和 cursor。最后核对所有页的 checked 总和、archiveBlocks、unloaded、legacyBlocks、unknownProperties、wrongProperties、wrongMaterial、missing、clearanceConflicts。分页本身显示 INCOMPLETE，必须累计覆盖。自然变化单独报告。`repair=true` 仅预演。`revert(version)` 先看双向变化、冲突和 previewHash，经授权才用同一版本、confirm=true 和该 hash 确认，再按普通事务读回。

需要详细回执时用相同代理和任务 `get_report(detailRef,offset,limit)`，按 nextOffset 拼接 text 再解析 JSON。报告最长保留五分钟，身份或版本变化会失效。对旧工具集只串行等待，确认实际提交、版本推进、完成、持久策略和读回。结果不明时停写。
