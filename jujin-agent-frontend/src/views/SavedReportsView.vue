<template>
  <div class="saved-reports">
    <NCard size="small" title="已存报告">
      <template #header-extra>
        <NSpace align="center" :size="8">
          <span class="muted">当前账户：{{ account || '—' }}</span>
          <NButton size="small" secondary :loading="loading" @click="load">刷新</NButton>
        </NSpace>
      </template>
      <NAlert v-if="error" type="error" :show-icon="false" style="margin-bottom:12px">{{ error }}</NAlert>
      <div class="report-layout">
        <div class="report-list">
          <button v-for="r in reports" :key="r.reportId" class="report-item"
                  :class="{ active: r.reportId === selectedId }" @click="open(r.reportId)">
            <span class="report-title">{{ r.title || '未命名报告' }}</span>
            <span class="report-time">{{ fmtTime(r.createdAt) }}</span>
          </button>
          <div v-if="!reports.length && !loading" class="empty">暂无已存报告。</div>
        </div>
        <div class="report-detail">
          <template v-if="detail">
            <h3>{{ detail.title || '未命名报告' }}</h3>
            <div class="meta">{{ fmtTime(detail.createdAt) }} · {{ detail.indexed ? '已进检索' : '未进检索' }}</div>
            <div class="markdown" v-html="renderMarkdown(detail.markdown)"></div>
            <section v-if="detail.cards?.length" class="sources">
              <h4>来源</h4>
              <article v-for="(c, i) in detail.cards" :key="i" class="source-card">
                <a v-if="c.url" :href="c.url" target="_blank" rel="noreferrer" class="source-title">{{ c.title || c.url }}</a>
                <div v-else class="source-title">{{ c.title || c.id }}</div>
                <div v-if="c.siteName || c.publishedAt" class="source-meta">
                  {{ [c.siteName, c.publishedAt].filter(Boolean).join(' · ') }}
                </div>
                <div v-if="c.summary" class="source-summary">{{ c.summary }}</div>
              </article>
            </section>
          </template>
          <div v-else class="empty">从左侧选择一份报告。</div>
        </div>
      </div>
    </NCard>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { NCard, NButton, NSpace, NAlert } from 'naive-ui'

interface ReportRow { reportId: string; title?: string; indexed?: boolean; createdAt?: string }
interface SourceCard { id?: string; title?: string; url?: string; siteName?: string; publishedAt?: string; summary?: string }
interface Detail extends ReportRow { markdown?: string; cards?: SourceCard[] }

const reports = ref<ReportRow[]>([])
const detail = ref<Detail | null>(null)
const selectedId = ref('')
const account = ref('')
const loading = ref(false)
const error = ref('')

async function load() {
  loading.value = true; error.value = ''
  try {
    const res = await fetch('/api/reports')
    if (!res.ok) throw new Error(await res.text())
    const data = await res.json()
    account.value = data.account || ''
    reports.value = Array.isArray(data.reports) ? data.reports : []
    if (!selectedId.value && reports.value.length) await open(reports.value[0]!.reportId)
  } catch (e: any) {
    error.value = '读取报告列表失败：' + (e?.message || e)
  } finally { loading.value = false }
}

async function open(id: string) {
  selectedId.value = id; error.value = ''
  try {
    const res = await fetch('/api/reports/' + encodeURIComponent(id))
    if (!res.ok) throw new Error(await res.text())
    detail.value = await res.json()
  } catch (e: any) {
    error.value = '读取报告详情失败：' + (e?.message || e)
    detail.value = null
  }
}

function fmtTime(raw?: string) {
  if (!raw) return '—'
  const d = new Date(raw)
  return Number.isNaN(d.getTime()) ? raw : d.toLocaleString('zh-CN', { hour12: false })
}

function renderMarkdown(text?: string) {
  if (!text) return ''
  return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    .replace(/\*\*(.+?)\*\*/g, '<b>$1</b>').replace(/`(.+?)`/g, '<code>$1</code>')
    .replace(/\n/g, '<br>')
}

onMounted(load)
</script>

<style scoped>
.saved-reports { padding: 8px; height: 100%; overflow: auto; }
.muted { color: #888; font-size: 12px; }
.report-layout { display: flex; gap: 16px; min-height: 360px; }
.report-list { width: 260px; border-right: 1px solid #333; padding-right: 10px; }
.report-item { display: flex; flex-direction: column; gap: 3px; width: 100%; text-align: left; padding: 9px; border: 0; border-radius: 6px; background: transparent; color: inherit; cursor: pointer; }
.report-item:hover, .report-item.active { background: #2a2a42; }
.report-title { font-size: 13px; font-weight: 600; }
.report-time { font-size: 11px; color: #888; }
.report-detail { flex: 1; min-width: 0; }
.report-detail h3 { margin: 0 0 4px; }
.meta { color: #888; font-size: 12px; margin-bottom: 12px; }
.markdown { line-height: 1.7; font-size: 14px; overflow-wrap: break-word; }
.sources { margin-top: 20px; border-top: 1px solid #333; padding-top: 10px; }
.sources h4 { margin: 0 0 8px; font-size: 13px; }
.source-card { border: 1px solid #3a3a50; border-radius: 8px; padding: 8px 10px; margin: 7px 0; }
.source-title { font-size: 13px; font-weight: 600; color: #6ca8ff; text-decoration: none; }
.source-title:hover { text-decoration: underline; }
.source-meta { color: #888; font-size: 11px; margin-top: 3px; }
.source-summary { color: #bbb; font-size: 12px; margin-top: 3px; line-height: 1.5; }
.empty { color: #888; font-size: 13px; padding: 20px 0; }
</style>
