<template>
  <div class="metrics-view">
    <NCard size="small" title="工具证据监控">
      <template #header-extra>
        <NSpace align="center" :size="8">
          <span class="muted">账户：{{ accountId || '—' }}</span>
          <span class="muted" v-if="checkedAt">更新：{{ checkedAt }}</span>
          <NButton size="small" secondary :loading="loading" @click="load">刷新</NButton>
        </NSpace>
      </template>

      <NAlert v-if="error" type="error" :show-icon="false" style="margin-bottom:12px">
        {{ error }}
      </NAlert>

      <div class="summary-grid">
        <div class="summary-card" :class="{ danger: summary.critical > 0 }">
          <span class="summary-label">需要处理</span>
          <strong class="summary-value">{{ summary.critical }}</strong>
          <span class="summary-sub">实时证据过期</span>
        </div>
        <div class="summary-card" :class="{ warn: summary.warning > 0 }">
          <span class="summary-label">关注</span>
          <strong class="summary-value">{{ summary.warning }}</strong>
          <span class="summary-sub">其他证据过期</span>
        </div>
        <div class="summary-card">
          <span class="summary-label">健康</span>
          <strong class="summary-value">{{ summary.healthy }}</strong>
          <span class="summary-sub">当前无过期证据</span>
        </div>
        <div class="summary-card">
          <span class="summary-label">过期证据</span>
          <strong class="summary-value">{{ summary.staleEvidence }}</strong>
          <span class="summary-sub">实时 {{ summary.staleRealtime }} 条</span>
        </div>
        <div class="summary-card">
          <span class="summary-label">历史告警</span>
          <strong class="summary-value">{{ summary.alerts }}</strong>
          <span class="summary-sub">{{ lastAlertText }}</span>
        </div>
        <div class="summary-card">
          <span class="summary-label">会话总数</span>
          <strong class="summary-value">{{ summary.sessions }}</strong>
          <span class="summary-sub">当前账户</span>
        </div>
      </div>

      <NAlert v-if="summary.critical > 0" type="error" :show-icon="false" class="top-alert">
        有 {{ summary.critical }} 个会话存在过期实时证据，模型下一轮必须重新查询。
      </NAlert>
      <NAlert v-else-if="summary.warning > 0" type="warning" :show-icon="false" class="top-alert">
        有 {{ summary.warning }} 个会话存在过期证据，只能作为历史参考。
      </NAlert>

      <NDataTable
        :columns="columns"
        :data="sessions"
        :loading="loading"
        :pagination="false"
        :bordered="false"
        size="small"
        :row-key="(row: SessionHealth) => row.sessionId"
      />
      <div v-if="!loading && !error && sessions.length === 0" class="empty">
        暂无会话健康数据。发起一次对话后，这里会显示工具证据时效状态。
      </div>
    </NCard>
  </div>
</template>

<script setup lang="ts">
import { computed, h, onMounted, onUnmounted, ref } from 'vue'
import {
  NAlert, NButton, NCard, NDataTable, NSpace, NTag, type DataTableColumns,
} from 'naive-ui'

interface StaleEntry {
  evidenceId: string
  tool: string
  freshness: string
  ttl: string
  ageSeconds: number
  state: string
}

interface SessionHealth {
  sessionId: string
  title: string
  status: 'critical' | 'warning' | 'healthy' | string
  staleEvidence: number
  staleRealtime: number
  alerts: number
  lastAlertAt: number | null
  lastAlertAgeMs: number | null
  staleEntries: StaleEntry[]
}

interface Summary {
  sessions: number
  healthy: number
  warning: number
  critical: number
  staleEvidence: number
  staleRealtime: number
  alerts: number
  lastAlertAt: number | null
}

interface HealthReport {
  checkedAt: string
  accountId: string
  summary: Summary
  sessions: SessionHealth[]
}

const loading = ref(false)
const error = ref('')
const sessions = ref<SessionHealth[]>([])
const accountId = ref('')
const checkedAt = ref('')
const summary = ref<Summary>({
  sessions: 0, healthy: 0, warning: 0, critical: 0,
  staleEvidence: 0, staleRealtime: 0, alerts: 0, lastAlertAt: null,
})

let timer: ReturnType<typeof setInterval> | undefined

const lastAlertText = computed(() => {
  const at = summary.value.lastAlertAt
  if (!at) return '暂无告警'
  return formatTime(at)
})

function statusType(status: string) {
  if (status === 'critical') return 'error'
  if (status === 'warning') return 'warning'
  return 'success'
}

function statusLabel(status: string) {
  if (status === 'critical') return '严重'
  if (status === 'warning') return '关注'
  return '健康'
}

function formatTime(epochMs: number | null) {
  if (!epochMs) return '—'
  return new Date(epochMs).toLocaleString('zh-CN', { hour12: false })
}

function formatAge(ms: number | null) {
  if (ms == null) return '—'
  const s = Math.max(0, Math.floor(ms / 1000))
  if (s < 60) return `${s}s`
  if (s < 3600) return `${Math.floor(s / 60)}m`
  if (s < 86_400) return `${Math.floor(s / 3600)}h`
  return `${Math.floor(s / 86_400)}d`
}

function entryTags(row: SessionHealth) {
  if (!row.staleEntries?.length) return h('span', { class: 'muted' }, '—')
  return h('div', { class: 'entry-list' }, row.staleEntries.map(e =>
    h(NTag, {
      size: 'small',
      type: e.freshness === 'REALTIME' ? 'error' : 'warning',
      bordered: false,
      class: 'entry-tag',
    }, {
      default: () => `${e.tool} · ${e.evidenceId.slice(0, 18)} · TTL ${e.ttl} · ${e.ageSeconds}s`,
    }),
  ))
}

const columns: DataTableColumns<SessionHealth> = [
  {
    title: '状态', key: 'status', width: 82,
    render: row => h(NTag, { size: 'small', type: statusType(row.status), bordered: false },
      { default: () => statusLabel(row.status) }),
  },
  { title: '会话', key: 'title', minWidth: 160, ellipsis: { tooltip: true }, render: row => row.title || row.sessionId },
  { title: '过期', key: 'staleEvidence', width: 72, render: row => String(row.staleEvidence) },
  { title: '实时过期', key: 'staleRealtime', width: 86, render: row => String(row.staleRealtime) },
  { title: '告警', key: 'alerts', width: 66, render: row => String(row.alerts) },
  { title: '最近告警', key: 'lastAlertAt', width: 160, render: row => formatTime(row.lastAlertAt) },
  { title: '距今', key: 'lastAlertAgeMs', width: 70, render: row => formatAge(row.lastAlertAgeMs) },
  { title: '过期证据', key: 'staleEntries', minWidth: 280, render: entryTags },
]

async function load() {
  loading.value = true
  error.value = ''
  try {
    const resp = await fetch('/api/metrics/tool-freshness')
    if (!resp.ok) throw new Error(`HTTP ${resp.status}`)
    const data = (await resp.json()) as HealthReport
    summary.value = data.summary ?? summary.value
    sessions.value = Array.isArray(data.sessions) ? data.sessions : []
    accountId.value = data.accountId || ''
    checkedAt.value = data.checkedAt ? new Date(data.checkedAt).toLocaleTimeString('zh-CN', { hour12: false }) : ''
  } catch (e: any) {
    error.value = '读取工具证据健康指标失败：' + (e?.message || '网络错误')
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  load()
  timer = setInterval(load, 15_000)
})

onUnmounted(() => {
  if (timer) clearInterval(timer)
})
</script>

<style scoped>
.metrics-view { padding: 8px; height: 100%; overflow: auto; }
.muted { color: #888; font-size: 12px; }
.summary-grid {
  display: grid;
  grid-template-columns: repeat(6, minmax(100px, 1fr));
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
.summary-card.warn { border-color: #d4a017; }
.summary-label { font-size: 12px; color: #999; }
.summary-value { font-size: 24px; line-height: 1.2; }
.summary-sub { font-size: 11px; color: #777; }
.top-alert { margin-bottom: 12px; }
.entry-list { display: flex; flex-direction: column; gap: 3px; align-items: flex-start; }
.entry-tag { max-width: 100%; overflow: hidden; text-overflow: ellipsis; }
.empty { padding: 32px 0; text-align: center; color: #777; }
@media (max-width: 900px) {
  .summary-grid { grid-template-columns: repeat(2, minmax(100px, 1fr)); }
}
:global(.light-mode) .summary-card { background: #f7f7f7; border-color: #ccc; }
:global(.light-mode) .summary-label, :global(.light-mode) .summary-sub { color: #555; }
:global(.light-mode) .empty { color: #555; }
</style>
