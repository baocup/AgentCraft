import assert from 'node:assert/strict'
import test from 'node:test'
import { existsSync, mkdirSync, mkdtempSync, writeFileSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { apply } from './index.js'
import { install } from './install-skill.js'
import { fingerprint, marker, source } from './skill-source.js'

const base = fileURLToPath(new URL('../../build/skill-tests/', import.meta.url))
mkdirSync(base, { recursive: true })

test('插件加载仓库版本并只注入短入口', () => {
  let skill, server, config
  apply({ effect: callback => callback(), skills: {register: value => { skill = value }},
    mcpManager: { register: (key, value) => { server = key; config = value } } },
    { url: 'http://127.0.0.1:8765/mcp', serverName: 'builder_test' })
  assert.equal(skill.name, 'minecraft-builder')
  assert.ok(skill.content.includes(fingerprint().sha256))
  assert.equal(skill.resourceBase.path, source)
  assert.ok(!skill.content.includes('---'))
  assert.ok(skill.content.length < 3000)
  assert.equal(server, 'builder_test')
  assert.equal(config.url, 'http://127.0.0.1:8765/mcp')
})

test('安装可重复且指纹可核对，定制版受到保护，显式升级有备份', () => {
  const root = mkdtempSync(join(base, 'install-'))
  const first = install(root)
  assert.equal(first.status, 'installed')
  const installed = JSON.parse(readFileSync(join(first.target, marker), 'utf8'))
  assert.deepEqual(installed, fingerprint())
  assert.equal(install(root).status, 'current')
  assert.equal(install(root, {check:true}).status, 'current')
  const file = join(first.target, 'SKILL.md')
  writeFileSync(file, readFileSync(file, 'utf8').replaceAll('\n','\r\n'))
  assert.equal(install(root,{check:true}).status, 'current')
  writeFileSync(file, 'customized')
  assert.throws(() => install(root), /定制/)
  assert.equal(readFileSync(file, 'utf8'), 'customized')
  const next = install(root, {replace:true})
  assert.equal(readFileSync(join(next.backup,'SKILL.md'),'utf8'),'customized')
  assert.equal(install(root,{check:true}).sha256,first.sha256)
  assert.throws(() => install(source))
  assert.throws(() => install(join(source,'..')))
  assert.ok(existsSync(join(first.target,'references','recovery.md')))
})

test('安装验证为只读，旧安装不会被覆盖', () => {
  const root = mkdtempSync(join(base, 'legacy-'))
  const dir = join(root,'minecraft-builder')
  assert.throws(() => install(root,{check:true}))
  assert.ok(!existsSync(dir))
  mkdirSync(dir)
  writeFileSync(join(dir,'SKILL.md'),'local')
  assert.throws(() => install(root))
  assert.equal(readFileSync(join(dir,'SKILL.md'),'utf8'),'local')
  assert.ok(install(root,{replace:true}).backup)
})

test('技能内的资源引用都存在', () => {
  for (const file of Object.keys(fingerprint().files).filter(p=>p.endsWith('.md'))) {
    const doc = readFileSync(join(source,file),'utf8')
    for (const [,ref] of doc.matchAll(/\]\(([^)]+)\)/g)) {
      assert.ok(existsSync(join(source,file,'..',ref)),file+' -> '+ref)
    }
  }
})
