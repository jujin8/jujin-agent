#!/usr/bin/env node
/**
 * 前端 API 出口守卫：除 src/api/client.ts 外，任何 .ts/.vue 不得直接 fetch。
 *
 * 背景（P2-2）：页面里曾有 53 处裸 fetch，各自处理 base URL、JSON 头与错误体，
 * 于是同一类错误在不同页面显示成三种文案。统一到 client 之后，这条守卫防止回退 ——
 * 新增页面若直接 fetch，会绕过错误 envelope 与超时/取消处理。
 *
 * 用法：node scripts/check-api-fetch.mjs   （npm run build 里跑）
 */
import { readdirSync, readFileSync, statSync } from 'node:fs'
import { join, relative } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = join(fileURLToPath(new URL('.', import.meta.url)), '..')
const src = join(root, 'src')
const allowed = join(src, 'api', 'client.ts')
const hits = []

function walk(dir) {
  for (const name of readdirSync(dir)) {
    const p = join(dir, name)
    if (statSync(p).isDirectory()) {
      walk(p)
      continue
    }
    if (!p.endsWith('.ts') && !p.endsWith('.vue')) continue
    if (p === allowed) continue
    const lines = readFileSync(p, 'utf8').split('\n')
    lines.forEach((line, i) => {
      // 注释里提到 fetch 不算；只抓实际调用
      const code = line.replace(/\/\/.*$/, '')
      if (/(^|[^\w.])fetch\s*\(/.test(code)) {
        hits.push(relative(root, p) + ':' + (i + 1) + '  ' + line.trim())
      }
    })
  }
}

walk(src)

if (hits.length) {
  console.error('❌ 前端不得直接 fetch —— 统一走 src/api/client.ts（错误 envelope / base URL / 取消都在那里）：')
  for (const h of hits) console.error('   ' + h)
  process.exit(1)
}
console.log('✅ 前端 API 出口唯一：src/api/client.ts（无裸 fetch）')
