import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { api, configureApiHost } from '../../api/client'

describe('diagnosis store cloud SSE', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    setActivePinia(createPinia())
  })

  afterEach(() => {
    configureApiHost(null)
  })

  it('uses fetch stream with bearer host instead of EventSource', async () => {
    configureApiHost({
      schemaVersion: 1,
      host: 'cloud',
      apiBase: '/bff/v1',
      auth: { mode: 'bearer', login: '/bff/v1/auth/login' },
      sse: { events: '/bff/v1/sessions/{id}/events', auth: 'bearer' },
      capabilities: ['chat', 'diagnosis'],
      limits: { maxDiagnosisCodes: 5 },
      server: { version: '0.2.1' },
    } as any)

    const result = {
      ticker: '600519', tickerName: '贵州茅台', date: '2026-12-15',
      decision: 'HOLD', confidence: '70', calibratedConfidence: '68',
      calibrationApplied: true, position: '10', reasoning: '测试结论',
      analystReportsJson: '[]', debateSummary: '多空均衡',
      investmentPlan: '持有', tradingPlan: '观察', riskDebateSummary: '风险可控',
    }
    const frame = 'data: ' + JSON.stringify({ status: 'result', extra: result }) + '\n\n'
    const body = new ReadableStream({
      start(controller) {
        controller.enqueue(new TextEncoder().encode(frame))
        controller.close()
      },
    })
    const stream = vi.spyOn(api, 'stream').mockResolvedValue(new Response(body, {
      status: 200,
      headers: { 'Content-Type': 'text/event-stream' },
    }))
    const { useDiagnosisStore } = await import('../diagnosis')
    const store = useDiagnosisStore()

    await store.runDiagnosis('600519', 'CN', 'full', 'value')

    expect(stream).toHaveBeenCalledWith(
      '/api/analysis/600519/stream',
      expect.objectContaining({ signal: expect.any(AbortSignal) }))
    expect((store.diagnosis as any)?.decision).toBe('HOLD')
    expect(store.diagLoading).toBe(false)
  })
})
