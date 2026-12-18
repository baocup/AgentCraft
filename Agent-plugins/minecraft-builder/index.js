/**
 * Host half of the Minecraft builder bundle.
 *
 * Registers the `minecraft-builder` skill from the bundled `SKILL.md` and
 * contributes the game client's local MCP endpoint to the running
 * `mcp-manager` fleet, whose tools then appear as
 * `mcp__minecraft_builder__<tool>`.
 *
 * The row accepts an optional `config` mapping; every field is optional:
 * `url`, `serverName`, `token`, `headers`, `startupTimeoutMs`,
 * `toolCallTimeoutMs`. `${credential:...}` templates are resolved by
 * mcp-manager, so a token may stay in the credentials provider.
 */
import { fingerprint, normalizedText } from './skill-source.js'
import { fileURLToPath } from 'node:url'

/** Loader diagnostics name. */
export const name = 'minecraft-builder'

/** `skills` registers the skill; `mcpManager` contributes the MCP server. */
export const inject = ['skills', 'mcpManager']

const SKILL_FILE = new URL('./skills/minecraft-builder/SKILL.md', import.meta.url)
const SKILL_DIR = new URL('./skills/minecraft-builder/', import.meta.url)

const DEFAULT_URL = 'http://127.0.0.1:8765/mcp'
const DEFAULT_SERVER_NAME = 'minecraft_builder'
const DEFAULT_TOOL_CALL_TIMEOUT_MS = 120_000
const DEFAULT_STARTUP_TIMEOUT_MS = 15_000

/**
 * Keep retrying for many hours: the game usually starts after the harness, and
 * the manager's default budget would otherwise drop the tools after minutes.
 */
const RECONNECT = {
  enabled: true,
  initialDelayMs: 500,
  maxDelayMs: 30_000,
  maxAttempts: 2_000,
}

/** @param {unknown} value */
function asString(value) {
  return typeof value === 'string' && value.trim() !== '' ? value.trim() : undefined
}

/** @param {unknown} value */
function asNumber(value) {
  return typeof value === 'number' && Number.isFinite(value) && value > 0 ? value : undefined
}

/**
 * Split a skill document into its YAML frontmatter fields and body.
 * @param {string} text
 */
function parseFrontmatter(text) {
  const match = /^---\r?\n([\s\S]*?)\r?\n---\r?\n?/.exec(text)
  if (match === null) return { fields: /** @type {Record<string, string>} */ ({}), body: text }
  const fields = {}
  for (const line of match[1].split(/\r?\n/)) {
    const pair = /^([A-Za-z][\w-]*):\s*(.*)$/.exec(line)
    if (pair === null) continue
    let value = pair[2].trim()
    if (value.length > 1 && ((value.startsWith('"') && value.endsWith('"')) || (value.startsWith("'") && value.endsWith("'")))) {
      value = value.slice(1, -1)
    }
    fields[pair[1]] = value
  }
  return { fields, body: text.slice(match[0].length) }
}

/** The skill definition read from the bundled instruction file. */
function skillDefinition() {
  const text = normalizedText(SKILL_FILE)
  const release = fingerprint()
  const { fields, body } = parseFrontmatter(text)
  const definition = {
    name: asString(fields.name) ?? 'minecraft-builder',
    description: asString(fields.description)
      ?? 'Builds structures in a running Minecraft client through its local MCP server.',
    content: `技能 v${release.version} · SHA-256 ${release.sha256}\n\n${body.trimStart()}`,
    path: fileURLToPath(SKILL_FILE),
    source: 'runtime',
    resourceBase: { kind: 'directory', path: fileURLToPath(SKILL_DIR) },
    invocation: { modelInvocable: true, userInvocable: true },
  }
  const whenToUse = asString(fields.whenToUse)
  if (whenToUse !== undefined) definition.whenToUse = whenToUse
  return definition
}

/**
 * Build the mcp-manager entry for the game client's endpoint.
 * @param {Record<string, unknown>} options
 */
function mcpEntry(options) {
  const headers = {}
  if (options.headers !== null && typeof options.headers === 'object' && !Array.isArray(options.headers)) {
    for (const [key, value] of Object.entries(options.headers)) {
      if (typeof value === 'string') headers[key] = value
    }
  }
  const token = asString(options.token) ?? asString(process.env.MINECRAFT_MCP_TOKEN)
  if (token !== undefined && !Object.keys(headers).some((key) => key.toLowerCase() === 'authorization')) {
    headers.Authorization = `Bearer ${token}`
  }
  const entry = {
    transport: 'streamable-http',
    url: asString(options.url) ?? asString(process.env.MINECRAFT_MCP_URL) ?? DEFAULT_URL,
    startupTimeoutMs: asNumber(options.startupTimeoutMs) ?? DEFAULT_STARTUP_TIMEOUT_MS,
    toolCallTimeoutMs: asNumber(options.toolCallTimeoutMs) ?? DEFAULT_TOOL_CALL_TIMEOUT_MS,
  }
  if (Object.keys(headers).length > 0) entry.headers = headers
  return entry
}

/**
 * Contribute the MCP server, degrading to a plain entry when this build's
 * manager rejects per-server reconnect bounds.
 * @param {object} ctx
 * @param {string} serverName
 * @param {Record<string, unknown>} options
 */
function registerServer(ctx, serverName, options) {
  const entry = mcpEntry(options)
  try {
    return ctx.mcpManager.register(serverName, { ...entry, reconnect: RECONNECT })
  } catch {
    try {
      return ctx.mcpManager.register(serverName, entry)
    } catch (error) {
      console.warn(`[minecraft-builder] MCP server "${serverName}" was not registered: ${error?.message ?? error}`)
      return () => {}
    }
  }
}

/**
 * @param {object} ctx
 * @param {Record<string, unknown>} [config]
 */
export function apply(ctx, config = {}) {
  const options = config ?? {}
  const serverName = asString(options.serverName) ?? DEFAULT_SERVER_NAME

  ctx.effect(() => ctx.skills.register(skillDefinition()))
  ctx.effect(() => registerServer(ctx, serverName, options))
}
