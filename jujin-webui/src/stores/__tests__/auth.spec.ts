import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { api, configureApiHost, setAccessToken, setUnauthorizedHandler } from '../../api/client'
import { useAuthStore } from '../auth'

const cloudProfile = {
  schemaVersion: 1,
  host: 'cloud',
  apiBase: '/bff/v1',
  auth: {
    mode: 'bearer',
    login: '/bff/v1/auth/login',
    refresh: '/bff/v1/auth/refresh',
    logout: '/bff/v1/auth/logout',
    me: '/bff/v1/auth/me',
  },
  sse: { events: '/bff/v1/sessions/{id}/events', auth: 'bearer' },
  capabilities: ['chat', 'wallet'],
  limits: { maxDiagnosisCodes: 5 },
  server: { version: '0.1.12' },
} as any

beforeEach(() => {
  setActivePinia(createPinia())
  configureApiHost(null)
  setAccessToken(null)
  setUnauthorizedHandler(null)
})

describe('auth store', () => {
  it('logs in, stores tokens and fetches the current user', async () => {
    const auth = useAuthStore()
    auth.configure(cloudProfile)
    vi.spyOn(api, 'post').mockResolvedValue({
      accessToken: 'access', refreshToken: 'refresh', tokenType: 'Bearer',
      expiresIn: 900, userId: 'u1', accountId: 'a1',
    } as any)
    vi.spyOn(api, 'get').mockResolvedValue({
      userId: 'u1', accountId: 'a1', username: 'alice',
    } as any)

    await auth.login('alice', 'secret')

    expect(auth.isAuthenticated).toBe(true)
    expect(auth.accessToken).toBe('access')
    expect(auth.user?.username).toBe('alice')
    expect(auth.can('wallet')).toBe(true)
    expect(auth.can('backtest')).toBe(false)
  })

  it('logs out and clears the token', async () => {
    const auth = useAuthStore()
    auth.configure(cloudProfile)
    vi.spyOn(api, 'post').mockResolvedValue({
      accessToken: 'access', refreshToken: 'refresh', tokenType: 'Bearer',
      expiresIn: 900, userId: 'u1', accountId: 'a1',
    } as any)
    vi.spyOn(api, 'get').mockResolvedValue({
      userId: 'u1', accountId: 'a1', username: 'alice',
    } as any)
    await auth.login('alice', 'secret')

    await auth.logout()

    expect(auth.isAuthenticated).toBe(false)
    expect(auth.accessToken).toBeNull()
  })
})
