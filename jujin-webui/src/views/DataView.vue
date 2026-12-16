<template>
  <div class="data-view">
    <NCard size="small" title="数据准备与回填">
      <template #header-extra>
        <NSpace align="center" :size="8">
          <NButton size="small" secondary @click="router.push('/data/sources')">数据源台账</NButton>
          <NTag size="small" :bordered="false" :type="statusType">{{ statusLabel }}</NTag>
          <span class="muted" v-if="data?.floorDate">地板 {{ data.floorDate }}</span>
          <NButton size="small" secondary :loading="loading" @click="load">刷新</NButton>
        </NSpace>
      </template>

      <NAlert v-if="error" type="error" :show-icon="false" class="top-alert">
        {{ error }}
      </NAlert>

      <div class="summary-grid">
        <div class="summary-card">
          <span class="summary-label">总进度</span>
          <strong class="summary-value">{{ percent }}%</strong>
          <span class="summary-sub">{{ running ? '后台回填中' : '按当前断点继续' }}</span>
        </div>
        <div class="summary-card">
          <span class="summary-label">当前窗口</span>
          <strong class="summary-value window-value">{{ currentWindowText }}</strong>
          <span class="summary-sub">{{ statusText(currentWindow?.status) }}</span>
        </div>
        <div class="summary-card">
          <span class="summary-label">已写入</span>
          <strong class="summary-value">{{ totals.completed }}</strong>
          <span class="summary-sub">只统计成功写入的股票</span>
        </div>
        <div class="summary-card">
          <span class="summary-label">无历史</span>
          <strong class="summary-value">{{ totals.skipped }}</strong>
          <span class="summary-sub">未上市/停牌，不是失败</span>
        </div>
        <div class="summary-card" :class="{ danger: totals.failed > 0 }">
          <span class="summary-label">失败</span>
          <strong class="summary-value">{{ totals.failed }}</strong>
          <span class="summary-sub">网络/解析异常</span>
        </div>
      </div>

      <div class="progress-track" :title="percent + '%'">
        <div class="progress-fill" :style="{ width: percent + '%' }"></div>
      </div>

      <NAlert type="info" :show-icon="false" class="top-alert hint">
        K 线按“近 → 远”分段回填：先保证全市场都有最近一两年数据，再逐步补历史。
        “无历史”是正常结果，不会计入失败；中断后从当前窗口的股票断点继续。
        周/月线由本地日线派生，不会重复请求数据源。
      </NAlert>

      <NSpace :size="8" class="actions">
        <NButton size="small" type="primary" :disabled="busy || running" :loading="starting"
          @click="startBackfill">开始 / 继续回填</NButton>
        <NButton size="small" secondary :disabled="busy || !running" :loading="stopping"
          @click="stopBackfill">暂停</NButton>
        <NButton size="small" secondary :disabled="busy" :loading="periodLoading"
          @click="rebuildPeriods">重建周/月线</NButton>
      </NSpace>

      <div v-if="windows.length" class="section">
        <div class="section-title">窗口（近 → 远）</div>
        <NDataTable size="small" :bordered="false" :pagination="false" :columns="windowColumns"
          :data="windows" :row-key="(row: BackfillWindow) => row.start + ':' + row.end" />
      </div>

      <div v-if="phaseRows.length" class="section">
        <div class="section-title">其他阶段</div>
        <NDataTable size="small" :bordered="false" :pagination="false" :columns="phaseColumns"
          :data="phaseRows" :row-key="phaseKey" />
      </div>

      <NEmpty v-if="!windows.length && !phaseRows.length" description="还没有回填进度" />
    </NCard>
  </div>
</template>

<script setup lang="ts">
import { computed, h, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  NAlert, NButton, NCard, NDataTable, NEmpty, NSpace, NTag,
  type DataTableColumns,
} from 'naive-ui'
import { api } from '../api/client'
import type { BackfillProgress, BackfillWindow } from '../api/generated'

const router = useRouter()
const data = ref<BackfillProgress | null>(null)
const error = ref('')
const loading = ref(false)
const busy = ref(false)
const starting = ref(false)
const stopping = ref(false)
const periodLoading = ref(false)
let timer: ReturnType<typeof setInterval> | null = null

const running = computed(() => data.value?.status === 'running')
const percent = computed(() => Math.max(0, Math.min(100, data.value?.percent ?? 0)))
const windows = computed<BackfillWindow[]>(() => data.value?.windows ?? [])
const currentWindow = computed<BackfillWindow | undefined>(() =>
  windows.value.find((w) => w.status === 'running')
  ?? windows.value.find((w) => w.status !== 'done')
  ?? windows.value[windows.value.length - 1])

const currentWindowText = computed(() => {
  const w = currentWindow.value
  return w ? `${w.start} → ${w.end}` : '—'
})

const totals = computed(() => windows.value.reduce((acc, w) => ({
  completed: acc.completed + w.completed,
  skipped: acc.skipped + w.skipped,
  failed: acc.failed + w.failed,
}), { completed: 0, skipped: 0, failed: 0 }))

const statusLabel = computed(() => ({
  idle: '未开始',
  running: '运行中',
  paused: '已暂停',
  completed: '已完成',
  cancelled: '已停止',
  failed: '失败',
}[data.value?.status ?? 'idle'] ?? data.value?.status ?? '未开始'))

const statusType = computed<'default' | 'success' | 'warning' | 'error' | 'info'>(() => {
  switch (data.value?.status) {
    case 'running': return 'info'
    case 'completed': return 'success'
    case 'paused': return 'warning'
    case 'cancelled':
    case 'failed': return 'error'
    default: return 'default'
  }
})

const STATUS_ZH: Record<string, string> = {
  pending: '待处理',
  running: '进行中',
  done: '已完成',
  completed: '已完成',
  paused: '已暂停',
  stopped: '已中止',
  cancelled: '已停止',
  failed: '失败',
}

function statusText(status?: string | null): string {
  if (!status) return '—'
  return STATUS_ZH[status] ?? status
}

function phaseTag(status: string) {
  const type = status === 'done' || status === 'completed' ? 'success'
    : status === 'running' ? 'info'
    : status === 'paused' || status === 'stopped' ? 'warning'
    : status === 'cancelled' || status === 'failed' ? 'error' : 'default'
  return h(NTag, { size: 'small', bordered: false, type },
    { default: () => statusText(status) })
}

const windowColumns: DataTableColumns<BackfillWindow> = [
  { title: '开始', key: 'start', width: 100 },
  { title: '结束', key: 'end', width: 100 },
  {
    title: '状态', key: 'status', width: 90,
    render: (row) => phaseTag(row.status),
  },
  { title: '已写入', key: 'completed', width: 80 },
  { title: '总数', key: 'total', width: 80 },
  { title: '无历史', key: 'skipped', width: 80 },
  { title: '失败', key: 'failed', width: 70 },
  { title: '断点', key: 'cursor', minWidth: 100 },
]

const phaseRows = computed(() => Object.entries(data.value?.phases ?? {})
  .filter(([name]) => name !== 'kline_daily')
  .map(([name, p]) => ({ name, ...p })))

function phaseKey(row: { name: string }): string { return row.name }

const phaseColumns: DataTableColumns<{ name: string; status: string; completed: number; total: number }> = [
  { title: '阶段', key: 'name', minWidth: 120 },
  { title: '状态', key: 'status', width: 90, render: (row) => phaseTag(row.status) },
  { title: '完成', key: 'completed', width: 80 },
  { title: '总数', key: 'total', width: 80 },
]

let loadSeq = 0
async function load() {
  const seq = ++loadSeq
  loading.value = true
  error.value = ''
  try {
    const next = await api.get<BackfillProgress>('/api/data/backfill/progress')
    if (seq === loadSeq) data.value = next
  } catch (e: any) {
    if (seq === loadSeq) error.value = '读取回填进度失败：' + (e?.message || '网络错误')
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

async function startBackfill() {
  starting.value = true
  busy.value = true
  error.value = ''
  try {
    data.value = await api.post<BackfillProgress>(
      '/api/data/backfill?phases=kline_daily,periods,adjfactor')
    restartTimer()
  } catch (e: any) {
    error.value = '启动回填失败：' + (e?.message || '网络错误')
  } finally {
    starting.value = false
    busy.value = false
  }
}

async function stopBackfill() {
  stopping.value = true
  busy.value = true
  try {
    await api.del('/api/data/backfill')
    await load()
  } catch (e: any) {
    error.value = '暂停失败：' + (e?.message || '网络错误')
  } finally {
    stopping.value = false
    busy.value = false
  }
}

async function rebuildPeriods() {
  periodLoading.value = true
  busy.value = true
  try {
    data.value = await api.post<BackfillProgress>('/api/data/periods/rebuild')
    restartTimer()
  } catch (e: any) {
    error.value = '重建周/月线失败：' + (e?.message || '网络错误')
  } finally {
    periodLoading.value = false
    busy.value = false
  }
}

function restartTimer() {
  if (timer) clearInterval(timer)
  timer = setInterval(load, running.value ? 3_000 : 15_000)
}

watch(running, () => restartTimer())

onMounted(() => {
  load()
  restartTimer()
})

onUnmounted(() => {
  if (timer) clearInterval(timer)
})
</script>

<style scoped>
.data-view { padding: 8px; height: 100%; overflow: auto; }
.muted { color: #888; font-size: 12px; }
.top-alert { margin-bottom: 12px; }
.hint { font-size: 12px; }
.summary-grid {
  display: grid;
  grid-template-columns: repeat(5, minmax(110px, 1fr));
  gap: 8px;
  margin-bottom: 12px;
}
.summary-card {
  border: 1px solid #2a2a3e;
  border-radius: 6px;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 2px;
  background: #15151f;
}
.summary-card.danger { border-color: #d03050; }
.summary-label { font-size: 12px; color: #999; }
.summary-value { font-size: 22px; line-height: 1.25; }
.window-value { font-size: 14px; }
.summary-sub { font-size: 11px; color: #777; }
.progress-track {
  height: 10px;
  border-radius: 6px;
  background: #2a2a3e;
  overflow: hidden;
  margin-bottom: 12px;
}
.progress-fill { height: 100%; background: #6a8cff; transition: width .3s; }
.actions { margin-bottom: 12px; }
.section { margin-top: 16px; }
.section-title { font-size: 13px; font-weight: 600; margin-bottom: 6px; color: #bbb; }
@media (max-width: 900px) {
  .summary-grid { grid-template-columns: repeat(2, minmax(110px, 1fr)); }
}
:global(.light-mode) .summary-card { background: #f7f7f7; border-color: #ccc; }
:global(.light-mode) .summary-label, :global(.light-mode) .summary-sub { color: #555; }
:global(.light-mode) .section-title { color: #333; }
</style>
