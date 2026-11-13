<template>
  <div class="content-index">
    <NCard size="small" title="索引修复记录">
      <template #header-extra>
        <NSpace align="center" :size="8">
          <span class="muted">当前账户：{{ account || '—' }}</span>
          <NButton size="small" secondary :loading="loading" @click="load">刷新</NButton>
        </NSpace>
      </template>

      <NAlert v-if="error" type="error" :show-icon="false" style="margin-bottom:12px">
        {{ error }}
      </NAlert>

      <NDataTable
        :columns="columns"
        :data="rows"
        :loading="loading"
        :pagination="{ pageSize: 20 }"
        :bordered="false"
        size="small"
        :row-key="(row: Repair) => row.runId + ':' + row.code + ':' + row.key"
      />
      <div v-if="!loading && !error && rows.length === 0" class="empty">
        暂无索引修复记录。定时任务执行安全修复后，这里会显示每次动作。
      </div>
    </NCard>
  </div>
</template>

<script setup lang="ts">
import { h, onMounted, ref } from 'vue'
import { NCard, NDataTable, NButton, NSpace, NAlert, NTag } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'

interface Repair {
  runId: string
  at: string
  code: string
  key?: string
  detail?: string
  remainingIssues: number
}

const rows = ref<Repair[]>([])
const account = ref('')
const loading = ref(false)
const error = ref('')

const codeLabels: Record<string, string> = {
  DELETE_LEGACY_INDEX: '删除旧索引',
  PRUNE_DANGLING_DOCUMENT: '清理文档悬空索引',
  PRUNE_DANGLING_REPORT: '清理报告悬空索引',
  ADD_ORPHAN_REPORT_INDEX: '补登记孤儿报告',
}

function codeLabel(code: string) {
  return codeLabels[code] || code
}

function tagType(code: string) {
  if (code.startsWith('DELETE') || code.startsWith('PRUNE')) return 'warning'
  if (code.startsWith('ADD')) return 'success'
  return 'default'
}

function fmtTime(raw: string) {
  const d = new Date(raw)
  return Number.isNaN(d.getTime()) ? raw : d.toLocaleString('zh-CN', { hour12: false })
}

const columns: DataTableColumns<Repair> = [
  { title: '时间', key: 'at', width: 170, render: row => h('span', { class: 'mono' }, fmtTime(row.at)) },
  {
    title: '动作', key: 'code', width: 150,
    render: row => h(NTag, { size: 'small', type: tagType(row.code), bordered: false },
      { default: () => codeLabel(row.code) }),
  },
  { title: '对象', key: 'key', ellipsis: { tooltip: true }, render: row => row.key || '—' },
  { title: '详情', key: 'detail', ellipsis: { tooltip: true }, render: row => row.detail || '—' },
  {
    title: '剩余问题', key: 'remainingIssues', width: 90,
    render: row => h('span', {
      class: row.remainingIssues > 0 ? 'remaining-warn' : 'remaining-ok',
    }, String(row.remainingIssues)),
  },
  { title: 'runId', key: 'runId', width: 100, render: row => h('span', { class: 'mono' }, row.runId.slice(0, 8)) },
]

async function load() {
  loading.value = true
  error.value = ''
  try {
    const r = await fetch('/api/content-index/repairs?limit=100')
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    const data = await r.json()
    account.value = data.account || ''
    rows.value = Array.isArray(data.repairs) ? data.repairs : []
  } catch (e: any) {
    error.value = '读取索引修复记录失败：' + (e?.message || '网络错误')
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<style scoped>
.content-index { padding: 8px; height: 100%; overflow: auto; }
.muted { color: #888; font-size: 12px; }
.mono { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; }
.remaining-warn { color: #e0a020; font-weight: 600; }
.remaining-ok { color: #18a058; }
.empty { color: #888; font-size: 13px; padding: 16px 4px; }
</style>
