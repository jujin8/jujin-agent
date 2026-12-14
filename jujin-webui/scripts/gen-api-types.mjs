#!/usr/bin/env node
/**
 * 从 docs/openapi.json 生成前端类型（src/api/generated.ts）。
 *
 * 背景（P2-2）：前端此前用 any 接响应，字段改名只能在运行时发现。OpenAPI 已经由
 * ApiContracts 生成并有快照测试，这里把它变成前端可 import 的类型，形成单一事实源。
 *
 * 用法：
 *   node scripts/gen-api-types.mjs           # 生成/覆盖
 *   node scripts/gen-api-types.mjs --check   # 只校验（CI/build 用，漂移即失败）
 *
 * 覆盖范围：components.schemas 全部（当前 43+ 个）；未建模的路由仍返回 any，
 * 但形状一旦登记在这里，前端就能直接引用。
 */
import { readFileSync, writeFileSync, existsSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = join(fileURLToPath(new URL('.', import.meta.url)), '..')
const bff = process.argv.includes('--bff')
const specPath = bff
  ? join(root, '..', 'contracts', 'external-app.openapi.json')
  : join(root, '..', 'docs', 'openapi.json')
const outPath = join(root, 'src', 'api', bff ? 'bff-generated.ts' : 'generated.ts')
const sourceLabel = bff ? 'contracts/external-app.openapi.json' : 'docs/openapi.json'

const spec = JSON.parse(readFileSync(specPath, 'utf8'))
const schemas = spec.components?.schemas || {}

function indent(lines, pad) {
  return lines.map(l => pad + l)
}

function unionOf(members) {
  const parts = []
  for (const m of members) {
    const t = typeOf(m)
    if (!parts.includes(t)) parts.push(t)
  }
  return parts.join(' | ')
}

function typeOf(node, depth = 0) {
  if (!node || typeof node !== 'object') return 'unknown'
  if (node.$ref) return node.$ref.split('/').pop()
  if (node.anyOf) return unionOf(node.anyOf)
  if (node.enum) return node.enum.map(v => JSON.stringify(v)).join(' | ')
  const t = node.type
  if (Array.isArray(t)) {
    const parts = []
    for (const item of t) {
      const one = typeOf(typeof item === 'string' ? { type: item } : item, depth + 1)
      if (!parts.includes(one)) parts.push(one)
    }
    return parts.join(' | ')
  }
  if (t === 'array') return typeOf(node.items, depth + 1) + '[]'
  if (t === 'string') return 'string'
  if (t === 'integer' || t === 'number') return 'number'
  if (t === 'boolean') return 'boolean'
  if (t === 'null') return 'null'
  if (t === 'object' || node.properties) {
    if (node.properties) {
      const req = new Set(node.required || [])
      const lines = []
      for (const [name, prop] of Object.entries(node.properties)) {
        const key = /^[A-Za-z_$][\w$]*$/.test(name) ? name : JSON.stringify(name)
        lines.push(key + (req.has(name) ? '' : '?') + ': ' + typeOf(prop, depth + 1) + ';')
      }
      const body = indent(lines, '  ')
      return '{\n' + body.join('\n') + '\n}'
    }
    // 字典：值有 schema 时生成 Record<string, 值类型>，否则退化为 unknown
    if (node.additionalProperties && typeof node.additionalProperties === 'object') {
      return 'Record<string, ' + typeOf(node.additionalProperties, depth + 1) + '>'
    }
    return 'Record<string, unknown>'
  }
  return 'unknown'
}

const names = Object.keys(schemas).sort()
const out = []
out.push('// 由 scripts/gen-api-types.mjs 从 ' + sourceLabel + ' 生成，请勿手改。')
out.push(bff
  ? '// 修改外部契约请改 contracts/external-app.openapi.json，再 npm run gen:bff-api。'
  : '// 修改契约请改 ApiContracts.java，再 npm run gen:api。')
out.push('')
for (const name of names) {
  const schema = schemas[name]
  const isObject = schema?.type === 'object' || schema?.properties
  const decl = isObject
    ? 'export interface ' + name + ' ' + typeOf(schema)
    : 'export type ' + name + ' = ' + typeOf(schema) + ';'
  out.push('/** ' + (schema?.description || name) + ' */')
  out.push(decl)
  out.push('')
}
const content = out.join('\n').replace(/\n+$/, '\n')

const check = process.argv.includes('--check')
if (check) {
  const current = existsSync(outPath) ? readFileSync(outPath, 'utf8') : ''
  if (current !== content) {
    console.error('❌ ' + outPath + ' 与 ' + sourceLabel + ' 不一致 —— 跑对应生成命令后提交')
    process.exit(1)
  }
  console.log('✅ ' + sourceLabel + ' 类型一致（' + names.length + ' 个 schema）')
} else {
  writeFileSync(outPath, content)
  console.log('✅ 已生成 ' + outPath + '（' + names.length + ' 个 schema）')
}
