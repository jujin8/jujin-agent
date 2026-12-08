import type { DataSourceInfo } from '../api/generated'

/** 数据源台账的筛选条件（页面只读展示，不发请求）。 */
export interface SourceFilter {
  topic?: string | null
  market?: string | null
  search?: string | null
  problemsOnly?: boolean
}

/**
 * 需要关注的数据源：凭证不可用、已被熔断、或**当前连续失败**。
 *
 * <p>累计 `failureCount` 只用于展示历史，不单独判定为问题 —— 一个早就恢复的源
 * 不应永久挂在“问题源”列表里。
 */
export function isProblemSource(s: DataSourceInfo): boolean {
  return !s.available || s.circuitOpen || s.consecutiveFailures > 0
}

export function matchesSource(s: DataSourceInfo, filter: SourceFilter): boolean {
  if (filter.topic && !s.topics.includes(filter.topic)) return false
  if (filter.market && !s.markets.includes(filter.market)) return false
  if (filter.problemsOnly && !isProblemSource(s)) return false
  const q = (filter.search || '').trim().toLowerCase()
  if (q) {
    const hay = `${s.id} ${s.provider}`.toLowerCase()
    if (!hay.includes(q)) return false
  }
  return true
}

export function filterSources(sources: DataSourceInfo[], filter: SourceFilter): DataSourceInfo[] {
  return sources.filter((s) => matchesSource(s, filter))
}

export interface SourceSummary {
  total: number
  routing: number
  unavailable: number
  circuitOpen: number
  paid: number
  freeTier: number
  problems: number
}

export function summarizeSources(sources: DataSourceInfo[]): SourceSummary {
  return {
    total: sources.length,
    routing: sources.filter((s) => s.routingEnabled).length,
    unavailable: sources.filter((s) => !s.available).length,
    circuitOpen: sources.filter((s) => s.circuitOpen).length,
    paid: sources.filter((s) => s.costTier === 'PAID').length,
    freeTier: sources.filter((s) => s.costTier === 'FREE_TIER').length,
    problems: sources.filter(isProblemSource).length,
  }
}

/** 台账里出现过的 topic（排序去重），用于筛选下拉。 */
export function collectTopics(sources: DataSourceInfo[]): string[] {
  return [...new Set(sources.flatMap((s) => s.topics))].sort()
}

/** 台账里出现过的市场（CN/US/HK 保持固定顺序，其余按字典序）。 */
export function collectMarkets(sources: DataSourceInfo[]): string[] {
  const order = ['CN', 'US', 'HK']
  const seen = new Set(sources.flatMap((s) => s.markets))
  return [...seen].sort((a, b) => {
    const ia = order.indexOf(a)
    const ib = order.indexOf(b)
    if (ia !== -1 || ib !== -1) return (ia === -1 ? 99 : ia) - (ib === -1 ? 99 : ib)
    return a.localeCompare(b)
  })
}

/** 截断展示文本（title 里仍有完整值）。 */
export function truncate(text: string | null | undefined, max = 60): string {
  const s = (text ?? '').trim()
  if (!s) return '—'
  return s.length > max ? s.slice(0, max - 1) + '…' : s
}
