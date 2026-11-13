<template>
  <div class="reports">
    <NCard size="small">
      <template #header>
        <div class="card-hdr">
          <span style="font-weight:600">准确率报告</span>
          <NSpace align="center" :size="8">
            <span class="muted">当前账户：{{ account || '—' }}</span>
            <NSelect v-model:value="source" :options="sourceOptions" size="small"
              style="width:112px" @update:value="onSourceChange" />
            <NPopconfirm v-if="backfillCommand && source === 'diagnosis'"
              @positive-click="runBackfill">
              <template #trigger>
                <NButton size="small" type="primary" secondary :loading="backfillLoading">
                  {{ backfillCommand.label }}
                </NButton>
              </template>
              {{ backfillCommand.description }} 确认执行？
            </NPopconfirm>
            <NButton v-if="refreshCalibrationCommand" size="small" secondary
              :loading="refreshCalibrationLoading" @click="runRefreshCalibration">
              {{ refreshCalibrationCommand.label }}
            </NButton>
            <NButton v-if="exportCommand" size="small" secondary
              :loading="exportLoading" @click="exportReport">
              {{ exportCommand.label }}
            </NButton>
            <NButton size="small" secondary :loading="loading" @click="load">刷新</NButton>
          </NSpace>
        </div>
      </template>

      <NAlert v-if="error" type="error" :show-icon="false" style="margin-bottom:12px">
        {{ error }}
      </NAlert>
      <NAlert v-if="pendingError" type="warning" :show-icon="false" style="margin-bottom:12px">
        {{ pendingError }}
      </NAlert>
      <NAlert v-if="commandError" type="error" :show-icon="false" style="margin-bottom:12px">
        {{ commandError }}
      </NAlert>
      <NAlert v-if="commandMessage" type="success" :show-icon="false" style="margin-bottom:12px">
        {{ commandMessage }}
      </NAlert>

      <template v-if="stats">
        <div class="summary">
          <div class="stat">
            <div class="stat-value">{{ stats.totalRows }}</div>
            <div class="stat-label">可用已回填</div>
          </div>
          <div class="stat">
            <div class="stat-value warn">{{ stats.excludedRows }}</div>
            <div class="stat-label">质量不可用/未知</div>
          </div>
          <div class="stat">
            <div class="stat-value">{{ stats.directionalTotal }}</div>
            <div class="stat-label">方向样本</div>
          </div>
          <div class="stat">
            <div class="stat-value">{{ stats.unknownConfidenceRows }}</div>
            <div class="stat-label">未知置信度</div>
          </div>
        </div>

        <div v-if="qualityTags.length" class="quality-row">
          <span class="muted">已回填质量分布：</span>
          <NTag v-for="q in qualityTags" :key="q.key" size="small" :type="q.type" bordered>
            {{ q.key }} {{ q.count }}
          </NTag>
        </div>

        <NAlert
          v-if="stats.totalRows === 0"
          type="warning"
          :show-icon="false"
          style="margin:12px 0"
        >
          <b>暂无可统计样本</b>：{{ source === 'backtest' ? '回测样本' : '真实诊断' }}
          可用已回填 0 条，质量不可用/未知 {{ stats.excludedRows }} 条。
          <template v-if="pending">
            另有 {{ pending.count }} 条待回填<template v-if="earliestDue">，最早到期 {{ earliestDue }}</template>。
          </template>
          未回填不是失败，也不等于 0% 胜率。
        </NAlert>

        <template v-if="stats.totalRows > 0">
          <div class="section-title">策略统计</div>
          <NDataTable
            v-if="(stats.byStrategy || []).length"
            :columns="strategyColumns"
            :data="stats.byStrategy || []"
            :pagination="false"
            :bordered="false"
            size="small"
          />
          <div v-else class="empty">暂无可用的策略分组数据。</div>

          <div class="section-title">持有期统计</div>
          <NDataTable
            v-if="(stats.byHorizon || []).length"
            :columns="horizonColumns"
            :data="stats.byHorizon || []"
            :pagination="false"
            :bordered="false"
            size="small"
          />
          <div v-else class="empty">暂无可用的持有期分组数据。</div>

          <div class="section-title">置信度校准</div>
          <NDataTable
            v-if="(stats.calibration || []).length"
            :columns="calibrationColumns"
            :data="stats.calibration || []"
            :pagination="false"
            :bordered="false"
            size="small"
          />
          <div v-else class="empty">
            暂无可校准样本<template v-if="stats.unknownConfidenceRows">
              （{{ stats.unknownConfidenceRows }} 条 confidence=0 已归为未知置信度）
            </template>。
          </div>
        </template>

        <div class="section-title">待回填</div>
        <template v-if="source === 'diagnosis' && pending">
          <div class="pending-summary">
            共 {{ pending.count }} 条
            <template v-if="earliestDue"> · 最早到期 {{ earliestDue }}</template>
            <template v-if="dueCount > 0"> · 已到期 {{ dueCount }} 条</template>
          </div>
          <NDataTable
            v-if="pendingPreview.length"
            :columns="pendingColumns"
            :data="pendingPreview"
            :pagination="false"
            :bordered="false"
            size="small"
            :max-height="280"
          />
          <div v-if="pending.count > pendingPreview.length" class="muted" style="margin-top:6px">
            仅展示最近到期的 {{ pendingPreview.length }} 条，共 {{ pending.count }} 条。
          </div>
          <div v-if="pending.count === 0" class="empty">暂无待回填决策。</div>
        </template>
        <div v-else-if="source === 'diagnosis' && !pendingError" class="empty">待回填数据未加载。</div>
        <div v-else-if="source === 'backtest'" class="empty">
          回测样本不产生真实诊断的待回填视图。
        </div>

        <div v-if="(stats.notes || []).length" class="notes">
          <div class="section-title">口径说明</div>
          <ul>
            <li v-for="(note, i) in stats.notes" :key="i">{{ note }}</li>
          </ul>
        </div>
      </template>

      <div v-else-if="loading" class="empty">正在读取准确率统计…</div>
      <div v-else-if="!error" class="empty">暂无数据。</div>
    </NCard>
  </div>
</template>

<script setup lang="ts">
import { computed, h, onMounted, ref } from 'vue'
import { NCard, NDataTable, NButton, NSpace, NAlert, NTag, NPopconfirm, NSelect } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'

interface Bucket {
  key: string
  samples: number
  directionHitRate?: number | null
  excessHitRate?: number | null
  avgConfidence?: number | null
  sufficient?: boolean
}

interface Calibration {
  band: string
  samples: number
  claimedAvgPercent?: number | null
  actualHitRate?: number | null
  sufficient?: boolean
}

interface Stats {
  account?: string
  totalRows: number
  excludedRows: number
  directionalTotal: number
  unknownConfidenceRows: number
  qualityCounts?: Record<string, number>
  byStrategy?: Bucket[]
  byHorizon?: Bucket[]
  calibration?: Calibration[]
  notes?: string[]
}

interface PendingRow {
  diagnosisId?: string
  asOf?: string
  market?: string
  ticker?: string
  strategy?: string
  decision?: string
  position?: number
  confidence?: number | null
  horizonDays?: number
  dueDate?: string
  daysUntilDue?: number
  maturity?: string
  quality?: string
  coverage?: number | null
}

interface PendingResponse {
  count: number
  today?: string
  pending?: PendingRow[]
}

interface CommandDescriptor {
  id: string
  label: string
  description: string
  mayNeedApproval?: boolean
}

interface CommandsResponse {
  commands?: CommandDescriptor[]
}

interface CommandResponse {
  status?: string
  message?: string
  error?: string
  data?: Record<string, unknown>
}

type TagType = 'default' | 'error' | 'info' | 'success' | 'warning'

const stats = ref<Stats | null>(null)
const pending = ref<PendingResponse | null>(null)
const account = ref('')
const source = ref<'diagnosis' | 'backtest'>('diagnosis')
const sourceOptions = [
  { label: '真实诊断', value: 'diagnosis' },
  { label: '回测样本', value: 'backtest' },
]
const loading = ref(false)
const error = ref('')
const pendingError = ref('')
const commands = ref<CommandDescriptor[]>([])
const runningCommand = ref('')
const backfillLoading = computed(() => runningCommand.value === 'ledger_backfill')
const refreshCalibrationLoading = computed(() => runningCommand.value === 'refresh_calibration')
const exportLoading = computed(() => runningCommand.value === 'export_accuracy_report')
const commandMessage = ref('')
const commandError = ref('')

const QUALITY_ORDER = ['OK', 'PARTIAL', 'DEGRADED', 'FAILED', 'UNKNOWN']

function qualityType(quality: string): TagType {
  switch (quality) {
    case 'OK': return 'success'
    case 'PARTIAL': return 'info'
    case 'DEGRADED': return 'warning'
    case 'FAILED': return 'error'
    default: return 'default'
  }
}

const backfillCommand = computed(() =>
  commands.value.find(c => c.id === 'ledger_backfill') || null)
const refreshCalibrationCommand = computed(() =>
  commands.value.find(c => c.id === 'refresh_calibration') || null)
const exportCommand = computed(() =>
  commands.value.find(c => c.id === 'export_accuracy_report') || null)

const qualityTags = computed(() => {
  const counts = stats.value?.qualityCounts || {}
  const known = QUALITY_ORDER.filter(k => counts[k] != null)
  const extra = Object.keys(counts).filter(k => !QUALITY_ORDER.includes(k))
  return [...known, ...extra].map(key => ({
    key,
    count: Number(counts[key]) || 0,
    type: qualityType(key),
  }))
})

const allPending = computed(() => {
  const rows = pending.value?.pending || []
  return [...rows].sort((a, b) => (a.dueDate || '').localeCompare(b.dueDate || ''))
})
const pendingPreview = computed(() => allPending.value.slice(0, 8))
const earliestDue = computed(() => allPending.value[0]?.dueDate || '')
const dueCount = computed(() =>
  allPending.value.filter(r => (r.daysUntilDue ?? 0) <= 0).length)

function formatRate(v: number | null | undefined): string {
  if (v == null || v < 0) return '—'
  return (v * 100).toFixed(1) + '%'
}

function formatPercent(v: number | null | undefined): string {
  if (v == null) return '—'
  return v.toFixed(1) + '%'
}

function sufficientTag(row: { sufficient?: boolean }) {
  return h(NTag, {
    size: 'small',
    type: row.sufficient ? 'success' : 'warning',
    bordered: false,
  }, { default: () => row.sufficient ? '样本足够' : '样本不足' })
}

function bucketColumns(title: string): DataTableColumns<Bucket> {
  return [
    { title, key: 'key', render: row => row.key || '—' },
    { title: '样本', key: 'samples', width: 72 },
    {
      title: '方向命中', key: 'directionHitRate', width: 100,
      render: row => formatRate(row.directionHitRate),
    },
    {
      title: '超额命中', key: 'excessHitRate', width: 100,
      render: row => formatRate(row.excessHitRate),
    },
    {
      title: '平均置信度', key: 'avgConfidence', width: 110,
      render: row => formatRate(row.avgConfidence),
    },
    {
      title: '结论', key: 'sufficient', width: 100,
      render: row => sufficientTag(row),
    },
  ]
}

const strategyColumns = bucketColumns('策略')
const horizonColumns = bucketColumns('持有期')

const calibrationColumns: DataTableColumns<Calibration> = [
  { title: '区间', key: 'band', width: 100 },
  { title: '样本', key: 'samples', width: 72 },
  {
    title: '宣称置信度', key: 'claimedAvgPercent', width: 120,
    render: row => formatPercent(row.claimedAvgPercent),
  },
  {
    title: '实际方向命中', key: 'actualHitRate', width: 130,
    render: row => formatRate(row.actualHitRate),
  },
  {
    title: '结论', key: 'sufficient', width: 100,
    render: row => sufficientTag(row),
  },
]

const pendingColumns: DataTableColumns<PendingRow> = [
  { title: '到期日', key: 'dueDate', width: 110 },
  { title: '日期', key: 'asOf', width: 110 },
  { title: '标的', key: 'ticker', width: 80 },
  { title: '策略', key: 'strategy', width: 90 },
  { title: '决策', key: 'decision', width: 80 },
  {
    title: '质量', key: 'quality', width: 100,
    render: row => h(NTag, {
      size: 'small',
      type: qualityType(row.quality || 'UNKNOWN'),
      bordered: false,
    }, { default: () => row.quality || 'UNKNOWN' }),
  },
  {
    title: '状态', key: 'maturity', width: 100,
    render: row => (row.maturity === 'DUE' || (row.daysUntilDue ?? 0) <= 0)
      ? '已到期'
      : `还有 ${row.daysUntilDue ?? 0} 天`,
  },
]

async function load() {
  if (loading.value) return
  loading.value = true
  error.value = ''
  pendingError.value = ''
  try {
    const r = await fetch(`/api/ledger/stats?source=${source.value}`)
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    stats.value = await r.json()
    account.value = stats.value?.account || ''
  } catch (e: any) {
    stats.value = null
    error.value = '读取准确率统计失败：' + (e?.message || '网络错误')
  }
  if (source.value === 'diagnosis') {
    try {
      const r = await fetch('/api/ledger/pending')
      if (!r.ok) throw new Error(`HTTP ${r.status}`)
      pending.value = await r.json()
    } catch (e: any) {
      pending.value = null
      pendingError.value = '读取待回填数据失败：' + (e?.message || '网络错误')
        + '（不影响上方统计）'
    }
  } else {
    pending.value = null
  }
  try {
    const r = await fetch('/api/commands')
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    const data: CommandsResponse = await r.json()
    commands.value = Array.isArray(data.commands) ? data.commands : []
  } catch (e: any) {
    commands.value = []
    commandError.value = '读取命令目录失败：' + (e?.message || '网络错误')
  }
  loading.value = false
}

function idempotencyKey(): string {
  const c = globalThis.crypto as Crypto | undefined
  return c?.randomUUID?.() || `${Date.now()}-${Math.random().toString(16).slice(2)}`
}

async function postCommand(id: string, args: Record<string, unknown> = {})
  : Promise<CommandResponse> {
  const r = await fetch(`/api/commands/${encodeURIComponent(id)}`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'X-JJ-Command-Origin': 'web',
      'Idempotency-Key': idempotencyKey(),
    },
    body: JSON.stringify({ ...args, confirm: true }),
  })
  const data: CommandResponse = await r.json().catch(() => ({}))
  if (!r.ok) throw new Error(data.error || data.message || `HTTP ${r.status}`)
  return data
}

async function runCommand(id: string, failurePrefix: string,
                          after?: (data: CommandResponse) => Promise<void>,
                          args: Record<string, unknown> = {}) {
  if (runningCommand.value) return
  runningCommand.value = id
  commandMessage.value = ''
  commandError.value = ''
  try {
    const data = await postCommand(id, args)
    commandMessage.value = data.message || '命令已完成。'
    if (after) await after(data)
  } catch (e: any) {
    commandMessage.value = ''
    commandError.value = failurePrefix + (e?.message || '网络错误')
  } finally {
    runningCommand.value = ''
  }
}

async function runBackfill() {
  if (!backfillCommand.value) return
  await runCommand('ledger_backfill', '回填失败：', load)
}

async function runRefreshCalibration() {
  if (!refreshCalibrationCommand.value) return
  await runCommand('refresh_calibration', '刷新校准失败：', load,
    { source: source.value })
}

async function exportReport() {
  if (!exportCommand.value) return
  await runCommand('export_accuracy_report', '导出失败：', async (data) => {
    const payload = data.data || {}
    const content = typeof payload.content === 'string' ? payload.content : ''
    const filename = typeof payload.filename === 'string'
      ? payload.filename : 'accuracy-report.md'
    const contentType = typeof payload.contentType === 'string'
      ? payload.contentType : 'text/markdown;charset=utf-8'
    if (!content) throw new Error('报告正文为空')
    const url = URL.createObjectURL(new Blob([content], { type: contentType }))
    const a = document.createElement('a')
    a.href = url
    a.download = filename
    a.click()
    URL.revokeObjectURL(url)
  }, { source: source.value })
}

function onSourceChange() {
  pending.value = null
  pendingError.value = ''
  load()
}

onMounted(load)
</script>

<style scoped>
.reports { padding: 8px; height: 100%; overflow: auto; }
.card-hdr { display: flex; align-items: center; justify-content: space-between; width: 100%; gap: 12px; }
.muted { color: #888; font-size: 12px; }
.summary { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 8px; margin: 12px 0; }
.stat { background: #1a1a2e; border-radius: 6px; padding: 10px 12px; }
.stat-value { font-size: 22px; font-weight: 700; line-height: 1.2; }
.stat-value.warn { color: #d4a017; }
.stat-label { font-size: 12px; color: #888; margin-top: 3px; }
.quality-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin: 8px 0 4px; }
.section-title { font-weight: 600; margin: 16px 0 6px; }
.empty { color: #888; font-size: 13px; padding: 10px 4px; }
.pending-summary { font-size: 13px; color: #bbb; margin-bottom: 6px; }
.notes { margin-top: 18px; border-top: 1px solid #2a2a3e; padding-top: 8px; }
.notes ul { margin: 4px 0 0; padding-left: 20px; color: #aaa; font-size: 12px; line-height: 1.7; }
:global(.light-mode) .stat { background: #f5f5f5; }
:global(.light-mode) .muted,
:global(.light-mode) .empty,
:global(.light-mode) .pending-summary { color: #666; }
:global(.light-mode) .notes ul { color: #555; }
:global(.light-mode) .notes { border-top-color: #ddd; }
@media (max-width: 700px) {
  .summary { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .card-hdr { align-items: flex-start; }
}
</style>
