import type { HostProfile as LocalHostProfile } from './generated'
import type { HostProfile as CloudHostProfile } from './bff-generated'
import { api } from './client'

/** local / cloud 两种宿主共用的发现契约。 */
export type HostProfile = LocalHostProfile | CloudHostProfile

/** GET /meta 是源站根路径，不带 /api 或 /bff/v1 前缀。 */
export async function loadHostProfile(): Promise<HostProfile> {
  return api.get<HostProfile>('/meta')
}

/** 业务相对路径按宿主 apiBase 拼接；绝对路径原样保留。 */
export function hostApiUrl(profile: HostProfile, path: string): string {
  if (path.startsWith('/')) return path
  const base = profile.apiBase.endsWith('/')
    ? profile.apiBase.slice(0, -1)
    : profile.apiBase
  return base + '/' + path
}

/** SSE URL：替换 {id}，after 作为续传游标。 */
export function sessionEventsUrl(profile: HostProfile, sessionId: string, after = 0): string {
  const base = profile.sse.events.replace('{id}', encodeURIComponent(sessionId))
  return base + (base.includes('?') ? '&' : '?') + 'after=' + Math.max(0, after)
}

/** /meta 不可用时的安全本地默认值（本地开发/旧后端）。 */
export const LOCAL_HOST_FALLBACK: HostProfile = {
  schemaVersion: 1,
  host: 'local',
  apiBase: '/api',
  auth: { mode: 'none' },
  sse: { events: '/api/sessions/{id}/events', auth: 'none' },
  capabilities: [
    'chat', 'diagnosis', 'backtest', 'batch', 'quant', 'data',
    'data_backfill', 'setup', 'reports', 'sectors', 'watchlist',
    'portfolio', 'portfolio_trade', 'scheduler', 'memory', 'profile',
    'metrics', 'content_index', 'site_recipes',
  ],
  limits: { maxDiagnosisCodes: 5 },
  server: { version: '0.1.12' },
}
