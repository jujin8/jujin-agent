import { describe, expect, it } from 'vitest'
import {
  emptyProgress,
  normalizeApproval,
  normalizeHistoryMessages,
  normalizeQuestion,
  upsertQuestion,
  type PendingQuestion,
} from '../chatState'
import { formatArgs, formatDate, formatTime } from '../chatFormat'

describe('normalizeApproval', () => {
  it('keeps calls and decisions', () => {
    const a = normalizeApproval({
      approvalId: 'a_1',
      assistantText: '要调用工具',
      calls: [{ callId: 'c1', tool: 'web_search', args: {}, decision: 'ASK' }],
      decisions: { c1: true },
    })
    expect(a?.approvalId).toBe('a_1')
    expect(a?.calls).toHaveLength(1)
    expect(a?.decisions).toEqual({ c1: true })
  })

  it('defaults missing fields instead of throwing', () => {
    const a = normalizeApproval({ approvalId: 7 })
    expect(a?.approvalId).toBe('7')
    expect(a?.assistantText).toBe('')
    expect(a?.calls).toEqual([])
    expect(a?.decisions).toEqual({})
  })

  it('returns null without approvalId', () => {
    expect(normalizeApproval(null)).toBeNull()
    expect(normalizeApproval({})).toBeNull()
  })
})

describe('upsertQuestion', () => {
  const pending: PendingQuestion = {
    questionId: 'q1', text: '要不要继续', options: ['要'], status: 'pending',
  }

  it('appends new questions', () => {
    const out = upsertQuestion([], { questionId: 'q2', text: '在吗' })
    expect(out.map(q => q.questionId)).toEqual(['q2'])
  })

  it('merges by id and keeps list order', () => {
    const out = upsertQuestion([pending], { questionId: 'q1', text: '要不要继续', status: 'answered', answer: '要' })
    expect(out).toHaveLength(1)
    expect(out[0].status).toBe('answered')
    expect(out[0].answer).toBe('要')
  })

  it('ignores payloads without id', () => {
    expect(upsertQuestion([pending], {})).toHaveLength(1)
  })

  it('normalizes unknown status to pending', () => {
    expect(normalizeQuestion({ questionId: 'q3', status: 'weird' })?.status).toBe('pending')
    expect(normalizeQuestion({ questionId: 'q3', status: 'withdrawn' })?.status).toBe('withdrawn')
  })
})

describe('normalizeHistoryMessages', () => {
  it('maps backend messages and defaults citations', () => {
    const out = normalizeHistoryMessages([
      { role: 'user', content: '茅台怎么样', at: '2026-01-02T03:04:05Z' },
      { role: 'assistant', content: '还行', at: '2026-01-02T03:04:06Z', citations: [{ url: 'https://x' }] },
    ])
    expect(out).toHaveLength(2)
    expect(out[0].role).toBe('user')
    expect(out[1].citations).toHaveLength(1)
    expect(out[0].timestamp).toBe(Date.parse('2026-01-02T03:04:05Z'))
  })

  it('falls back to now when timestamp is missing', () => {
    const before = Date.now()
    const out = normalizeHistoryMessages([{ role: 'assistant', content: 'hi' }])
    expect(out[0].timestamp).toBeGreaterThanOrEqual(before)
  })

  it('returns empty for non-array input', () => {
    expect(normalizeHistoryMessages(null)).toEqual([])
    expect(normalizeHistoryMessages({})).toEqual([])
  })
})

describe('emptyProgress', () => {
  it('returns a fresh idle snapshot each call', () => {
    const a = emptyProgress()
    a.tools.push({ name: 'x', status: 'running', startedAt: 1 })
    expect(emptyProgress().tools).toEqual([])
    expect(a.active).toBe(false)
  })
})

describe('chatFormat', () => {
  it('truncates long tool args', () => {
    expect(formatArgs({ a: 'x'.repeat(200) }).endsWith('…')).toBe(true)
    expect(formatArgs({ a: 1 })).toBe('{"a":1}')
    const circular: any = {}
    circular.self = circular
    expect(formatArgs(circular)).toBe('')
  })

  it('formats dates without throwing on bad input', () => {
    expect(formatDate('')).toBe('')
    expect(formatDate('not-a-date')).toBe('not-a-date')
    expect(formatTime(Date.now())).toMatch(/\d{2}:\d{2}/)
  })
})
