# Minecraft builder plugin

Turns the bundled [`minecraft-builder`](./skills/minecraft-builder/SKILL.md) skill folder into a
DeepSeek Harness bundle: one plugin row registers the skill and contributes the running Minecraft
client's local MCP server to the harness, so the agent gets both the instructions and the tools
(`mcp__minecraft_builder__get_context`, `…__draw_shape`, `…__validate_build`, `…__submit_build`, and
the rest of the 40 builder tools, including the multi-agent ones: `agent_register`, `claim_bounds`,
`renew_claim`, `release_claim`, `list_claims`, `list_agents`, and the lead-agent acceptance tool
`review_build`). Several agents can build at the same time through one endpoint: each registers its
own `agentId`, claims a non-overlapping region, and queues (`wait=true`) when the space is taken.
Claims carry a lease, so a crashed agent never holds a region forever.

**The root region is player-owned.** The player selects one total root with the wand; each agent
inherits it read-only on `agent_register` and cannot modify it. `claim_bounds` claims a space inside
that root and auto-creates a focused level-1 sub-region (the root never changes); agents may
`create_region` a level-2 sub-region inside it, with nesting capped at two levels.

For a simple single-agent build, keep the wand held and omit `agentId`; this uses the current wand
task directly and skips registration and region claims. Register an agent when task isolation or
multi-agent coordination is needed.

**Multi-agent builds must partition.** With two or more registered agents, modeling directly in the
root region is rejected: each agent must `claim_bounds` a non-overlapping level-1 sub-region (auto-
created and focused) before building (`limits.requireSubregionsMultiAgent`, default on; single-agent
and wand paths are unaffected). When every sub-region is submitted, the lead agent runs `review_build` to
check neighbour seams, height misalignment and build quality across regions; it returns per-region
stats, seam samples with fixable coordinates, and a `pass` flag with actionable advice. The build is
only accepted once `pass=true`.

## What it adds

- **Skill `minecraft-builder`** — the full instruction body from
  [`SKILL.md`](./skills/minecraft-builder/SKILL.md), with `examples/` as its resource directory. The
  catalog copy (name, description, when-to-use) is parsed from that file's frontmatter. This bundled
  folder is the single source of truth for the skill; edit it here and reload the plugin.
- **MCP server `minecraft_builder`** — registered with the harness MCP manager on
  `http://127.0.0.1:8765/mcp` (Streamable HTTP), the endpoint the game client opens on
  `127.0.0.1:8765`. The manager owns reconnects, so closing the game keeps the skill and retries the
  connection; restarting the game does not need a harness restart.

## Requirements

- The game client is running with `[mcp] mcpEnabled = true` in `config/agentcraft-common.toml`
  (`run/config/` in a dev environment), and its log shows
  `[建造] 本地 MCP 已监听 http://127.0.0.1:8765/mcp`.
- The player holds the external build wand (`external_build_wand`). Tools act on the task bound to
  that wand; no tool takes a `taskId`.
- One client instance per port. With several clients running, give each its own `mcpPort` and point
  this row's `url` at the one the agent should drive.

## Configuration

The row accepts an optional `config` mapping; every field is optional:

| Field | Default | Meaning |
|---|---|---|
| `url` | `http://127.0.0.1:8765/mcp` | Client MCP endpoint |
| `serverName` | `minecraft_builder` | Tool namespace: `mcp__<serverName>__<tool>` |
| `token` | unset | Sent as `Authorization: Bearer <token>` when `mcpToken` is configured in the game |
| `headers` | unset | Extra request headers; merged before the token header |
| `startupTimeoutMs` | `15000` | Budget for the initial connect and tool sync |
| `toolCallTimeoutMs` | `120000` | Per-call budget, matching the game's `mcpToolTimeoutSeconds` default |

`MINECRAFT_MCP_URL` and `MINECRAFT_MCP_TOKEN` are read only when the matching config field is absent.
A token may also be written as the credential template `${credential:MINECRAFT_MCP_TOKEN}`, which
the MCP manager resolves through the credentials provider.

## Install

The bundle is a local directory. In the Web GUI, **Plugins** > **Add plugin** accepts a local
directory; the plugin manager tool installs it with the absolute path to this directory. The row
appears as **Minecraft builder** and can be enabled or disabled per profile.

## Verify

1. `Plugins` lists **Minecraft builder** and the row is enabled.
2. With the game running, a new session exposes `mcp__minecraft_builder__get_context`; calling it
   returns the current task, root bounds and focused region.
3. The session catalog lists the `minecraft-builder` skill, and loading it returns the bundled
   instructions.

## Files

| Path | Purpose |
|---|---|
| `index.js` | Host plugin: skill registration and MCP server contribution |
| `cordis.patch.yml` | Inserts the plugin row |
| `skills/minecraft-builder/` | Bundled copy of the skill instructions and examples |
| `locale/{en,zh}.json` | Plugin Manager title and description |
| `icon.svg` | Plugin icon |

## Limits

- The skill body is read once at activation; edit `SKILL.md` and reload the plugin to pick up
  changes.
- The MCP connection is bound to the client that owns the port. One harness row drives one client
  instance; add another plugin row for a second instance.
- Capture images are written by the game under `agentcraft-captures/`; the MCP reply carries paths, not
  image bytes.
