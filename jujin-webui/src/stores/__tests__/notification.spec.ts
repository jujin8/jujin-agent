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
})
