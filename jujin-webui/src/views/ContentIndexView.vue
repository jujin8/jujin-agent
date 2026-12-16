<template>
  <div class="content-index">
    <NCard size="small" title="索引修复记录">
      <template #header-extra>
        <NSpace align="center" :size="8">
          <span class="muted">当前账户：{{ account || '—' }}</span>
          <NSelect
            v-model:value="filterCode"
            :options="codeOptions"
            clearable
            size="small"
            placeholder="全部动作"
            style="width:160px"
            @update:value="onFilterChange"
          />
          <NButton size="small" secondary :loading="loading" @click="load">刷新</NButton>
          <NButton size="small" secondary @click="exportIndex('documents')">导出文档索引</NButton>
          <NButton size="small" secondary @click="exportIndex('reports')">导出报告索引</NButton>
        </NSpace>
      </template>

      <NAlert v-if="error" type="error" :show-icon="false" style="margin-bottom:12px">
        {{ error }}
      </NAlert>

      <NDataTable
        :columns="columns"
        :data="rows"
        :loading="loading"
        :pagination="false"
        :bordered="false"
        size="small"
        :row-key="(row: RepairRow) => row.runId + ':' + row.code + ':' + row.key"
      />
      <div v-if="!loading && !error && rows.length === 0" class="empty">
        暂无索引修复记录。定时任务执行安全修复后，这里会显示每次动作。
      </div>
      <div class="footer">
        <span class="muted">共 {{ total }} 条</span>
        <NPagination
          :page="page"
          :page-size="pageSize"
          :item-count="total"
          :page-sizes="[10, 20, 50, 100]"
          show-size-picker
          size="small"
          @update:page="onPageChange"
          @update:page-size="onPageSizeChange"
        />
      </div>
    </NCard>
  </div>
</template>

<script setup lang="ts">
import { computed, h, onMounted, ref } from 'vue'
import { api } from '../api/client'
import { downloadBlob } from '../utils/download'
import type { RepairList, RepairRow } from '../api/generated'
import { NCard, NDataTable, NButton, NSpace, NAlert, NTag, NSelect, NPagination } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'

const rows = ref<RepairRow[]>([])
const account = ref('')
const loading = ref(false)
const error = ref('')
const total = ref(0)
const page = ref(1)
const pageSize = ref(20)
const filterCode = ref<string | null>(null)
const codes = ref<string[]>([])

const codeLabels: Record<string, string> = {
  DELETE_LEGACY_INDEX: '删除旧索引',
  PRUNE_DANGLING_DOCUMENT: '清理文档悬空索引',
  PRUNE_DANGLING_REPORT: '清理报告悬空索引',
  ADD_ORPHAN_REPORT_INDEX: '补登记孤儿报告',
}

function codeLabel(code: string) {
  return codeLabels[code] || code
}

const codeOptions = computed(() => codes.value.map(c => ({ label: codeLabel(c), value: c })))

function tagType(code: string) {
  if (code.startsWith('DELETE') || code.startsWith('PRUNE')) return 'warning'
  if (code.startsWith('ADD')) return 'success'
  return 'default'
}

function fmtTime(raw: string) {
  const d = new Date(raw)
  return Number.isNaN(d.getTime()) ? raw : d.toLocaleString('zh-CN', { hour12: false })
}

const columns: DataTableColumns<RepairRow> = [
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

let loadSeq = 0
async function load() {
  const seq = ++loadSeq
  loading.value = true
  error.value = ''
  try {
    const params = new URLSearchParams({
      limit: String(pageSize.value),
      offset: String((page.value - 1) * pageSize.value),
    })
    if (filterCode.value) params.set('code', filterCode.value)
    const data = await api.get<RepairList>('/api/content-index/repairs?' + params.toString())
    if (seq !== loadSeq) return
    account.value = data.account || ''
    total.value = Number(data.total) || 0
    codes.value = Array.isArray(data.codes) ? data.codes : []
    rows.value = Array.isArray(data.repairs) ? data.repairs : []
  } catch (e: any) {
    if (seq === loadSeq) error.value = '读取索引修复记录失败：' + (e?.message || '网络错误')
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

function onPageChange(p: number) { page.value = p; load() }
function onPageSizeChange(size: number) { pageSize.value = size; page.value = 1; load() }
function onFilterChange() { page.value = 1; load() }

async function exportIndex(kind: 'documents' | 'reports') {
  // 必须经统一 API client（含 /bff/v1 映射与 Bearer 鉴权），不能 window.open 裸路径。
  try {
    const text = await api.text(`/api/content-index/${kind}/export`)
    downloadBlob(new Blob([text], { type: 'application/x-ndjson;charset=utf-8' }),
      `${kind}-index.jsonl`)
  } catch (e: any) {
    error.value = '导出失败：' + (e?.message || '网络错误')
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
.footer { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding-top: 12px; flex-wrap: wrap; }
</style>
