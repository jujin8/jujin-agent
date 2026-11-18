import { describe, expect, it } from 'vitest'
import { escapeHtml, renderCitationContent, renderMarkdown } from '../markdown'

describe('escapeHtml', () => {
  it('escapes every html-significant character', () => {
    expect(escapeHtml('<script>&"')).toBe('&lt;script&gt;&amp;&quot;')
    expect(escapeHtml(null)).toBe('')
  })
})

describe('renderMarkdown', () => {
  it('formats bold/code/newline after escaping', () => {
    expect(renderMarkdown('**加粗** 和 `code`\n下一行'))
      .toBe('<b>加粗</b> 和 <code>code</code><br>下一行')
  })

  it('never lets raw html through', () => {
    const html = renderMarkdown('<img src=x onerror=alert(1)>')
    expect(html).not.toContain('<img')
    expect(html).toContain('&lt;img')
  })

  it('only colors emoji when asked', () => {
    expect(renderMarkdown('✅')).toBe('✅')
    expect(renderMarkdown('✅', { emoji: true })).toContain('color:#18a058')
  })
})

describe('renderCitationContent', () => {
  it('turns [E1] into a safe external link', () => {
    const html = renderCitationContent('结论 [E1]', [
      { id: 'E1', title: '来源 <x>', url: 'https://example.com/a?x=1&y=2' },
    ])
    expect(html).toContain('<a class="inline-cite"')
    expect(html).toContain('href="https://example.com/a?x=1&amp;y=2"')
    expect(html).toContain('title="来源 &lt;x&gt;"')
    expect(html).toContain('>[E1]</a>')
  })

  it('degrades javascript/data/relative urls to plain text', () => {
    for (const url of ['javascript:alert(1)', 'data:text/html,x', '/relative']) {
      const html = renderCitationContent('见 [E1]', [{ id: 'E1', title: '危险', url }])
      expect(html).not.toContain('href=')
      expect(html).toContain('<span class="inline-cite"')
    }
  })

  it('keeps the marker when there is no matching citation', () => {
    expect(renderCitationContent('见 [E9]', [{ id: 'E1', title: 'x', url: 'https://x.example' }]))
      .toContain('[E9]')
  })
})
