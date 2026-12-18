# Minecraft Builder

[短入口](SKILL.md) 可直接导入支持技能的宿主。仓库维护源位于 `Agent-plugins/minecraft-builder/skills/minecraft-builder/`。安装脚本会写入 `skill-manifest.json`，用版本和 SHA-256 识别内容。独立安装还需配置本机 MCP。

```json
{"mcpServers":{"minecraft-builder":{"type":"http","url":"http://127.0.0.1:8765/mcp"}}}
```

玩家在世界中用外部建造手杖选好根区，单人保持手持即可直接读写。已有有效项目的玩家可放下手杖，由注册代理认领子区。请按 [握手](examples/01_handshake.json)、[持杖单栋](examples/02_build_house.json)、[放下手杖后注册](examples/04_registered.json)、[双代理](examples/03_multi_agent_partition.json) 顺序参考。示例是请求模板，必须逐步替换占位值、校验回执，再执行下一步。

按需查 [地形与构件](references/geometry.md)、[项目分区](references/projects.md)、[提交恢复](references/recovery.md) 与 [本地执行器](references/runner.md)。接口以当前服务的 `get_capabilities` 和 `get_tool_help` 为准。
