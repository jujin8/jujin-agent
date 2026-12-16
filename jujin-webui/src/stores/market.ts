import { defineStore } from 'pinia'
import { ref } from 'vue'
import { api, toQuery } from '../api/client'
import type { KlineBar, MarketQuote, ScreenSignal, SearchResponse, Watchlist } from '../api/generated'

export type Market = 'CN' | 'US' | 'HK'

/** 轻量级股票管线标识 — 对应 Java StockIdentity。 */
export interface StockIdentity {
  code: string
  name: string
  market: string
}

/** 股票完整参考数据 — 对应 Java StockInfo。 */
export interface StockInfo {
  identity: StockIdentity
  exchange: string
  board: string
  area: string
  industry: string | null
  conceptTags: string[]
}

export const useMarketStore = defineStore('market', () => {
  const quotes = ref<MarketQuote[]>([])
  const kline = ref<KlineBar[]>([])
  const signals = ref<ScreenSignal[]>([])
  const loading = ref(false)
  const actionError = ref('')
  const activeMarket = ref<Market>('CN')
  const selectedCode = ref('')     // 当前选中的股票代码,HomeView/AppHeader 共享
  const apiBase = '/api'

  // ── Watchlist (fetched from backend, with fallback) ────
  const watchlistCache = ref<Record<string, string[]>>({})

  async function loadWatchlist(market: Market): Promise<string[]> {
    try {
      const data = await api.get<Watchlist>(`/api/watchlist/${market}`)
      const stocks = data?.stocks || []
      watchlistCache.value[market] = stocks
      return stocks
    } catch {
      return watchlistCache.value[market] || []
    }
  }

  // ── Quote fetching ────────────────────────────────────
  let quoteSeq = 0
  let klineSeq = 0
  let searchSeq = 0
  async function fetchQuotes(market?: Market) {
    const m = market || activeMarket.value
    const seq = ++quoteSeq
    const codes = await loadWatchlist(m)
    if (seq !== quoteSeq) return
    if (!codes.length) { quotes.value = []; loading.value = false; return } // 空自选不发 ?codes=（旧版 400 的 body 直接进数组）
    loading.value = true
    try {
      const path = m === 'US' ? '/us/quotes/batch' : m === 'HK' ? '/hk/quotes/batch' : '/quotes/batch'
      const body = await api.get<MarketQuote[] | Record<string, MarketQuote>>(
        `${apiBase}${path}?codes=${codes.join(',')}`)
      if (seq !== quoteSeq) return
      quotes.value = Array.isArray(body) ? body : Object.values(body)
    } catch {
      if (seq === quoteSeq) quotes.value = []
    } finally {
      if (seq === quoteSeq) loading.value = false
    }
  }

  // ── K-line ────────────────────────────────────────────
  async function fetchKLine(code: string, market?: Market) {
    const m = market || activeMarket.value
    const seq = ++klineSeq
    try {
      const path = m === 'US' ? `/us/kline/${code}?bars=120`
        : m === 'HK' ? `/hk/kline/${code}?range=6mo`
        : `/quote/${code}/kline?bars=250`
      const bars = await api.get<KlineBar[]>(`${apiBase}${path}`)
      if (seq === klineSeq) kline.value = bars
    } catch {
      if (seq === klineSeq) kline.value = []
    }
  }

  // ── Screener ──────────────────────────────────────────
  async function runScreener() {
    actionError.value = ''
    try {
      signals.value = await api.get<ScreenSignal[]>(`${apiBase}/screen`)
    } catch (e: any) {
      actionError.value = '获取选股信号失败：' + (e?.message || '网络错误')
    }
  }

  // ── Watchlist management ─────────────────────────────
  // 后端接口是整表替换（stocks=全量），客户端 RMW 必须按市场串行，否则并发添加/删除互相覆盖。
  const watchlistQueues: Record<string, Promise<void>> = {}
  function serializeWatchlist(market: Market, action: () => Promise<void>): Promise<void> {
    const prev = watchlistQueues[market] || Promise.resolve()
    const next = prev.catch(() => {}).then(action)
    watchlistQueues[market] = next.catch(() => {})
    return next
  }

  async function addToWatchlist(market: Market, code: string) {
    actionError.value = ''
    try {
      await serializeWatchlist(market, async () => {
        const current = [...(await loadWatchlist(market))]
        if (current.includes(code)) return
        const next = [...current, code]
        await api.post(`/api/watchlist/${market}?stocks=${next.join(',')}`)
        watchlistCache.value[market] = next
        await fetchQuotes(market)
      })
    } catch (e: any) {
      actionError.value = '添加自选失败：' + (e?.message || '网络错误')
    }
  }

  async function removeFromWatchlist(market: Market, code: string) {
    actionError.value = ''
    try {
      await serializeWatchlist(market, async () => {
        const current = [...(await loadWatchlist(market))].filter(c => c !== code)
        await api.post(`/api/watchlist/${market}?stocks=${current.join(',')}`)
        watchlistCache.value[market] = current
        await fetchQuotes(market)
      })
    } catch (e: any) {
      actionError.value = '移除自选失败：' + (e?.message || '网络错误')
    }
  }

  // ── Stock search ──────────────────────────────────────
  const searchResults = ref<StockIdentity[]>([])

  async function searchStocks(query: string) {
    const seq = ++searchSeq
    if (!query || query.length < 1) { searchResults.value = []; return }
    try {
      const data = await api.get<SearchResponse>(
        `/api/search` + toQuery({ q: query, limit: 8 }))
      if (seq === searchSeq) searchResults.value = data?.results || []
    } catch {
      if (seq === searchSeq) searchResults.value = []
    }
  }

  // ── Market switching ──────────────────────────────────
  function switchMarket(market: Market) {
    activeMarket.value = market
    quotes.value = []
    kline.value = []
    signals.value = []
    fetchQuotes(market)
  }

  return {
    quotes, kline, signals, loading, actionError, activeMarket, selectedCode, searchResults,
    loadWatchlist, fetchQuotes, fetchKLine, runScreener, switchMarket,
    addToWatchlist, removeFromWatchlist, searchStocks,
  }
})
