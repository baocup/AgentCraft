import { createHash } from 'node:crypto'
import { readFileSync, readdirSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { join } from 'node:path'

export const source = fileURLToPath(new URL('./skills/minecraft-builder/', import.meta.url))
export const version = JSON.parse(readFileSync(new URL('./package.json', import.meta.url), 'utf8')).version
export const marker = 'skill-manifest.json'

export function normalizedText(file) {
  return readFileSync(file, 'utf8').replace(/^\uFEFF/, '').replace(/\r\n?/g, '\n')
}

function list(folder, prefix = '') {
  const files = []
  for (const entry of readdirSync(folder, { withFileTypes: true })) {
    const relative = prefix + entry.name
    if (relative === marker) continue
    if (entry.isSymbolicLink()) throw new Error('技能目录中有未跟随的符号链接 ' + relative)
    if (entry.isDirectory()) files.push(...list(join(folder, entry.name), relative + '/'))
    else if (entry.isFile()) files.push(relative)
  }
  return files.sort()
}

function sha256(value) {
  return createHash('sha256').update(value, 'utf8').digest('hex')
}

export function fingerprint(folder = source) {
  const files = Object.fromEntries(list(folder).map(file => [file, sha256(normalizedText(join(folder, file)))]))
  return { name: 'minecraft-builder', version, sha256: sha256(JSON.stringify(files)), files }
}
