import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'

class FakeEventSource {
  static instances: FakeEventSource[] = []
  onopen: (() => void) | null = null
  onmessage: ((e: MessageEvent) => void) | null = null
  onerror: (() => void) | null = null
  closed = false
  readonly url: string
  constructor(url: string) {
    this.url = url
    FakeEventSource.instances.push(this)
  }
  close() {
    this.closed = true
  }
}

describe('notification store', () => {
  beforeEach(() => {
    vi.resetModules()
    vi.useFakeTimers()
    vi.restoreAllMocks()
    FakeEventSource.instances = []
    vi.stubGlobal('EventSource', FakeEventSource)
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('maps /api to the active host apiBase instead of hardcoding /api', async () => {
    const { configureApiHost } = await import('../../api/client')
    configureApiHost({ host: 'cloud', apiBase: '/bff/v1' } as any)
    const { useNotificationStore } = await import('../notification')
    setActivePinia(createPinia())

    useNotificationStore().connectEvents()

    expect(FakeEventSource.instances).toHaveLength(1)
    expect(FakeEventSource.instances[0].url).toBe('/bff/v1/events/stream')
  })

  it('dedupes reconnect timers and ignores errors from replaced connections', async () => {
    const { configureApiHost } = await import('../../api/client')
    configureApiHost(null)
    const { useNotificationStore } = await import('../notification')
    setActivePinia(createPinia())
    const store = useNotificationStore()

    store.connectEvents()
    const first = FakeEventSource.instances[0]
    expect(first.url).toBe('/api/events/stream')

    // 同一连接连续触发 error：只能排一个重连定时器，不能叠加连接。
    first.onerror?.()
    first.onerror?.()
    expect(vi.getTimerCount()).toBe(1)

    vi.advanceTimersByTime(10_000)
    expect(FakeEventSource.instances).toHaveLength(2)
    const second = FakeEventSource.instances[1]
    expect(second.closed).toBe(false)

    // 已替换的旧连接再触发 error，不能再调度重连。
    first.onerror?.()
    expect(vi.getTimerCount()).toBe(0)
  })

  it('uses fetch stream with bearer host and parses notification events', async () => {
    const { api, configureApiHost } = await import('../../api/client')
    configureApiHost({
      schemaVersion: 1,
      host: 'cloud',
      apiBase: '/bff/v1',
      auth: { mode: 'bearer', login: '/bff/v1/auth/login' },
      sse: { events: '/bff/v1/sessions/{id}/events', auth: 'bearer' },
      capabilities: ['chat'],
      limits: { maxDiagnosisCodes: 5 },
      server: { version: '0.2.1' },
    } as any)
    const frame = 'data: ' + JSON.stringify({
      type: 'analysis:done', code: '600519', decision: 'BUY', confidence: 70,
    }) + '\n\n'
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
    const { useNotificationStore } = await import('../notification')
    setActivePinia(createPinia())
    const store = useNotificationStore()

    store.connectEvents()
    await vi.waitFor(() => expect(store.notifications).toHaveLength(1))
    expect(stream).toHaveBeenCalledWith(
      '/api/events/stream',
      expect.objectContaining({ signal: expect.any(AbortSignal) }))
    expect(stream.mock.calls[0][0]).toBe('/api/events/stream')
    expect(FakeEventSource.instances).toHaveLength(0)
    expect(store.notifications[0].message).toContain('600519')
  })

  it('disconnect aborts an active bearer stream', async () => {
    const { api, configureApiHost } = await import('../../api/client')
    configureApiHost({
      schemaVersion: 1,
      host: 'cloud',
      apiBase: '/bff/v1',
      auth: { mode: 'bearer', login: '/bff/v1/auth/login' },
      sse: { events: '/bff/v1/sessions/{id}/events', auth: 'bearer' },
      capabilities: ['chat'],
      limits: { maxDiagnosisCodes: 5 },
      server: { version: '0.2.1' },
    } as any)
    let signal: AbortSignal | undefined
    vi.spyOn(api, 'stream').mockImplementation((_path, opts) => {
      signal = opts?.signal
      return new Promise(() => {})
    })
    const { useNotificationStore } = await import('../notification')
    setActivePinia(createPinia())
    const store = useNotificationStore()

    store.connectEvents()
    await vi.waitFor(() => expect(signal).toBeDefined())
    store.disconnectEvents()
    expect(signal?.aborted).toBe(true)
  })
})
