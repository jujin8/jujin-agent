import { afterEach, describe, expect, it, vi } from 'vitest'
import { api, ApiError, apiUrl, configureApiHost, setAccessToken, setUnauthorizedHandler, toQuery } from '../client'

function respond(body: unknown, init?: ResponseInit) {
  const status = init?.status ?? 200
  const text = typeof body === 'string' ? body : JSON.stringify(body)
  return new Response(status === 204 ? null : text, init)
}

afterEach(() => {
  configureApiHost(null)
  setAccessToken(null)
  setUnauthorizedHandler(null)
  vi.unstubAllGlobals()
})

describe('apiUrl / toQuery', () => {
  it('adds the /api prefix only for relative paths', () => {
    expect(apiUrl('chat')).toBe('/api/chat')
    expect(apiUrl('/api/chat')).toBe('/api/chat')
    expect(apiUrl('/healthz')).toBe('/healthz')
  })

  it('skips empty query values and encodes the rest', () => {
    expect(toQuery({ a: 1, b: '', c: null, d: undefined, e: '中文 &' }))
      .toBe('?a=1&e=' + encodeURIComponent('中文 &'))
    expect(toQuery({})).toBe('')
  })
})

describe('401 refresh', () => {
  it('coalesces concurrent 401s into one refresh call', async () => {
    setAccessToken('old-token')
    let refreshes = 0
    let releaseRefresh: (token: string) => void = () => {}
    const gate = new Promise<string>(resolve => { releaseRefresh = resolve })
    setUnauthorizedHandler(async () => {
      refreshes++
      return gate
    })
    vi.stubGlobal('fetch', vi.fn(async (_url: string, init?: RequestInit) => {
      const headers = (init?.headers || {}) as Record<string, string>
      if (headers.Authorization === 'Bearer old-token') {
        return respond({ error: 'unauthorized' }, { status: 401 })
      }
      return respond({ ok: true })
    }))

    const first = api.get('/api/x')
    const second = api.get('/api/x')
    await new Promise(resolve => setTimeout(resolve, 0))
    releaseRefresh('new-token')

    await expect(Promise.all([first, second])).resolves.toEqual([{ ok: true }, { ok: true }])
    expect(refreshes).toBe(1)
  })
})

describe('api.get', () => {
  it('returns parsed json', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => respond({ ok: true })))
    await expect(api.get('/api/x')).resolves.toEqual({ ok: true })
  })

  it('returns undefined for empty and 204 responses', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => respond('', { status: 200 })))
    await expect(api.get('/api/x')).resolves.toBeUndefined()
    vi.stubGlobal('fetch', vi.fn(async () => new Response(null, { status: 204 })))
    await expect(api.get('/api/x')).resolves.toBeUndefined()
  })

  it('parses the backend error envelope into ApiError', async () => {
    vi.stubGlobal('fetch', vi.fn(async () =>
      respond({ status: 400, code: 'api_error', message: '缺少 market 参数' }, { status: 400 })))
    const err = (await api.get('/api/x').catch(e => e)) as ApiError
    expect(err).toBeInstanceOf(ApiError)
    expect(err.status).toBe(400)
    expect(err.code).toBe('api_error')
    expect(err.message).toBe('缺少 market 参数')
  })

  it('prefers the framework { error } field when both are present', async () => {
    vi.stubGlobal('fetch', vi.fn(async () =>
      respond({ code: 'api_error', error: '框架文案', message: '旧文案' }, { status: 400 })))
    const err = (await api.get('/api/x').catch(e => e)) as ApiError
    expect(err.message).toBe('框架文案')
  })

  it('keeps the backend help and stable code for setup CTAs', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => respond({
      error: 'LLM not configured',
      code: 'LLM_NOT_CONFIGURED',
      help: '请打开 /setup',
      setupUrl: '/setup',
    }, { status: 503 })))
    const err = (await api.get('/api/x').catch(e => e)) as ApiError
    expect(err.status).toBe(503)
    expect(err.code).toBe('LLM_NOT_CONFIGURED')
    expect(err.message).toBe('LLM not configured')
    expect(err.help).toBe('请打开 /setup')
  })

  it('accepts the legacy { error } envelope', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => respond({ error: '会话已归档' }, { status: 409 })))
    const err = (await api.get('/api/x').catch(e => e)) as ApiError
    expect(err.message).toBe('会话已归档')
    expect(err.code).toBe('会话已归档')
  })

  it('falls back to text then to HTTP status', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => respond('Bad Gateway', { status: 502 })))
    let err = (await api.get('/api/x').catch(e => e)) as ApiError
    expect(err.message).toBe('Bad Gateway')
    expect(err.code).toBe('http_502')

    vi.stubGlobal('fetch', vi.fn(async () => respond('', { status: 503 })))
    err = (await api.get('/api/x').catch(e => e)) as ApiError
    expect(err.message).toBe('HTTP 503')
  })

  it('keeps details for callers that render field errors', async () => {
    vi.stubGlobal('fetch', vi.fn(async () =>
      respond({ code: 'invalid', message: 'bad', details: { field: 'from' } }, { status: 422 })))
    const err = (await api.get('/api/x').catch(e => e)) as ApiError
    expect(err.details).toEqual({ field: 'from' })
  })
})

describe('api.post / text', () => {
  it('serializes json body and sets content type', async () => {
    const fetchMock = vi.fn(async () => respond({ id: 1 }))
    vi.stubGlobal('fetch', fetchMock)
    await api.post('/api/x', { a: 1 })
    const [url, init] = fetchMock.mock.calls[0] as any
    expect(url).toBe('/api/x')
    expect(init.method).toBe('POST')
    expect(init.headers['Content-Type']).toBe('application/json')
    expect(init.body).toBe('{"a":1}')
  })

  it('keeps string bodies raw and merges custom headers', async () => {
    const fetchMock = vi.fn(async () => respond({ ok: true }))
    vi.stubGlobal('fetch', fetchMock)
    await api.post('/api/x', 'plain', { headers: { 'X-Test': '1' } })
    const [, init] = fetchMock.mock.calls[0] as any
    expect(init.body).toBe('plain')
    expect(init.headers['X-Test']).toBe('1')
    expect(init.headers['Content-Type']).toBeUndefined()
  })

  it('text() reads raw bodies and still throws on errors', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => respond('<h1>报告</h1>')))
    await expect(api.text('/api/report')).resolves.toBe('<h1>报告</h1>')
    vi.stubGlobal('fetch', vi.fn(async () => respond({ message: '不存在' }, { status: 404 })))
    await expect(api.text('/api/report')).rejects.toBeInstanceOf(ApiError)
  })
})

describe('cloud host profile', () => {
  const cloudProfile = {
    schemaVersion: 1,
    host: 'cloud',
    apiBase: '/bff/v1',
    auth: { mode: 'bearer', login: '/bff/v1/auth/login' },
    sse: { events: '/bff/v1/sessions/{id}/events', auth: 'bearer' },
    capabilities: ['chat'],
    limits: { maxDiagnosisCodes: 5 },
    server: { version: '0.2.0' },
  } as any

  it('maps legacy /api paths onto the host apiBase', () => {
    configureApiHost(cloudProfile)
    expect(apiUrl('/api/chat')).toBe('/bff/v1/chat')
    expect(apiUrl('/api/sessions/s1/events')).toBe('/bff/v1/sessions/s1/events')
    expect(apiUrl('/meta')).toBe('/meta')
    expect(apiUrl('wallet')).toBe('/bff/v1/wallet')
  })

  it('adds bearer token and retries once after 401 refresh', async () => {
    configureApiHost(cloudProfile)
    setAccessToken('old')
    const refreshed = vi.fn(async () => 'new')
    setUnauthorizedHandler(refreshed)
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(respond({ error: 'expired' }, { status: 401 }))
      .mockResolvedValueOnce(respond({ ok: true }))
    vi.stubGlobal('fetch', fetchMock)

    await expect(api.get('/api/chat')).resolves.toEqual({ ok: true })

    expect(refreshed).toHaveBeenCalledTimes(1)
    const firstHeaders = fetchMock.mock.calls[0][1].headers
    const secondHeaders = fetchMock.mock.calls[1][1].headers
    expect(firstHeaders.Authorization).toBe('Bearer old')
    expect(secondHeaders.Authorization).toBe('Bearer new')
  })
})
