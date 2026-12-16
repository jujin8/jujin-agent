<template>
  <div class="main-grid">
    <div class="left-panel">
      <NCard size="small" class="card-full">
        <template #header>
          <div class="card-hdr">
            <span>{{ mktLabel }}行情</span>
            <NSpace align="center" :size="8">
              <NTag size="tiny" :bordered="false">{{ marketStore.quotes.length }} 只</NTag>
              <NAutoComplete
                v-model:value="searchQuery"
                :options="searchOptions"
                :loading="searchLoading"
                placeholder="添加自选..."
                @update:value="onSearchInput"
                @select="onSearchSelect"
                size="small"
                style="width:200px"
              />
            </NSpace>
          </div>
        </template>
        <NAlert v-if="marketStore.actionError" type="warning" :show-icon="false" style="margin-bottom:8px">
          {{ marketStore.actionError }}
        </NAlert>
        <NDataTable :columns="quoteColumns" :data="marketStore.quotes" :loading="marketStore.loading"
          size="small" :row-props="rp"
          :row-class-name="rowCls" />
      </NCard>
    </div>

    <div class="right-panel">
      <DiagnosisPanel v-if="diagStore.diagnosis || diagStore.diagLoading" />

      <NCard v-if="marketStore.kline.length" title="K线图" size="small" class="card-kline">
        <template #header-extra>
          <span v-if="selectedCode" class="chart-label">{{ selectedCode }}</span>
        </template>
        <KLineChart :data="marketStore.kline" :indicators="chartIndicators" />
      </NCard>

      <NCard v-if="marketStore.activeMarket==='CN'" title="技术指标" size="small" class="card-indicator">
        <template #header-extra>
          <NSpace :size="4">
            <NButton size="tiny" :type="indName==='macd'?'primary':'default'" @click="fetchCnIndicator('macd')">MACD</NButton>
            <NButton size="tiny" :type="indName==='rsi'?'primary':'default'" @click="fetchCnIndicator('rsi')">RSI</NButton>
            <NButton size="tiny" :type="indName==='kdj'?'primary':'default'" @click="fetchCnIndicator('kdj')">KDJ</NButton>
            <NButton size="tiny" :type="indName==='boll'?'primary':'default'" @click="fetchCnIndicator('boll')">BOLL</NButton>
            <NButton size="tiny" :type="indName==='ma'?'primary':'default'" @click="fetchCnIndicator('ma')">MA</NButton>
          </NSpace>
        </template>
        <NDataTable v-if="indicatorData.length" :data="indicatorData.slice(-20)" size="small"
          :columns="indColumns" :max-height="220" />
        <NEmpty v-if="!indicatorData.length" description="选择指标查看" style="padding:20px" />
      </NCard>

      <NCard v-if="marketStore.activeMarket==='CN'" title="选股信号" size="small" class="card-indicator">
        <template #header-extra><NButton size="tiny" @click="marketStore.runScreener()">运行</NButton></template>
        <NDataTable v-if="marketStore.signals.length" :columns="sc" :data="marketStore.signals" size="small" />
        <NEmpty v-if="!marketStore.signals.length" description="点击「运行」获取 MA 金叉信号" style="padding:20px" />
      </NCard>

      <NCard v-if="marketStore.activeMarket!=='CN'" title="技术指标" size="small" class="card-indicator">
        <template #header-extra>
          <NSpace :size="4">
            <NButton size="tiny" :type="indName==='macd'?'primary':'default'" @click="fetchIndicator('macd')">MACD</NButton>
            <NButton size="tiny" :type="indName==='rsi'?'primary':'default'" @click="fetchIndicator('rsi')">RSI</NButton>
            <NButton size="tiny" :type="indName==='kdj'?'primary':'default'" @click="fetchIndicator('kdj')">KDJ</NButton>
            <NButton size="tiny" :type="indName==='boll'?'primary':'default'" @click="fetchIndicator('boll')">BOLL</NButton>
            <NButton size="tiny" :type="indName==='ma'?'primary':'default'" @click="fetchIndicator('ma')">MA</NButton>
          </NSpace>
        </template>
        <NDataTable v-if="indicatorData.length" :data="indicatorData.slice(-20)" size="small"
          :columns="indColumns" :max-height="220" />
        <NEmpty v-if="!indicatorData.length" description="点击左侧行情列表中的股票，再选择指标查看" style="padding:20px" />
      </NCard>

      <NCard v-if="selectedCode && diagStore.diagHistory.length" title="诊股历史" size="small" class="card-indicator">
        <NDataTable size="small" :data="diagStore.diagHistory" :columns="histColumns" :max-height="300" />
      </NCard>

      <NCard v-if="selectedCode && memoryEntry" title="反思历史" size="small" class="card-indicator">
        <div class="reflection-entry">
          <div class="reflection-hdr">
            <span class="reflection-decision" :class="memoryEntry.decision">{{ decisionLabel(memoryEntry.decision) }}</span>
            <span class="reflection-date">{{ memoryEntry.date }}</span>
            <span v-if="memoryEntry.rawReturn" class="reflection-return"
              :class="memoryEntry.rawReturn.startsWith('+')?'up':'down'">{{ memoryEntry.rawReturn }}</span>
            <span v-if="memoryEntry.alphaReturn" class="reflection-alpha">α {{ memoryEntry.alphaReturn }}</span>
            <NButton v-if="memoryEntry.pending" size="tiny" type="primary"
              @click="triggerReflect(memoryEntry.ticker)" :loading="reflectLoading">反思</NButton>
            <NButton v-else size="tiny" text @click="memoryEntry._expand = !memoryEntry._expand">
              {{ memoryEntry._expand ? '收起' : '展开反思' }}
            </NButton>
          </div>
          <div v-if="memoryEntry.pending" class="reflection-pending">
            等待下次诊断或点击「反思」计算实际收益
          </div>
          <div v-if="memoryEntry.reflection && memoryEntry._expand" class="reflection-body">
            <pre class="reflection-text">{{ memoryEntry.reflection }}</pre>
          </div>
          <div v-if="!memoryEntry.reflection && !memoryEntry.pending && memoryEntry._expand" class="reflection-body" style="color:#666">
            暂无反思内容
          </div>
        </div>
      </NCard>

      <SectorPanel />

      <NCard v-if="!marketStore.kline.length && (!marketStore.signals.length || marketStore.activeMarket!=='CN')"
        size="small" class="card-placeholder">
        <NEmpty description="点击左侧股票查看 K 线，或输入代码点击「诊股」获取 AI 分析" />
      </NCard>
    </div>
  </div>
</template>

<script setup lang="ts">

import { computed, h, ref } from 'vue'
import { api } from '../api/client'
import type { IndicatorRow, IndicatorSeries, MemoryDetail, MemoryReflect } from '../api/generated'
import { NAlert, NCard, NDataTable, NButton, NSpace, NTag, NEmpty, NAutoComplete } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'
import KLineChart from '../components/KLineChart.vue'
import SectorPanel from '../components/SectorPanel.vue'
import DiagnosisPanel from '../components/DiagnosisPanel.vue'
import { useMarketStore } from '../stores/market'
import { useDiagnosisStore } from '../stores/diagnosis'
import { useUiStore } from '../stores/ui'

const marketStore = useMarketStore()
const diagStore = useDiagnosisStore()
const uiStore = useUiStore()

const selectedCode = computed({
  get: () => marketStore.selectedCode,
  set: (v: string) => { marketStore.selectedCode = v },
})
const indicatorData = ref<IndicatorRow[]>([])
const indColumns = ref<DataTableColumns>([])
const indName = ref('')
const chartIndicators = ref<any>(null)
// 记忆卡片的本地展开状态跟着条目走；`_expand` 是视图自己的，不属于 API
type MemoryRow = MemoryDetail & { _expand?: boolean }
const memoryEntry = ref<MemoryRow | null>(null)
const reflectLoading = ref(false)

// ── Search ──
const searchQuery = ref('')
const searchLoading = ref(false)
let searchTimer: ReturnType<typeof setTimeout> | null = null

const searchOptions = computed(() =>
  marketStore.searchResults.map(r => ({
    label: `${r.code}  ${r.name}`,
    value: r.code,
  }))
)

function onSearchInput(v: string) {
  searchQuery.value = v
  if (searchTimer) clearTimeout(searchTimer)
  if (v && v.length >= 1) searchLoading.value = true
  searchTimer = setTimeout(async () => {
    await marketStore.searchStocks(v)
    searchLoading.value = false
  }, 200)
}

function onSearchSelect(code: string) {
  marketStore.addToWatchlist(marketStore.activeMarket, code)
  searchQuery.value = ''
  marketStore.searchResults = []
}

const mktLabel = computed(() =>
  marketStore.activeMarket === 'US' ? '美股' : marketStore.activeMarket === 'HK' ? '港股' : 'A股')

// ── Quote columns ──
const delCol = { title: '', key: '_del', width: 22, render: (r: any) =>
  h('span', { style: 'cursor:pointer;color:#d03050;font-size:12px;line-height:1',
    innerHTML: '&#x2716;',
    onClick: (e: Event) => { e.stopPropagation(); marketStore.removeFromWatchlist(marketStore.activeMarket, r.code||r.ticker) } }) }

const quoteColumns = computed<DataTableColumns>(() => {
  if (marketStore.activeMarket === 'US') return [
    delCol,
    { title: '代码', key: 'code', minWidth: 0 },
    { title: '名称', key: 'name', width: 72, ellipsis: { tooltip: true } },
    { title: '现价', key: 'curPrice', width: 80, render: (r: any) => r.curPrice?.toFixed?.(2) ?? '-' },
    { title: '涨跌%', key: 'changePct', width: 76, render: (r: any) => {
      const v = r.changePct; if (v == null) return '-'
      const color = +v > 0 ? '#d03050' : +v < 0 ? '#18a058' : '#999'
      return h('span', { style: { color, fontWeight: '500' } }, (+v > 0 ? '+' : '') + (+v).toFixed(2) + '%')
    }},
    { title: 'PE', key: 'pe', width: 60, render: (r: any) => {
      const v = r.pe; if (v == null) return '-'
      return +v < 0 ? Math.round(v) : (+v).toFixed(1)
    }},
    { title: 'PE(TTM)', key: 'peTtm', width: 68, render: (r: any) => {
      const v = r.peTtm; if (v == null) return '-'
      return +v < 0 ? Math.round(v) : (+v).toFixed(1)
    }},
    { title: '52周高', key: 'high52w', width: 66, render: (r: any) => r.high52w?.toFixed?.(1) ?? '-' },
    { title: '52周低', key: 'low52w', width: 66, render: (r: any) => r.low52w?.toFixed?.(1) ?? '-' },
    { title: '市值', key: 'marketCap', width: 72, align: 'right', render: (r: any) => {
      const v = r.marketCap; if (v == null) return '-'
      const n = +v; if (n > 1e12) return (n/1e12).toFixed(2)+'T'
      if (n > 1e9) return (n/1e9).toFixed(1)+'B'; return (n/1e8).toFixed(1)+'亿'
    }},
  ]
  if (marketStore.activeMarket === 'HK') return [
    delCol,
    { title: '代码', key: 'code', minWidth: 0 },
    { title: '名称', key: 'name', width: 72, ellipsis: { tooltip: true } },
    { title: '现价', key: 'curPrice', width: 80, render: (r: any) => r.curPrice?.toFixed?.(2) ?? '-' },
    { title: '涨跌%', key: 'changePct', width: 76, render: (r: any) => {
      const v = r.changePct; if (v == null) return '-'
      const color = +v > 0 ? '#d03050' : +v < 0 ? '#18a058' : '#999'
      return h('span', { style: { color, fontWeight: '500' } }, (+v > 0 ? '+' : '') + (+v).toFixed(2) + '%')
    }},
    { title: 'PE', key: 'pe', width: 60, render: (r: any) => {
      const v = r.pe; if (v == null) return '-'
      return +v < 0 ? Math.round(v) : (+v).toFixed(1)
    }},
    { title: 'PE(TTM)', key: 'peTtm', width: 68, render: (r: any) => {
      const v = r.peTtm; if (v == null) return '-'
      return +v < 0 ? Math.round(v) : (+v).toFixed(1)
    }},
    { title: '最高', key: 'high', width: 64, render: (r: any) => r.high?.toFixed?.(2) ?? '-' },
    { title: '最低', key: 'low', width: 64, render: (r: any) => r.low?.toFixed?.(2) ?? '-' },
    { title: '成交额', key: 'amount', width: 72, align: 'right', render: (r: any) => {
      const v = r.amount; if (v == null) return '-'
      // amount 统一为万元（GlobalQuote / QuoteView）：万元 ÷ 1e4 = 亿元
      return (+v/1e4).toFixed(1)+'亿'
    }},
  ]
  return [
    delCol,
    { title: '代码', key: 'code', minWidth: 0 },
    { title: '名称', key: 'name', width: 72, ellipsis: { tooltip: true } },
    { title: '现价', key: 'curPrice', width: 76, render: (r: any) => r.curPrice?.toFixed(2) },
    { title: '涨跌%', key: 'changePct', width: 76, render: (r: any) => {
      const v = r.curPrice != null && r.lastClose != null
        ? ((r.curPrice - r.lastClose) / r.lastClose * 100) : null
      if (v == null) return '-'
      const color = v > 0 ? '#d03050' : v < 0 ? '#18a058' : '#999'
      return h('span', { style: { color, fontWeight: '500' } }, (v > 0 ? '+' : '') + v.toFixed(2) + '%')
    }},
    { title: 'PE', key: 'pe', width: 60, render: (r: any) => {
      const v = r.pe; if (v == null) return '-'
      return +v < 0 ? Math.round(v) : (+v).toFixed(1)
    }},
    { title: 'PE(TTM)', key: 'peTtm', width: 68, render: (r: any) => {
      const v = r.peTtm; if (v == null) return '-'
      return +v < 0 ? Math.round(v) : (+v).toFixed(1)
    }},
    { title: 'PB', key: 'pb', width: 60, render: (r: any) => r.pb?.toFixed(2) ?? '-' },
    { title: '市值(亿)', key: 'totalValue', width: 72, align: 'right', render: (r: any) => {
      const v = r.totalValue; if (v == null) return '-'
      return (+v).toFixed(0)
    }},
  ]
})

const sc: DataTableColumns = [
  { title: '代码', key: 'code', width: 80 },
  { title: '信号', key: 'screenerName', width: 90 },
  { title: '得分', key: 'score', width: 55, render: (r: any) => r.score?.toFixed?.(0) },
  { title: '理由', key: 'reason', ellipsis: { tooltip: true } },
]

const rp = (row: any) => ({
  style: 'cursor:pointer',
  onClick: () => selectStock(row.code || row.ticker),
})

function rowCls(row: any) {
  const code = row.code || row.ticker
  return code === selectedCode.value ? 'row-selected' : ''
}

let indicatorSeq = 0

function selectStock(code: string) {
  selectedCode.value = code
  indicatorSeq++
  reflectSeq++
  reflectLoading.value = false
  marketStore.fetchKLine(code)
  diagStore.fetchDiagHistory(code)
  if (!diagStore.diagLoading) diagStore.diagnosis = null
  indicatorData.value = []
  indColumns.value = []
  indName.value = ''
  chartIndicators.value = null
  fetchMemory(code)
  fetchChartOverlays(code, marketStore.activeMarket)
}

function extractOverlay(key: string, data: any[]) {
  return data.map((r: any) => ({ time: r.date, value: r[key] }))
}

async function fetchChartOverlays(code: string, mkt: string) {
  const prefix = mkt === 'US' ? 'us' : mkt === 'HK' ? 'hk' : 'cn'
  try {
    const [maR, bollR] = await Promise.all([
      api.get<IndicatorSeries>(`/api/${prefix}/indicator/${code}/ma`),
      api.get<IndicatorSeries>(`/api/${prefix}/indicator/${code}/boll`),
    ])
    if (selectedCode.value !== code || marketStore.activeMarket !== mkt) return
    if (maR.data?.length || bollR.data?.length) {
      chartIndicators.value = {
        ma5: maR.data?.length ? extractOverlay('ma5', maR.data) : [],
        ma10: maR.data?.length ? extractOverlay('ma10', maR.data) : [],
        ma20: maR.data?.length ? extractOverlay('ma20', maR.data) : [],
        boll: bollR.data?.length ? bollR.data.map((r: any) => ({
          time: r.date, upper: r.upper, middle: r.middle, lower: r.lower
        })) : [],
      }
    }
  } catch (e) { console.error('chart overlays:', e) }
}

async function fetchCnIndicator(name: string) {
  const code = selectedCode.value
  if (!code) return
  const seq = ++indicatorSeq
  indName.value = name
  try {
    const json = await api.get<IndicatorSeries>(`/api/cn/indicator/${code}/${name}`)
    if (seq !== indicatorSeq || selectedCode.value !== code) return
    indicatorData.value = json.data || []
    if (json.data?.length) {
      const keys = Object.keys(json.data[0]).filter(k => k !== 'date')
      indColumns.value = [
        { title: '日期', key: 'date', width: 100 },
        ...keys.map(k => ({ title: k, key: k, width: 80, render: (r: any) => {
          const v = r[k]; return v != null ? (+v).toFixed?.(4) ?? v : '-'
        }})),
      ]
    }
  } catch (e) {
    console.error(e)
    if (seq === indicatorSeq && selectedCode.value === code) {
      indicatorData.value = []
      indColumns.value = []
    }
  }
}

async function fetchIndicator(name: string) {
  const code = selectedCode.value
  if (!code) return
  const seq = ++indicatorSeq
  indName.value = name
  const m = marketStore.activeMarket
  const prefix = m === 'US' ? 'us' : 'hk'
  try {
    const json = await api.get<IndicatorSeries>(`/api/${prefix}/indicator/${code}/${name}`)
    if (seq !== indicatorSeq || selectedCode.value !== code) return
    indicatorData.value = json.data || []
    if (json.data?.length) {
      const keys = Object.keys(json.data[0]).filter(k => k !== 'date')
      indColumns.value = [
        { title: '日期', key: 'date', width: 100 },
        ...keys.map(k => ({ title: k, key: k, width: 80, render: (r: any) => {
          const v = r[k]; return v != null ? (+v).toFixed?.(4) ?? v : '-'
        }})),
      ]
    }
  } catch (e) {
    console.error(e)
    if (seq === indicatorSeq && selectedCode.value === code) {
      indicatorData.value = []
      indColumns.value = []
    }
  }
}

async function fetchMemory(code: string) {
  try {
    const styleParam = uiStore.defaultInvestStyle ? `?investStyle=${uiStore.defaultInvestStyle}` : ''
    const entry = await api.get<MemoryDetail>(`/api/memory/${code}${styleParam}`).catch(() => null)
    if (selectedCode.value !== code) return
    memoryEntry.value = entry ? { ...entry, _expand: false } : null
  } catch {
    if (selectedCode.value === code) memoryEntry.value = null
  }
}

let reflectSeq = 0
async function triggerReflect(code: string) {
  const seq = ++reflectSeq
  reflectLoading.value = true
  try {
    const styleParam = uiStore.defaultInvestStyle ? `?investStyle=${uiStore.defaultInvestStyle}` : ''
    // 复盘结果外壳里带的是**复盘后的当前条目**，不是另一份记忆
    const res = await api.post<MemoryReflect>(`/api/memory/${code}/reflect${styleParam}`)
      .catch(() => null)
    if (seq !== reflectSeq || selectedCode.value !== code) return
    if (res?.entry) memoryEntry.value = { ...res.entry, _expand: true }
  } catch (e) { console.error(e) }
  finally { if (seq === reflectSeq) reflectLoading.value = false }
}

function decisionLabel(d: string) {
  return ({ BUY: '买入', OVERWEIGHT: '增持', HOLD: '持有', UNDERWEIGHT: '减持', SELL: '卖出' } as any)[d] || d
}

const histColumns: DataTableColumns = [
  { title: '日期', key: 'date', width: 100 },
  { title: '决策', key: 'decision', width: 90, render: (r: any) => {
    const d = r.decision
    const color = d === 'BUY' || d === 'OVERWEIGHT' ? '#ef5350' : d === 'SELL' || d === 'UNDERWEIGHT' ? '#26a69a' : '#888'
    return h('span', { style: `color:${color};font-weight:600` }, decisionLabel(d))
  }},
  { title: '置信度', key: 'confidence', width: 70, render: (r: any) => r.confidence + '%' },
  { title: '仓位', key: 'position', width: 60, render: (r: any) => r.position + '%' },
]

</script>
