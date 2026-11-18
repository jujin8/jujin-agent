#!/usr/bin/env node
/**
 * 前端样式守卫：`:deep()` / `:slotted()` 只允许出现在 `<style scoped>` / `<style module>` 里。
 *
 * 背景（2026-11-18 审计 P2-1）：App.vue 曾经是全局 `<style>`，却写了
 * `:deep(.row-selected td)`。浏览器把 `:deep` 当成非法伪类，整条选择器被丢弃，
 * 选中行高亮实际不生效；Vite 只告警、不失败，CI 仍然全绿。
 *
 * 规则：
 *   - `.vue` 的**非 scoped / 非 module** style 块里出现 `:deep(` / `:slotted(` /
 *     `>>>` / `/deep/` → 失败；
 *   - `.css` 文件里出现 `:deep(` / `:slotted(` → 失败（原生 CSS 没有这些伪类）；
 *   - scoped 样式里的 `:deep(.x)` 是合法 Vue 语法，放行。
 *
 * 用法：`node scripts/check-vue-styles.mjs [--root <dir>]`
 * 退出码：0 = 通过；1 = 发现非法深度选择器。
 */
import { readdirSync, readFileSync, statSync } from 'node:fs'
import { join, relative } from 'node:path'
import { fileURLToPath } from 'node:url'

const DEEP_PATTERNS = [':deep(', ':slotted(', '>>>', '/deep/']

function lineOf(text, index) {
  let line = 1
  for (let i = 0; i < index && i < text.length; i++) {
    if (text[i] === '\n') line++
  }
  return line
}

/** CSS 注释区间（注释里提到 :deep 不算代码）。 */
function commentRanges(text) {
  const ranges = []
  const re = /\/\*[\s\S]*?\*\//g
  let m
  while ((m = re.exec(text)) !== null) ranges.push([m.index, m.index + m[0].length])
  return ranges
}

function inComment(ranges, index) {
  return ranges.some(([start, end]) => index >= start && index < end)
}

/** 扫描一个源码文件，返回 [{line, pattern, snippet}]。 */
function scanSource(fileName, source) {
  const errors = []

  if (fileName.endsWith('.css')) {
    const comments = commentRanges(source)
    for (const pattern of DEEP_PATTERNS) {
      let from = 0
      while (true) {
        const at = source.indexOf(pattern, from)
        if (at < 0) break
        if (!inComment(comments, at)) {
          errors.push({ line: lineOf(source, at), pattern, snippet: source.slice(at, at + 40).split('\n')[0] })
        }
        from = at + pattern.length
      }
    }
    return errors
  }

  if (!fileName.endsWith('.vue')) return errors

  const styleBlock = /<style\b([^>]*)>([\s\S]*?)<\/style>/gi
  let match
  while ((match = styleBlock.exec(source)) !== null) {
    const attrs = match[1] || ''
    const depthSafe = /\bscoped\b/i.test(attrs) || /\bmodule\b/i.test(attrs)
    if (depthSafe) continue
    const body = match[2] || ''
    const bodyOffset = match.index + match[0].indexOf('>') + 1
    const comments = commentRanges(body)
    for (const pattern of DEEP_PATTERNS) {
      let from = 0
      while (true) {
        const at = body.indexOf(pattern, from)
        if (at < 0) break
        if (!inComment(comments, at)) {
          const absolute = bodyOffset + at
          errors.push({
            line: lineOf(source, absolute),
            pattern,
            snippet: body.slice(at, at + 60).split('\n')[0],
          })
        }
        from = at + pattern.length
      }
    }
  }
  return errors
}

function walk(dir, out) {
  for (const entry of readdirSync(dir)) {
    const full = join(dir, entry)
    const stat = statSync(full)
    if (stat.isDirectory()) {
      if (entry === 'node_modules' || entry === 'dist') continue
      walk(full, out)
    } else if (entry.endsWith('.vue') || entry.endsWith('.css')) {
      out.push(full)
    }
  }
  return out
}

/** 守卫自测：检测器本身失效时必须响亮失败，而不是静默放行。 */
function assertDetectorWorks() {
  const badVue = '<template><div /></template>\n<style>\n:deep(.x) { color: red; }\n</style>\n'
  const goodVue = '<template><div /></template>\n<style scoped>\n:deep(.x) { color: red; }\n</style>\n'
  const badCss = '.a :deep(.x) { color: red; }\n'
  if (scanSource('Bad.vue', badVue).length !== 1) {
    throw new Error('守卫自测失败：非 scoped 的 :deep 没有被检出')
  }
  if (scanSource('Good.vue', goodVue).length !== 0) {
    throw new Error('守卫自测失败：scoped 的 :deep 被误报')
  }
  if (scanSource('bad.css', badCss).length !== 1) {
    throw new Error('守卫自测失败：CSS 里的 :deep 没有被检出')
  }
}

function main() {
  assertDetectorWorks()

  const rootArg = process.argv.indexOf('--root')
  const defaultRoot = fileURLToPath(new URL('..', import.meta.url))
  const root = rootArg >= 0 ? process.argv[rootArg + 1] : defaultRoot
  const src = join(root, 'src')
  const files = walk(src, [])
  const problems = []
  for (const file of files) {
    const errors = scanSource(file, readFileSync(file, 'utf8'))
    for (const e of errors) problems.push({ file: relative(root, file), ...e })
  }

  if (problems.length === 0) {
    console.log(`✅ 前端样式守卫通过（${files.length} 个 .vue/.css 文件，无全局 :deep/:slotted）`)
    return
  }

  console.error('❌ 非 scoped 样式里出现了 :deep/:slotted —— 浏览器会丢弃整条选择器（Vite 只告警）')
  for (const p of problems) {
    console.error(`   ${p.file}:${p.line}  ${p.pattern}  ${p.snippet}`)
  }
  console.error('   修复：全局样式直接写选择器（如 .row-selected td），或把 :deep 放进 <style scoped>。')
  process.exit(1)
}

main()
