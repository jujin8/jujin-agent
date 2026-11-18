import { describe, expect, it } from 'vitest'
import { safeHttpUrl } from '../url'

describe('safeHttpUrl', () => {
  it('keeps absolute http(s) urls', () => {
    expect(safeHttpUrl('https://example.com/a?b=1')).toBe('https://example.com/a?b=1')
    expect(safeHttpUrl(' http://example.com ')).toBe('http://example.com/')
  })

  it('rejects script/data/relative urls', () => {
    expect(safeHttpUrl('javascript:alert(1)')).toBeNull()
    expect(safeHttpUrl('data:text/html,<script>alert(1)</script>')).toBeNull()
    expect(safeHttpUrl('/api/relative')).toBeNull()
    expect(safeHttpUrl('example.com')).toBeNull()
  })

  it('rejects non-strings and blanks', () => {
    expect(safeHttpUrl(null)).toBeNull()
    expect(safeHttpUrl(undefined)).toBeNull()
    expect(safeHttpUrl(123)).toBeNull()
    expect(safeHttpUrl('   ')).toBeNull()
  })
})
