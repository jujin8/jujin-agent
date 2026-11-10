<template>
  <NCard size="small">
    <template #header>
      <div class="hdr">
        <span style="font-weight:600">站点配方</span>
        <span class="hint">web_fetch 的 siteId —— 站点 + 参数，省一步拼 URL</span>
        <NButton size="tiny" @click="startCreate">新增</NButton>
      </div>
    </template>

    <div v-if="loading" class="empty">读取中…</div>
    <div v-else-if="rows.length === 0" class="empty">还没有站点配方</div>
    <table v-else class="tbl">
      <thead>
        <tr>
          <th style="width:120px">id</th>
          <th style="width:150px">名称</th>
          <th>模板</th>
          <th style="width:90px">参数</th>
          <th style="width:60px">来源</th>
          <th style="width:56px"></th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="row in rows" :key="row.id">
          <td class="mono">{{ row.id }}</td>
          <td>{{ row.title }}</td>
          <td class="mono ellipsis" :title="row.url">{{ row.url }}</td>
          <td class="mono">{{ row.params.length ? row.params.join(', ') : '—' }}</td>
          <td>
            <span :class="['badge', row.source === 'builtin' ? 'badge-builtin' : 'badge-user']">
              {{ row.source === 'builtin' ? '内置' : '我的' }}
            </span>
          </td>
          <td>
            <NButton size="tiny" text @click="startEdit(row)">
              {{ row.source === 'builtin' ? '复制' : '编辑' }}
            </NButton>
          </td>
        </tr>
      </tbody>
    </table>

    <NModal v-model:show="editing" preset="card" style="max-width:640px"
      :title="form.isNew ? '新增站点配方' : '编辑站点配方 ' + form.id">
      <div class="form">
        <label class="lbl">站点 id（字母数字与连字符）</label>
        <NInput v-model:value="form.id" size="small" :disabled="!form.isNew" placeholder="eastmoney" />

        <label class="lbl">名称</label>
        <NInput v-model:value="form.title" size="small" placeholder="东方财富站内搜索" />

        <label class="lbl">URL 模板（占位写成 {参数名}）</label>
        <NInput v-model:value="form.url" size="small"
          placeholder="https://so.eastmoney.com/web/s?keyword={q}" />

        <label class="lbl">参数（逗号分隔，必须与模板占位一一对应）</label>
        <NInput v-model:value="form.paramsText" size="small" placeholder="q" />

        <div class="divider"></div>

        <div class="hint">试抓：填一组示例值走一次真实抓取（与运行时同一条路径，不落盘）</div>
        <div v-for="p in declaredParams" :key="p" class="kv">
          <span class="key mono">{{ p }}</span>
          <NInput v-model:value="sampleValues[p]" size="small" placeholder="示例值" />
        </div>

        <div class="ops">
          <NButton size="small" :loading="verifying" @click="doVerify">试抓一次</NButton>
          <NButton size="small" type="primary" :loading="saving" @click="doSave">保存</NButton>
          <NButton v-if="!form.isNew" size="small" quaternary @click="doDelete">删除</NButton>
        </div>

        <div v-if="verify" :class="['result', verify.ok ? 'result-ok' : 'result-warn']">
          <div>HTTP {{ verify.status }} · 正文 {{ verify.chars }} 字 · {{ verify.title || '(无标题)' }}</div>
          <div v-if="verify.suspect" class="suspect">⚠️ {{ verify.suspect }}</div>
          <div v-else class="good">看起来是正文</div>
          <div class="url mono">{{ verify.url }}</div>
          <div v-if="verify.snippet" class="snippet">{{ verify.snippet }}</div>
        </div>
      </div>
    </NModal>
  </NCard>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { NButton, NCard, NInput, NModal, useMessage } from 'naive-ui'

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
const sampleValues = reactive<Record<string, string>>({})

const form = reactive({ isNew: true, id: '', title: '', url: '', paramsText: '' })

const declaredParams = computed<string[]>(() =>
  form.paramsText.split(/[,，\s]+/).map(s => s.trim()).filter(Boolean))

async function load(): Promise<void> {
  loading.value = true
  try {
    const r = await fetch('/api/sites')
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    const body = await r.json()
    rows.value = (body.sites ?? []) as SiteRow[]
  } catch (e) {
    message.error(`读取站点列表失败：${(e as Error).message}`)
  } finally {
    loading.value = false
  }
}

function reset(): void {
  form.id = ''
  form.title = ''
  form.url = ''
  form.paramsText = ''
  Object.keys(sampleValues).forEach(k => { delete sampleValues[k] })
  verify.value = null
}

function startCreate(): void {
  reset()
  form.isNew = true
  editing.value = true
}

function startEdit(row: SiteRow): void {
  reset()
  // 内置条目只读：点"复制"是新建同模板的用户条目（换 id）
  const builtin = row.source === 'builtin'
  form.isNew = builtin
  form.id = builtin ? row.id + '-mine' : row.id
  form.title = builtin ? row.title + '（我的）' : row.title
  form.url = row.url
  form.paramsText = row.params.join(',')
  editing.value = true
}

async function doVerify(): Promise<void> {
  verifying.value = true
  verify.value = null
  try {
    const r = await fetch('/api/sites/verify', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        url: form.url,
        params: declaredParams.value,
        values: { ...sampleValues },
      }),
    })
    const body = await r.json().catch(() => ({}))
    if (!r.ok) throw new Error(body.error || body.message || `HTTP ${r.status}`)
    verify.value = body as VerifyResult
  } catch (e) {
    message.error(`试抓失败：${(e as Error).message}`)
  } finally {
    verifying.value = false
  }
}

async function doSave(): Promise<void> {
  const id = form.id.trim()
  if (!id) { message.warning('站点 id 不能为空'); return }
  saving.value = true
  try {
    const r = await fetch(`/api/sites/${encodeURIComponent(id)}`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ title: form.title, url: form.url, params: declaredParams.value }),
    })
    const body = await r.json().catch(() => ({}))
    if (!r.ok) throw new Error(body.error || body.message || `HTTP ${r.status}`)
    message.success('已保存')
    editing.value = false
    await load()
  } catch (e) {
    message.error(`保存失败：${(e as Error).message}`)
  } finally {
    saving.value = false
  }
}

async function doDelete(): Promise<void> {
  try {
    const r = await fetch(`/api/sites/${encodeURIComponent(form.id)}`, { method: 'DELETE' })
    const body = await r.json().catch(() => ({}))
    if (!r.ok) throw new Error(body.error || body.message || `HTTP ${r.status}`)
    message.success('已删除')
    editing.value = false
    await load()
  } catch (e) {
    message.error(`删除失败：${(e as Error).message}`)
  }
}

onMounted(load)
</script>

<style scoped>
.hdr { display: flex; align-items: center; gap: 10px; }
.hint { font-size: 12px; color: #888; }
.empty { font-size: 13px; color: #888; padding: 8px 0; }
.tbl { width: 100%; border-collapse: collapse; font-size: 13px; }
.tbl th { text-align: left; font-weight: 500; color: #888; font-size: 12px; padding: 6px 8px;
  border-bottom: 1px solid rgba(128,128,128,.2); }
.tbl td { padding: 6px 8px; border-bottom: 1px solid rgba(128,128,128,.1); }
.mono { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
.ellipsis { max-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.badge { font-size: 11px; padding: 1px 6px; border-radius: 8px; }
.badge-builtin { background: rgba(128,128,128,.15); color: #666; }
.badge-user { background: rgba(24,160,88,.15); color: #18a058; }
.form { display: flex; flex-direction: column; gap: 6px; }
.lbl { font-size: 12px; color: #888; margin-top: 4px; }
.divider { height: 1px; background: rgba(128,128,128,.2); margin: 8px 0 2px; }
.kv { display: flex; align-items: center; gap: 8px; }
.key { font-size: 12px; width: 64px; text-align: right; color: #888; }
.ops { display: flex; gap: 8px; margin-top: 8px; }
.result { margin-top: 10px; padding: 8px 10px; border-radius: 6px; font-size: 12px; }
.result-ok { background: rgba(24,160,88,.10); }
.result-warn { background: rgba(208,48,80,.10); }
.suspect { margin-top: 4px; color: #d03050; }
.good { margin-top: 4px; color: #18a058; }
.url { margin-top: 4px; color: #888; word-break: break-all; }
.snippet { margin-top: 6px; padding: 6px 8px; background: rgba(128,128,128,.08);
  border-radius: 4px; color: #666; max-height: 120px; overflow: auto; }
</style>
