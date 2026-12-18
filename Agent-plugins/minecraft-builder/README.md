# Minecraft builder for DeepSeek Harness

The bundle registers the [minecraft-builder skill](skills/minecraft-builder/SKILL.md) and a Streamable HTTP connection to the running Minecraft client's MCP endpoint. The game client and server must use matching AgentCraft releases. Version 0.1.0-alpha.10 uses network protocol 2. See the [generated catalog](../../docs/minecraft-builder-tools.md) and the [project guide](../../README.md).

## Install and verify

In the Web GUI, choose **Plugins → Add plugin**, select the absolute path to this directory and enable **Minecraft builder** for the intended profile. Open the client with `[mcp] mcpEnabled = true` in `config/agentcraft-common.toml`. Check the listening address in the game log. Each client needs a separate port and plugin row. The MCP manager retries connections when Minecraft restarts.

Call `mcp__minecraft_builder__get_capabilities` to inspect protocol, tool fingerprint, limits and summary support. `get_context` confirms the current world, project, task, dimension, region and revision. Ask for `get_tool_help` for one definition at a time. `tools/list` includes the full schema by default and accepts `detail=summary` for deferred discovery.

| Configuration field | Default | Purpose |
|---|---|---|
| `url` | `http://127.0.0.1:8765/mcp` | Client endpoint |
| `serverName` | `minecraft_builder` | Namespace for `mcp__<serverName>__<tool>` |
| `token` | unset | Bearer token matching the client's `mcpToken` |
| `headers` | unset | Request headers. A supplied Authorization header takes precedence |
| `startupTimeoutMs` | `15000` | Initial connection and tool discovery |
| `toolCallTimeoutMs` | `120000` | Harness timeout for one request |

The plugin reads `MINECRAFT_MCP_URL` and `MINECRAFT_MCP_TOKEN` if the corresponding fields are unset. The manager can resolve `${credential:MINECRAFT_MCP_TOKEN}` through the credential provider.

## Build and verify

Use the wand to select a root region. With the wand held, omit `agentId` for a [single building](skills/minecraft-builder/examples/02_build_house.json). After a player has selected a project, [registration](skills/minecraft-builder/examples/04_registered.json) can also use the last selection with the wand put away. Keep using the returned `agentId`, claim a region and wait for `ACTIVE`. Renew queued and active leases before they expire. An unresolved transaction reserves its area until reviewed.

The client defaults to three registered agents, configurable from 1 to 16. The [two-agent example](skills/minecraft-builder/examples/03_multi_agent_partition.json) uses non-overlapping claims in the same project. Each claim creates or reuses a first-level region with room for a second level. The coordinator records every expected region and crossing with `set_project_plan`. To update the plan, inspect `list_regions.planId` and pass the reviewed value as `expectedPlanId`.

Validate a fixed revision, check access in the draft and inspect world previews. `submit_build` starts a transaction. Wait for that `commitId`, verify the new version and archive policy, then read back stable block states and explicit clearances before marking a region complete. On timeout, inspect the original request and transaction. Use `review_build` for the recorded plan and `check_access` for walkability and interactions. Completed regions remain reviewable after claims are released. The game writes PNG files to `agentcraft-captures/<taskId>/<regionId>/`. Final visual review is manual.

## Skill source and tests

Edit [skills/minecraft-builder](skills/minecraft-builder/) and reload the plugin. Activation adds the package version and a SHA-256 fingerprint. For a standalone installation, use the same source and point `--dest` at the parent directory for installed skills. A changed or unmanaged installation is preserved unless `--replace` is explicitly requested. Replacement creates a backup.

```shell
node install-skill.js --fingerprint
node install-skill.js --dest /path/to/skills
node install-skill.js --dest /path/to/skills --check
node --test test.js
```

The [Python runner](../../tools/README.md) lives in the repository and is optional. It handles incremental generation, lease renewal, previews, transaction recovery and readback.
