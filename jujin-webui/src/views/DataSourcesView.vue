<template>
  <div class="sources-view">
    <NCard size="small" title="数据源台账">
      <template #header-extra>
        <NSpace align="center" :size="8">
          <NButton size="small" secondary @click="router.push('/data')">返回数据准备</NButton>
          <NButton size="small" type="primary" :loading="loading" @click="load()">刷新</NButton>
        </NSpace>
      </template>

      <NAlert type="info" :show-icon="false" class="top-alert">
        只读台账：展示每个数据源的覆盖范围、健康度与最近延迟。
        刷新仍通过对话工具 <code>refresh_data</code> 执行；需要强制单源时复制 source id，
        在对话里指定 <code>source=…</code>（失败不回落，仅 quote）。
      </NAlert>

      <NAlert v-if="copyError" type="warning" :show-icon="false" class="top-alert">
        {{ copyError }}
      </NAlert>
      <NAlert v-if="error" type="error" :show-icon="false" class="top-alert">
        台账加载失败：{{ error }}
      </NAlert>

      <div class="summary-grid">
        <div class="summary-card">
          <span class="summary-label">数据源</span>
          <strong class="summary-value">{{ summary.total }}</strong>
          <span class="summary-sub">注册顺序即优先级</span>
        </div>
        <div class="summary-card" :class="{ danger: summary.problems > 0 }">
          <span class="summary-label">问题源</span>
          <strong class="summary-value">{{ summary.problems }}</strong>
          <span class="summary-sub">不可用 / 熔断 / 连续失败</span>
        </div>
        <div class="summary-card">
          <span class="summary-label">参与路由</span>
          <strong class="summary-value">{{ summary.routing }}</strong>
          <span class="summary-sub">可用且未熔断</span>
        </div>
        <div class="summary-card" :class="{ danger: summary.unavailable > 0 }">
          <span class="summary-label">不可用</span>
          <strong class="summary-value">{{ summary.unavailable }}</strong>
          <span class="summary-sub">凭证 / 配置缺失</span>
        </div>
        <div class="summary-card" :class="{ danger: summary.circuitOpen > 0 }">
          <span class="summary-label">熔断</span>
          <strong class="summary-value">{{ summary.circuitOpen }}</strong>
          <span class="summary-sub">连续失败被停用</span>
        </div>
        <div class="summary-card">
          <span class="summary-label">付费 / 免费额度</span>
          <strong class="summary-value">{{ summary.paid }} / {{ summary.freeTier }}</strong>
          <span class="summary-sub">PAID / FREE_TIER</span>
        </div>
      </div>

      <div class="filters">
        <NSelect v-model:value="filterTopic" class="filter" size="small" clearable
          placeholder="全部 topic" :options="topicOptions" />
        <NSelect v-model:value="filterMarket" class="filter narrow" size="small" clearable
          placeholder="全部市场" :options="marketOptions" />
        <NInput v-model:value="search" class="filter search" size="small" clearable
          placeholder="搜索 id / provider" />
        <NCheckbox v-model:checked="problemsOnly">只看问题源</NCheckbox>
        <span class="muted">共 {{ filtered.length }} 个</span>
      </div>

      <div v-if="filtered.length" class="table-wrap">
        <NDataTable size="small" :bordered="false" :pagination="false" :columns="columns"
          :data="filtered" :row-key="rowKey" :scroll-x="1500" />
      </div>
      <NEmpty v-else-if="!error" description="没有匹配的数据源" class="empty" />
    </NCard>
  </div>
</template>

<script setup lang="ts">
import { computed, h, onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import {
  NAlert, NButton, NCard, NCheckbox, NDataTable, NEmpty, NInput, NSelect, NSpace, NTag,
  useMessage, type DataTableColumns,
} from 'naive-ui'
import { api, ApiError } from '../api/client'
import type { DataSourceInfo, DataSourceLedger } from '../api/generated'
import {
  collectMarkets, collectTopics, filterSources, summarizeSources, truncate,
} from '../utils/dataSources'

const router = useRouter()
const message = useMessage()

const ledger = ref<DataSourceLedger | null>(null)
const error = ref('')
const copyError = ref('')
const loading = ref(false)
const filterTopic = ref<string | null>(null)
const filterMarket = ref<string | null>(null)
const search = ref('')
const problemsOnly = ref(false)
let timer: ReturnType<typeof setInterval> | null = null

const sources = computed<DataSourceInfo[]>(() => ledger.value?.sources ?? [])
const filtered = computed(() => filterSources(sources.value, {
  topic: filterTopic.value,
  market: filterMarket.value,
  search: search.value,
  problemsOnly: problemsOnly.value,
}))
const summary = computed(() => summarizeSources(sources.value))
const topicOptions = computed(() => collectTopics(sources.value).map((v) => ({ label: v, value: v })))
const marketOptions = computed(() => collectMarkets(sources.value).map((v) => ({ label: v, value: v })))

let loadSeq = 0
async function load(silent = false) {
  const seq = ++loadSeq
  if (!silent) loading.value = true
  error.value = ''
  try {
    const data = await api.get<DataSourceLedger>('/api/data/sources')
    if (seq === loadSeq) ledger.value = data
  } catch (e) {
    if (seq === loadSeq) error.value = e instanceof ApiError ? e.message : String(e)
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

function stopTimer() {
  if (timer) clearInterval(timer)
  timer = null
}

function startTimer() {
  stopTimer()
  timer = setInterval(() => {
    // 页面不可见时不轮询，避免后台标签页白耗请求。
    if (document.visibilityState === 'visible') load(true)
  }, 30_000)
}

async function copyId(id: string) {
  copyError.value = ''
  try {
    await navigator.clipboard.writeText(id)
    message.success(`已复制 source id：${id}`)
  } catch {
    copyError.value = `浏览器不允许自动复制，请手动复制 source id：${id}`
  }
}

function tag(text: string, type: 'default' | 'success' | 'warning' | 'error' | 'info') {
  return h(NTag, { size: 'small', bordered: false, type }, { default: () => text })
}

function shortTime(raw: string | null | undefined): string {
  if (!raw) return '—'
  const d = new Date(raw)
  if (Number.isNaN(d.getTime())) return raw
  return d.toLocaleString('zh-CN', { hour12: false })
}

const columns: DataTableColumns<DataSourceInfo> = [
  {
    title: '#', key: 'registrationOrder', width: 56,
    render: (row) => String(row.registrationOrder + 1),
  },
  {
    title: 'id / provider', key: 'id', width: 230,
    render: (row) => h('div', { class: 'source-id' }, [
      h('div', { class: 'id-line' }, [
        h('code', row.id),
        h(NButton, {
          size: 'tiny', text: true, type: 'primary',
          onClick: () => copyId(row.id),
        }, { default: () => '复制' }),
      ]),
      h('div', { class: 'muted' }, row.provider),
    ]),
  },
  {
    title: 'mode', key: 'mode', width: 110,
    render: (row) => tag(row.mode, row.mode === 'LIVE' ? 'default' : 'info'),
  },
  {
    title: 'asOf', key: 'asOf', width: 90,
    render: (row) => tag(row.asOf, row.asOf === 'NONE' ? 'default' : 'success'),
  },
  {
    title: 'cost', key: 'costTier', width: 100,
    render: (row) => tag(row.costTier,
      row.costTier === 'PAID' ? 'warning' : row.costTier === 'FREE_TIER' ? 'info' : 'default'),
  },
  {
    title: 'topics / markets', key: 'topics', width: 210,
    render: (row) => h('div', [
      h('div', row.topics.length ? row.topics.join(', ') : '—'),
      h('div', { class: 'muted' }, row.markets.length ? row.markets.join(' / ') : '—'),
    ]),
  },
  {
    // 本版写库市场：CN = 会落 KlineStore；空集 = 只读源（HK/US 写库暂停）
    title: '写库', key: 'writeBackMarkets', width: 80,
    render: (row) => h('span',
      { class: row.writeBackMarkets.length ? '' : 'muted' },
      row.writeBackMarkets.length ? row.writeBackMarkets.join(' / ') : '—'),
  },
  {
    title: '状态', key: 'status', width: 210,
    render: (row) => h(NSpace, { size: 4, wrap: true }, {
      default: () => [
        row.available ? tag('可用', 'success') : tag('不可用', 'error'),
        row.circuitOpen ? tag('熔断', 'error') : null,
        row.routingEnabled ? tag('路由中', 'success') : tag('不路由', 'warning'),
        row.failureCount > 0 ? tag(`失败 ${row.failureCount}`, 'warning') : null,
      ].filter(Boolean),
    }),
  },
  {
    title: '成功 / 失败 / 连续', key: 'health', width: 120,
    render: (row) => `${row.successCount} / ${row.failureCount} / ${row.consecutiveFailures}`,
  },
  {
    title: '最近成功', key: 'lastSuccess', width: 150,
    render: (row) => shortTime(row.lastSuccess),
  },
  {
    title: '最近失败', key: 'lastFailure', width: 150,
    render: (row) => shortTime(row.lastFailure),
  },
  {
    title: '延迟', key: 'lastLatencyMs', width: 80,
    render: (row) => (row.lastLatencyMs == null ? '—' : `${row.lastLatencyMs} ms`),
  },
  {
    title: 'authEnv', key: 'authEnv', width: 150,
    render: (row) => h('code', { class: 'muted' }, row.authEnv || '—'),
  },
  {
    title: 'briefError', key: 'briefError', width: 220,
    ellipsis: { tooltip: true },
    render: (row) => h('span', { class: row.briefError && row.briefError !== '-' ? 'danger-text' : '' },
      truncate(row.briefError, 80)),
  },
  {
    title: 'notes', key: 'notes', width: 220,
    ellipsis: { tooltip: true },
    render: (row) => truncate(row.notes, 80),
  },
]

const rowKey = (row: DataSourceInfo) => row.id

onMounted(() => {
  load()
  startTimer()
})

onUnmounted(stopTimer)
</script>

<style scoped>
.sources-view { padding: 8px; height: 100%; overflow: auto; }
.muted { color: #888; font-size: 12px; }
.top-alert { margin-bottom: 12px; }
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
.summary-label { font-size: 12px; color: #999; }
.summary-value { font-size: 20px; line-height: 1.25; }
.summary-sub { font-size: 11px; color: #777; }
.filters {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 10px;
}
.filter { width: 170px; }
.filter.narrow { width: 120px; }
.filter.search { width: 210px; }
.table-wrap { overflow-x: auto; }
.source-id .id-line { display: flex; align-items: center; gap: 6px; }
.source-id code { font-size: 12px; }
.danger-text { color: #e88080; }
.empty { margin-top: 24px; }
@media (max-width: 900px) {
  .summary-grid { grid-template-columns: repeat(2, minmax(110px, 1fr)); }
  .filter, .filter.narrow, .filter.search { width: 100%; }
}
:global(.light-mode) .summary-card { background: #f7f7f7; border-color: #ccc; }
:global(.light-mode) .summary-label, :global(.light-mode) .summary-sub,
:global(.light-mode) .muted { color: #555; }
:global(.light-mode) .danger-text { color: #d03050; }
</style>
