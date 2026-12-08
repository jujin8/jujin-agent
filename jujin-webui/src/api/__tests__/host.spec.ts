import { describe, expect, it } from 'vitest'
import { hostApiUrl, type HostProfile } from '../host'

describe('host profile discovery helpers', () => {
  it('joins business paths to local api base', () => {
    const profile: HostProfile = {
      schemaVersion: 1,
      host: 'local',
      apiBase: '/api',
      auth: { mode: 'none' },
      sse: { events: '/api/sessions/{id}/events', auth: 'none' },
      capabilities: ['chat'],
      limits: { maxDiagnosisCodes: 5 },
      server: { version: '0.1.12' },
    }
    expect(hostApiUrl(profile, 'chat')).toBe('/api/chat')
    expect(hostApiUrl(profile, '/healthz')).toBe('/healthz')
  })

  it('accepts the generated cloud host profile shape', () => {
    const profile: HostProfile = {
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
    }
    expect(hostApiUrl(profile, 'wallet')).toBe('/bff/v1/wallet')
  })
})
