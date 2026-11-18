import { safeHttpUrl } from './url'

/** HTML 转义 —— 所有 `v-html` 之前的唯一防线。 */
export function escapeHtml(text: unknown): string {
  return String(text || '').replace(/&/g, '&amp;').replace(/</g, '&lt;')
    .replace(/>/g, '&gt;').replace(/"/g, '&quot;')
}

export interface MarkdownOptions {
  /** ChatView 需要给 ✅/❌ 上色；报告正文保持原样。 */
  emoji?: boolean
}

/** 先转义再上色 —— LLM/用户文本会经 v-html 直插，未转义即 XSS。 */
export function renderMarkdown(text: string | undefined, options: MarkdownOptions = {}): string {
  if (!text) return ''
  let html = escapeHtml(text)
    .replace(/\*\*(.+?)\*\*/g, '<b>$1</b>')
    .replace(/`(.+?)`/g, '<code>$1</code>')
    .replace(/\n/g, '<br>')
  if (options.emoji) {
    html = html
      .replace(/✅/g, '<span style="color:#18a058">✅</span>')
      .replace(/❌/g, '<span style="color:#d03050">❌</span>')
  }
  return html
}

export interface CitationLike {
  id?: string
  title?: string
  url?: string
}

/**
 * 正文里的 [E1] 标记 → 可点击/不可点击的引用。
 * 只有绝对 http(s) 才生成链接；javascript:/data:/相对路径退化为纯文本。
 */
export function renderCitationContent(content: string, citations: CitationLike[] | undefined): string {
  let html = renderMarkdown(content, { emoji: true })
  for (const c of citations || []) {
    if (!c.id) continue
    const marker = `[${c.id}]`
    const title = escapeHtml(c.title || c.id)
    const url = safeHttpUrl(c.url)
    const link = url
      ? `<a class="inline-cite" href="${escapeHtml(url)}" target="_blank" rel="noreferrer" title="${title}">${escapeHtml(marker)}</a>`
      : `<span class="inline-cite" title="${title}">${escapeHtml(marker)}</span>`
    html = html.split(marker).join(link)
  }
  return html
}
