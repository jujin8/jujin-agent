<template>
  <NCard size="small">
    <template #header>
      <div class="card-hdr">
        <span style="font-weight:600">策略回测</span>
        <NSpace :size="6">
          <NSelect v-model:value="btStrategy" :options="btStrategyOptions" size="tiny" style="width:90px" />
          <NButton @click="runBacktest" size="tiny" type="primary" :loading="btLoading">运行</NButton>
          <NButton size="tiny" text @click="$router.push('/')">✕</NButton>
        </NSpace>
      </div>
    </template>
    <div v-if="btResult" class="bt-metrics">
      <div class="bt-metric"><span class="bt-label">总收益</span><span class="bt-val" :class="(btResult.metrics?.totalReturn ?? 0) >= 0 ? 'up' : 'down'">{{ fmtPct(btResult.metrics?.totalReturn) }}</span></div>
      <div class="bt-metric"><span class="bt-label">基准</span><span class="bt-val">{{ fmtPct(btResult.metrics?.benchmarkReturn) }}</span></div>
      <div class="bt-metric"><span class="bt-label">年化</span><span class="bt-val">{{ fmtPct(btResult.metrics?.annualizedReturn) }}</span></div>
      <div class="bt-metric"><span class="bt-label">夏普</span><span class="bt-val">{{ btResult.metrics?.sharpe?.toFixed?.(2) }}</span></div>
      <div class="bt-metric"><span class="bt-label">回撤</span><span class="bt-val down">{{ fmtPct(btResult.metrics?.maxDrawdown) }}</span></div>
      <div class="bt-metric"><span class="bt-label">胜率</span><span class="bt-val">{{ fmtPct(btResult.metrics?.winRate) }}</span></div>
    </div>
    <div v-if="btLoading" style="padding:20px;text-align:center;color:#888">回测计算中（约 1-2 分钟）...</div>
    <div v-if="btResult?.records?.length" style="margin-top:10px">
      <BacktestNavChart :records="btResult.records" :benchmark-code="btResult.config?.benchmarkCode" />
    </div>
    <div v-if="btResult?.records?.length" style="margin-top:8px">
      <NDataTable size="small" :columns="btPeriodColumns" :data="btPeriodData" :max-height="220" />
    </div>
    <div v-if="btResult?.trades?.length" style="margin-top:10px">
      <div style="font-weight:600;margin-bottom:4px">交易明细（{{ btResult.trades.length }} 笔平仓）</div>
      <NDataTable size="small" :columns="btTradeColumns" :data="btResult.trades" :max-height="260" />
    </div>
  </NCard>
</template>
<script setup lang="ts">

function yearAgo(): string {
  const d = new Date()
  d.setFullYear(d.getFullYear() - 1)
  return d.toISOString().slice(0, 10)
}

import { computed, h, onUnmounted, ref } from 'vue'
import { api } from '../api/client'
import { NCard, NDataTable, NButton, NSpace, NSelect } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'
import BacktestNavChart from '../components/BacktestNavChart.vue'
import type { QuantBacktestProgress, QuantBacktestSubmit } from '../api/generated'

const btStrategy = ref('momentum')
const btStrategyOptions = [
  { label: '价值型', value: 'value' },
  { label: '动量型', value: 'momentum' },
  { label: 'GARP', value: 'garp' },
  { label: 'AIGU', value: 'aigu' },
]
interface BtMetrics {
  totalReturn?: number
  benchmarkReturn?: number
  annualizedReturn?: number
  sharpe?: number
  maxDrawdown?: number
  winRate?: number
}
interface BtRecord {
  date?: string
  nav?: number
  benchmarkNav?: number
  positionValue?: number
  cash?: number
  positionCount?: number
}
interface BtTrade {
  date?: string
  code?: string
  name?: string
  exitReason?: string
  detail?: string
  shares?: number
  entryPrice?: number
  exitPrice?: number
  pnl?: number
  pnlPct?: number
  holdingDays?: number
}
interface BtResult {
  metrics?: BtMetrics
  records?: BtRecord[]
  trades?: BtTrade[]
  config?: { benchmarkCode?: string }
}
const btLoading = ref(false)
const btResult = ref<BtResult | null>(null)
let disposed = false
let cancelSleep: (() => void) | null = null

onUnmounted(() => {
  disposed = true
  cancelSleep?.()
  cancelSleep = null
})

function cancellableSleep(ms: number): Promise<void> {
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      cancelSleep = null
      resolve()
    }, ms)
    cancelSleep = () => {
      clearTimeout(timer)
      cancelSleep = null
      resolve()
    }
  })
}

const btPeriodColumns: DataTableColumns = [
  { title: '日期', key: 'date', width: 96 },
  { title: '组合净值', key: 'nav', width: 84, render: (r: any) => r.nav?.toFixed?.(4) },
  { title: '基准净值', key: 'benchmarkNav', width: 84, render: (r: any) => r.benchmarkNav?.toFixed?.(4) },
  {
    title: '仓位%', key: 'weight', width: 72,
    render: (r: any) => r.nav > 0 ? ((r.positionValue / r.nav) * 100).toFixed(1) + '%' : '-',
  },
  { title: '现金%', key: 'cash', width: 72, render: (r: any) => r.nav > 0 ? ((r.cash / r.nav) * 100).toFixed(1) + '%' : '-' },
  { title: '持仓数', key: 'positionCount', width: 64 },
]
const btPeriodData = computed(() => btResult.value?.records?.slice() ?? [])

const btTradeColumns: DataTableColumns = [
  { title: '日期', key: 'date', width: 96 },
  { title: '代码', key: 'code', width: 72 },
  { title: '名称', key: 'name', width: 84 },
  { title: '方向', key: 'exitReason', width: 76 },
  {
    title: '股数', key: 'shares', width: 64,
    render: (r: any) => (r.shares ?? 0).toLocaleString(),
  },
  { title: '入场价', key: 'entryPrice', width: 72, render: (r: any) => r.entryPrice?.toFixed?.(2) },
  { title: '出场价', key: 'exitPrice', width: 72, render: (r: any) => r.exitPrice?.toFixed?.(2) },
  {
    title: '盈亏', key: 'pnl', width: 88,
    render: (r: any) => {
      const v = r.pnl ?? 0
      return h('span', { style: { color: v >= 0 ? '#d03050' : '#18a058', fontWeight: 600 } },
        `${v >= 0 ? '+' : ''}${v.toFixed(2)}`)
    },
  },
  {
    title: '盈亏%', key: 'pnlPct', width: 72,
    render: (r: any) => {
      const v = r.pnlPct ?? 0
      return h('span', { style: { color: v >= 0 ? '#d03050' : '#18a058', fontWeight: 600 } },
        `${v >= 0 ? '+' : ''}${v.toFixed(2)}%`)
    },
  },
  { title: '持仓天数', key: 'holdingDays', width: 72 },
]

function fmtPct(v: number | null | undefined) {
  if (v == null) return '-'
  return (v >= 0 ? '+' : '') + (v * 100).toFixed(1) + '%'
}

async function runBacktest() {
  if (disposed) return
  btLoading.value = true
  btResult.value = null
  try {
    // 后端为异步 202：立即返回 {status, runId, totalDays}，结果在 /api/backtest/results/{runId}
    const start = await api.post<QuantBacktestSubmit>(
      `/api/backtest/run?strategy=${btStrategy.value}&topN=30&start=${yearAgo()}`)
    if (disposed) return
    if (!start.runId) throw new Error('回测启动失败: 无 runId')
    // 轮询进度（每秒一次）直到 running=false
    let running = true
    let miss = 0
    while (running) {
      if (disposed) return
      await cancellableSleep(1000)
      if (disposed) return
      const p = await api.get<QuantBacktestProgress>(
        `/api/backtest/progress?runId=${start.runId}`).catch(() => null)
      if (disposed) return
      if (p) {
        running = !!p.running
        miss = 0
      } else if (++miss >= 3) {
        throw new Error('回测进度查询连续失败（服务重启或 runId 失效）')
      }
    }
    // 取结果
    const result = await api.get<BtResult & { error?: string }>(
      `/api/backtest/results/${start.runId}`)
    if (disposed) return
    if (result.error) throw new Error(result.error)
    btResult.value = result
  } catch (e: unknown) {
    if (!disposed) alert('回测失败: ' + ((e as Error).message ?? String(e)))
  } finally {
    if (!disposed) btLoading.value = false
  }
}
</script>
<style scoped>
.card-hdr { display: flex; align-items: center; justify-content: space-between; width: 100%; }
.bt-metrics { display: grid; grid-template-columns: 1fr 1fr 1fr; gap: 6px; }
.bt-metric { background: #1a1a2e; border-radius: 4px; padding: 6px 8px; display: flex; flex-direction: column; align-items: center; }
.bt-label { font-size: 11px; color: #888; }
.bt-val { font-size: 14px; font-weight: 700; }
.bt-val.up { color: #d03050; }
.bt-val.down { color: #18a058; }
</style>
