import { describe, expect, it } from 'vitest'
import type { DataSourceInfo } from '../../api/generated'
import {
  collectMarkets,
  collectTopics,
  filterSources,
  isProblemSource,
  summarizeSources,
  truncate,
} from '../dataSources'

function source(over: Partial<DataSourceInfo>): DataSourceInfo {
  return {
    id: 'id',
    provider: 'provider',
    mode: 'LIVE',
    asOf: 'NONE',
    costTier: 'FREE',
    topics: ['KLINE_DAILY'],
    markets: ['CN'],
    writeBackMarkets: ['CN'],
    registrationOrder: 0,
    available: true,
    circuitOpen: false,
    routingEnabled: true,
    consecutiveFailures: 0,
    successCount: 0,
    failureCount: 0,
    lastSuccess: null,
    lastFailure: null,
    lastLatencyMs: null,
    briefError: '-',
    authEnv: null,
    notes: '',
    ...over,
  }
}

const sources: DataSourceInfo[] = [
  source({ id: 'tencent-fq-kline', provider: 'tencent', topics: ['KLINE_DAILY'], markets: ['CN'] }),
  source({
    id: 'sina-kline', provider: 'sina', topics: ['KLINE_DAILY'], markets: ['US'],
    costTier: 'FREE_TIER', writeBackMarkets: [],
  }),
  source({
    id: 'infoway-fundamentals',
    provider: 'infoway',
    topics: ['FINANCIALS'],
    markets: ['CN', 'US', 'HK'],
    costTier: 'PAID',
    available: false,
    routingEnabled: false,
  }),
  source({
    id: 'db-kline',
    provider: 'local',
    mode: 'LOCAL_CACHE',
    topics: ['KLINE_DAILY'],
    failureCount: 2,
    consecutiveFailures: 2,
  }),
  source({ id: 'eastmoney-news', provider: 'eastmoney', topics: ['NEWS'], circuitOpen: true, routingEnabled: false }),
  // 历史失败已恢复：failureCount 只用于展示，不算问题源
  source({ id: 'recovered-source', provider: 'recovered', failureCount: 5, consecutiveFailures: 0 }),
]

describe('filterSources', () => {
  it('filters by topic and market', () => {
    expect(filterSources(sources, { topic: 'KLINE_DAILY' }).map((s) => s.id)).toEqual([
      'tencent-fq-kline',
      'sina-kline',
      'db-kline',
      'recovered-source',
    ])
    expect(filterSources(sources, { market: 'US' }).map((s) => s.id)).toEqual([
      'sina-kline',
      'infoway-fundamentals',
    ])
  })

  it('searches id and provider, case-insensitively', () => {
    expect(filterSources(sources, { search: 'INFOWAY' }).map((s) => s.id)).toEqual([
      'infoway-fundamentals',
    ])
    expect(filterSources(sources, { search: 'eastmoney' }).map((s) => s.id)).toEqual([
      'eastmoney-news',
    ])
  })

  it('problemsOnly keeps unavailable, circuit-open and failed sources', () => {
    const ids = filterSources(sources, { problemsOnly: true }).map((s) => s.id)
    expect(ids).toEqual(['infoway-fundamentals', 'db-kline', 'eastmoney-news'])
  })

  it('combines filters and returns empty when nothing matches', () => {
    expect(filterSources(sources, { topic: 'NEWS', market: 'US' })).toEqual([])
  })
})

describe('summarizeSources', () => {
  it('counts routing, unavailable, circuit and cost tiers', () => {
    expect(summarizeSources(sources)).toEqual({
      total: 6,
      routing: 4,
      unavailable: 1,
      circuitOpen: 1,
      paid: 1,
      freeTier: 1,
      problems: 3,
    })
  })
})

describe('collect options', () => {
  it('lists topics sorted and markets in CN/US/HK order', () => {
    expect(collectTopics(sources)).toEqual(['FINANCIALS', 'KLINE_DAILY', 'NEWS'])
    expect(collectMarkets(sources)).toEqual(['CN', 'US', 'HK'])
  })
})

describe('truncate', () => {
  it('keeps short text and shortens long text with ellipsis', () => {
    expect(truncate('ok')).toBe('ok')
    expect(truncate('')).toBe('—')
    const out = truncate('x'.repeat(100), 10)
    expect(out).toHaveLength(10)
    expect(out.endsWith('…')).toBe(true)
  })
})

describe('isProblemSource', () => {
  it('flags unavailable, circuit-open and consecutive failures only', () => {
    expect(isProblemSource(sources[0])).toBe(false)
    expect(isProblemSource(sources[2])).toBe(true)
    expect(isProblemSource(sources[4])).toBe(true)
    // 累计失败但已恢复：不算问题
    expect(isProblemSource(source({ failureCount: 5, consecutiveFailures: 0 }))).toBe(false)
    expect(isProblemSource(source({ consecutiveFailures: 1 }))).toBe(true)
  })
})
