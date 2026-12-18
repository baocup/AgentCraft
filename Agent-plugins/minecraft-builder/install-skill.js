import { existsSync, lstatSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, renameSync, writeFileSync } from 'node:fs'
import { dirname, join, relative, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'
import { fingerprint, marker, normalizedText, source } from './skill-source.js'

function contained(parent, child) {
  const path = relative(parent, child)
  return path === '' || (path !== '..' && !path.startsWith('..' + sep) && resolve(parent, path) === child && !path.includes(':'))
}

export function install(folder, { replace = false, check = false } = {}) {
  if (!folder) throw new Error('用 --dest 指定技能父目录，例如 ~/.codex/skills 的完整路径')
  const input = realpathSync(source)
  const release = fingerprint(input)
  const base = resolve(folder)
  if (contained(input, base)) throw new Error('不能写入技能源目录')
  if (!check) mkdirSync(base, { recursive: true })
  const parent = existsSync(base) ? realpathSync(base) : base
  const target = join(parent, release.name)
  if (contained(input, target) || contained(target, input)) throw new Error('安装目录与源目录重叠')
  const output = { name: release.name, version: release.version, sha256: release.sha256, target }
  let previous
  if (existsSync(target)) {
    const stat = lstatSync(target)
    if (!stat.isDirectory() || stat.isSymbolicLink()) throw new Error('安装目标应为普通目录')
    try {
      previous = JSON.parse(readFileSync(join(target, marker), 'utf8'))
    } catch { /* 首次接管或没有有效的安装记录 */ }
    const current = fingerprint(target)
    if (current.sha256 === release.sha256 && previous?.sha256 === release.sha256
        && previous?.version === release.version && previous?.name === release.name
        && JSON.stringify(previous?.files) === JSON.stringify(release.files)) {
      return { ...output, status: 'current' }
    }
    if (!replace && previous?.sha256 !== current.sha256) {
      throw new Error('存在旧安装或本地定制，已保留。显式 --replace 会先备份原目录')
    }
  }
  if (check) throw new Error('安装缺失或与仓库指纹不一致')
  const staging = mkdtempSync(join(parent, '.minecraft-builder-staging-'))
  for (const file of Object.keys(release.files)) {
    const dest = join(staging, file)
    mkdirSync(dirname(dest), { recursive: true })
    writeFileSync(dest, normalizedText(join(input, file)), 'utf8')
  }
  writeFileSync(join(staging, marker), JSON.stringify(release, null, 2) + '\n', 'utf8')
  if (fingerprint(staging).sha256 !== release.sha256) throw new Error('临时安装指纹不一致，保留旧版')
  let backup
  if (existsSync(target)) {
    const archive = mkdtempSync(join(parent, '.minecraft-builder-backup-'))
    backup = join(archive, 'previous')
    if (realpathSync(target) !== target || !contained(parent, backup)) throw new Error('安装路径发生变化')
    renameSync(target, backup)
  }
  try {
    renameSync(staging, target)
  } catch (error) {
    if (backup && !existsSync(target)) renameSync(backup, target)
    throw error
  }
  return { ...output, status: 'installed', backup }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    const args = process.argv.slice(2)
    const dest = args.indexOf('--dest')
    if (args.length === 1 && args[0] === '--fingerprint') console.log(JSON.stringify(fingerprint()))
    else {
      if (dest < 0 || !args[dest+1] || args[dest+1].startsWith('--') ||
          args.some((arg, i) => i !== dest && i !== dest+1 && !['--check','--replace'].includes(arg))) {
        throw new Error('用法 node install-skill.js --fingerprint 或 --dest <技能父目录> [--check | --replace]')
      }
      console.log(JSON.stringify(install(args[dest+1], { check: args.includes('--check'), replace: args.includes('--replace') })))
    }
  } catch (error) {
    console.error(error.message)
    process.exitCode = 1
  }
}
