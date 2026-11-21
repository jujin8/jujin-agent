import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useSetupStore } from '../setup'

const status = {
  available: true,
  profile: 'local',
  accountId: 'local',
  llm: {
    configured: false, keySource: 'missing', baseUrl: 'https://api.deepseek.com/v1',
    backupConfigured: false, fastModel: 'f', deepModel: 'd',
    health: { status: 'UNKNOWN', latencyMs: 0, detail: '' },
    verified: { fast: false, deep: false }, attention: 'unverified',
  },
  data: {
    backfill: { status: 'idle', running: false, percent: 0 },
    quote: { codes: 0, latest: null },
    stockIndexCodes: 0,
  },
  setupRequired: true,
  nextStep: 'CONFIGURE_LLM',
}

function json(body: unknown, code = 200) {
  return new Response(JSON.stringify(body), {
    status: code, headers: { 'Content-Type': 'application/json' },
  })
}

describe('setup store', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
  })

  it('loads status without blocking and asks for setup only when configured=false', async () => {
    const fetch = vi.fn(async () => json(status))
    vi.stubGlobal('fetch', fetch)
    const store = useSetupStore()

    await store.load()

    expect(fetch).toHaveBeenCalledWith('/api/setup/status', expect.anything())
    expect(store.loaded).toBe(true)
    expect(store.setupRequired).toBe(true)
    expect(store.configured).toBe(false)
  })

  it('treats 404 as unavailable, not as setup-required', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => json({ error: 'not found' }, 404)))
    const store = useSetupStore()

    await store.load()

    expect(store.loaded).toBe(true)
    expect(store.unavailable).toBe(true)
    expect(store.status).toBeNull()
  })

  it('fails open on network errors', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => { throw new Error('boom') }))
    const store = useSetupStore()

    await store.load()

    expect(store.loaded).toBe(true)
    expect(store.unavailable).toBe(false)
    expect(store.status).toBeNull()
    expect(store.error).toContain('boom')
  })

  it('probe=true is explicit', async () => {
    const fetch = vi.fn(async (_url: string) => json({ ...status, setupRequired: false }))
    vi.stubGlobal('fetch', fetch)
    const store = useSetupStore()

    await store.load({ probe: true })

    expect(fetch.mock.calls[0][0]).toBe('/api/setup/status?probe=1')
    expect(store.setupRequired).toBe(false)
  })
})
