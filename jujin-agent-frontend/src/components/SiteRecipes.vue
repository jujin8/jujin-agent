<template>
  <NCard size="small" title="站点配方">
    <template #header-extra>
      <NSpace :size="6">
        <span style="font-size:12px;color:#888">web_fetch 的 siteId —— 站点 + 参数，省一步拼 URL</span>
        <NButton size="tiny" @click="startCreate">新增</NButton>
      </NSpace>
    </template>

    <NDataTable size="small" :columns="columns" :data="rows" :loading="loading" :max-height="260" />

    <NModal v-model:show="editing" preset="card" style="max-width:640px"
      :title="form.isNew ? '新增站点配方' : '编辑站点配方 ' + form.id">
      <NSpace vertical :size="10">
        <div>
          <label class="lbl">站点 id（仅字母数字与连字符）</label>
          <NInput v-model:value="form.id" size="small" :disabled="!form.isNew"
            placeholder="eastmoney" />
        </div>
        <div>
          <label class="lbl">名称</label>
          <NInput v-model:value="form.title" size="small" placeholder="东方财富站内搜索" />
        </div>
        <div>
          <label class="lbl">URL 模板（占位写成 {参数名}）</label>
          <NInput v-model:value="form.url" size="small"
            placeholder="https://so.eastmoney.com/web/s?keyword={q}" />
        </div>
        <div>
          <label class="lbl">参数（逗号分隔，必须与模板占位一一对应）</label>
          <NInput v-model:value="form.paramsText" size="small" placeholder="q" />
        </div>

        <NDivider style="margin:6px 0" />

        <div style="font-size:12px;color:#888">
          试抓：填一组示例值走一次真实抓取（与运行时同一条路径，不落盘）
        </div>
        <NSpace v-for="p in declaredParams" :key="p" align="center" :size="6">
          <span style="font-size:12px;width:64px;text-align:right;color:#888">{{ p }}</span>
          <NInput v-model:value="sampleValues[p]" size="small" style="width:280px" placeholder="示例值" />
        </NSpace>
        <NSpace :size="8">
          <NButton size="small" :loading="verifying" @click="doVerify">试抓一次</NButton>
          <NButton size="small" type="primary" :loading="saving" @click="doSave">保存</NButton>
          <NButton v-if="!form.isNew" size="small" quaternary @click="doDelete">删除</NButton>
        </NSpace>

        <NAlert v-if="verify" :type="verify.ok ? 'success' : 'warning'" :bordered="false"
          style="margin-top:4px">
          <div style="font-size:12px">
            <div>HTTP {{ verify.status }} · 正文 {{ verify.chars }} 字 · {{ verify.title || '(无标题)' }}</div>
            <div v-if="verify.suspect" style="margin-top:4px;color:#d03050">
              ⚠️ {{ verify.suspect }}
            </div>
            <div v-else style="margin-top:4px;color:#18a058">看起来是正文</div>
            <div style="margin-top:4px;color:#888;word-break:break-all">{{ verify.url }}</div>
            <div v-if="verify.snippet" class="snippet">{{ verify.snippet }}</div>
          </div>
        </NAlert>
      </NSpace>
    </NModal>
  </NCard>
</template>

<script setup lang="ts">
import { computed, h, onMounted, reactive, ref } from 'vue'
import {
  NAlert, NButton, NCard, NDataTable, NDivider, NInput, NModal, NSpace, NTag, useMessage,
} from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'

interface SiteRow {
  id: string
  title: string
  url: string
  params: string[]
  source: 'builtin' | 'user'
}

interface VerifyResult {
  ok: boolean
  url: string
  status: number
  title: string | null
  chars: number
  suspect: string | null
  snippet: string
}

const message = useMessage()
const rows = ref<SiteRow[]>([])
const loading = ref(false)
const editing = ref(false)
const saving = ref(false)
const verifying = ref(false)
const verify = ref<VerifyResult | null>(null)

const form = reactive({ isNew: true, id: '', title: '', url: '', paramsText: '' })
const sampleValues = reactive<Record<string, string>>({})

const declaredParams = computed(() =>
  form.paramsText.split(/[,，\s]+/).map(s => s.trim()).filter(Boolean))

const columns: DataTableColumns<SiteRow> = [
  { title: 'id', key: 'id', width: 120 },
  { title: '名称', key: 'title', width: 160, ellipsis: { tooltip: true } },
  { title: '模板', key: 'url', ellipsis: { tooltip: true } },
  { title: '参数', key: 'params', width: 110, render: r => r.params.join(', ') || '—' },
  {
    title: '来源', key: 'source', width: 80,
    render: r => h(NTag, { size: 'tiny', bordered: false, type: r.source === 'builtin' ? 'default' : 'success' },
      { default: () => (r.source === 'builtin' ? '内置' : '我的') }),
  },
  {
    title: '', key: 'ops', width: 70,
    render: r => h(NButton, {
      size: 'tiny', text: true,
      onClick: () => startEdit(r),
    }, { default: () => (r.source === 'builtin' ? '复制' : '编辑') }),
  },
]

async function load() {
  loading.value = true
  try {
    const r = await fetch('/api/sites')
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    const body = await r.json()
    rows.value = body.sites ?? []
  } catch (e: any) {
    message.error(`读取站点列表失败：${e.message}`)
  } finally {
    loading.value = false
  }
}

function reset() {
  form.id = ''
  form.title = ''
  form.url = ''
  form.paramsText = ''
  Object.keys(sampleValues).forEach(k => delete sampleValues[k])
  verify.value = null
}

function startCreate() {
  reset()
  form.isNew = true
  editing.value = true
}

function startEdit(row: SiteRow) {
  reset()
  // 内置条目只读：点"复制"是新建同模板的用户条目（换 id）
  form.isNew = row.source === 'builtin'
  form.id = row.source === 'builtin' ? row.id + '-mine' : row.id
  form.title = row.source === 'builtin' ? row.title + '（我的）' : row.title
  form.url = row.url
  form.paramsText = row.params.join(',')
  editing.value = true
}

async function doVerify() {
  verifying.value = true
  verify.value = null
  try {
    const r = await fetch('/api/sites/verify', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ url: form.url, params: declaredParams.value, values: { ...sampleValues } }),
    })
    const body = await r.json().catch(() => ({}))
    if (!r.ok) throw new Error(body.error || body.message || `HTTP ${r.status}`)
    verify.value = body as VerifyResult
  } catch (e: any) {
    message.error(`试抓失败：${e.message}`)
  } finally {
    verifying.value = false
  }
}

async function doSave() {
  if (!form.id.trim()) { message.warning('站点 id 不能为空'); return }
  saving.value = true
  try {
    const r = await fetch(`/api/sites/${encodeURIComponent(form.id.trim())}`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        title: form.title,
        url: form.url,
        params: declaredParams.value,
      }),
    })
    const body = await r.json().catch(() => ({}))
    if (!r.ok) throw new Error(body.error || body.message || `HTTP ${r.status}`)
    message.success('已保存')
    editing.value = false
    await load()
  } catch (e: any) {
    message.error(`保存失败：${e.message}`)
  } finally {
    saving.value = false
  }
}

async function doDelete() {
  try {
    const r = await fetch(`/api/sites/${encodeURIComponent(form.id)}`, { method: 'DELETE' })
    const body = await r.json().catch(() => ({}))
    if (!r.ok) throw new Error(body.error || body.message || `HTTP ${r.status}`)
    message.success('已删除')
    editing.value = false
    await load()
  } catch (e: any) {
    message.error(`删除失败：${e.message}`)
  }
}

onMounted(load)
</script>

<style scoped>
.lbl { display: block; font-size: 12px; color: #888; margin-bottom: 4px; }
.snippet {
  margin-top: 6px; padding: 6px 8px; background: rgba(128,128,128,.08);
  border-radius: 4px; font-size: 12px; color: #666; max-height: 120px; overflow: auto;
}
</style>
