<template>
  <div class="setup-view">
    <NCard size="small" title="连接大模型">
      <NAlert v-if="setup.unavailable" type="info" :show-icon="false">
        当前版本不提供首启向导（企业版由管理员通过环境变量/Secret 配置模型）。
      </NAlert>

      <template v-else>
        <NAlert v-if="setup.error" type="warning" :show-icon="false" class="mb">
          读取模型状态失败：{{ setup.error }}。你仍然可以直接去
          <router-link to="/chat">对话</router-link>；若发送失败，再回来检查配置。
        </NAlert>

        <div v-if="status" class="status-row">
          <NTag size="small" :bordered="false" :type="status.llm.configured ? 'success' : 'warning'">
            {{ status.llm.configured ? '已配置' : '未配置' }}
          </NTag>
          <NTag v-if="status.llm.keySource !== 'missing'" size="small" :bordered="false" type="info">
            来源：{{ sourceLabel(status.llm.keySource) }}
          </NTag>
          <NTag v-if="status.llm.attention !== 'none'" size="small" :bordered="false" type="warning">
            {{ attentionLabel(status.llm.attention) }}
          </NTag>
          <span class="muted">当前网关：{{ status.llm.baseUrl || '—' }}</span>
        </div>

        <div class="grid">
          <div class="form-pane">
            <NForm label-placement="top" size="small">
              <NFormItem label="服务商">
                <NSelect v-model:value="preset" :options="presetOptions"
                  @update:value="applyPreset" />
              </NFormItem>
              <NFormItem label="Base URL">
                <NInput v-model:value="baseUrl" placeholder="https://api.deepseek.com/v1" />
              </NFormItem>
              <NFormItem label="快速模型">
                <NInput v-model:value="fastModel" placeholder="deepseek-v4-flash" />
              </NFormItem>
              <NFormItem label="深度模型">
                <NInput v-model:value="deepModel" placeholder="deepseek-v4-pro" />
                <span class="hint">诊断/回测会用深度模型；与快速模型相同则只测一次。</span>
              </NFormItem>
              <NFormItem label="API Key">
                <NInput v-model:value="apiKey" type="password" show-password-on="click"
                  :placeholder="keyPlaceholder" />
                <span class="hint">只保存在本机当前账户，测试和保存都不会回显 key。</span>
              </NFormItem>
            </NForm>

            <NSpace :size="8" class="actions">
              <NButton type="primary" :loading="testing" :disabled="saving" @click="test">
                测试连接
              </NButton>
              <NButton :loading="saving" :disabled="testing || !testResult?.ok" @click="save">
                保存并开始使用
              </NButton>
              <NButton quaternary @click="refreshStatus">刷新状态</NButton>
            </NSpace>

            <NAlert v-if="testResult" :type="testResult.ok ? 'success' : 'error'" :show-icon="false" class="mt">
              <div>{{ testResult.message }}</div>
              <div v-for="c in testResult.checks" :key="c.tier + c.model" class="check-line">
                <NTag size="tiny" :bordered="false" :type="c.ok ? 'success' : 'error'">
                  {{ c.tier === 'fast' ? '快速' : '深度' }}
                </NTag>
                <span>{{ c.model }}</span>
                <span class="muted">
                  {{ c.ok ? '可用' : '失败' }}
                  <template v-if="c.httpStatus"> · HTTP {{ c.httpStatus }}</template>
                  <template v-if="c.latencyMs"> · {{ c.latencyMs }}ms</template>
                  <template v-if="c.message"> · {{ c.message }}</template>
                </span>
              </div>
            </NAlert>
            <NAlert v-if="saveError" type="error" :show-icon="false" class="mt">{{ saveError }}</NAlert>
            <NAlert v-if="saved" type="success" :show-icon="false" class="mt">
              已保存到当前账户，立即生效。正在进入对话…
            </NAlert>
          </div>

          <div class="data-pane">
            <NCard size="small" title="数据准备">
              <template #header-extra>
                <NTag size="small" :bordered="false" :type="backfillTagType">
                  {{ backfillLabel }}
                </NTag>
              </template>
              <template v-if="status">
                <NAlert v-if="backfillError" type="error" :show-icon="false" class="mb">
                  {{ backfillError }}
                </NAlert>
                <NAlert v-if="status.data.stockIndexCodes === 0" type="info" :show-icon="false" class="mb">
                  股票列表尚未加载，暂不能启动回填；等待初始化/网络恢复后刷新即可。
                </NAlert>
                <div class="data-line">
                  <span>股票列表</span>
                  <strong>{{ status.data.stockIndexCodes }}</strong>
                </div>
                <div class="data-line">
                  <span>行情覆盖</span>
                  <strong>{{ status.data.quote.codes }} 只</strong>
                  <span class="muted" v-if="status.data.quote.latest">最新 {{ status.data.quote.latest }}</span>
                </div>
                <div class="data-line">
                  <span>后台回填</span>
                  <strong>{{ status.data.backfill.percent }}%</strong>
                  <span class="muted" v-if="status.data.backfill.currentWindow">
                    {{ status.data.backfill.currentWindow }}
                  </span>
                </div>
                <NProgress type="line" :percentage="status.data.backfill.percent" :show-indicator="false" class="progress" />
                <NSpace :size="8" class="mt">
                  <NButton v-if="canStartBackfill" size="small" type="primary" secondary
                    :loading="startingBackfill" :disabled="startingBackfill" @click="startBackfill">
                    开始 / 继续回填
                  </NButton>
                  <router-link to="/data">
                    <NButton size="small" quaternary>查看窗口详情</NButton>
                  </router-link>
                </NSpace>
                <p class="hint mt">
                  首次启动会在后台按“近 → 远”窗口回填；回填期间也可以先对话，
                  工具会在数据不足时说明缺什么。
                </p>
              </template>
              <NEmpty v-else description="状态加载中" />
            </NCard>
          </div>
        </div>
      </template>
    </NCard>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  NAlert, NButton, NCard, NEmpty, NForm, NFormItem, NInput, NProgress,
  NSelect, NSpace, NTag,
} from 'naive-ui'
import { api, ApiError } from '../api/client'
import { useSetupStore } from '../stores/setup'
import type { SetupLlmTestResult, SetupStatus } from '../api/generated'

const router = useRouter()
const setup = useSetupStore()
const status = computed<SetupStatus | null>(() => setup.status)

const preset = ref<'deepseek' | 'custom'>('deepseek')
const presetOptions = [
  { label: 'DeepSeek 官方', value: 'deepseek' },
  { label: '自定义 OpenAI 兼容网关', value: 'custom' },
]
const baseUrl = ref('https://api.deepseek.com/v1')
const fastModel = ref('deepseek-v4-flash')
const deepModel = ref('deepseek-v4-pro')
const apiKey = ref('')
const testing = ref(false)
const saving = ref(false)
const startingBackfill = ref(false)
const testResult = ref<SetupLlmTestResult | null>(null)
const saveError = ref('')
const backfillError = ref('')
const saved = ref(false)
let timer: ReturnType<typeof setInterval> | null = null
let prefilled = false
let testSeq = 0
let alive = true

const keyPlaceholder = computed(() => {
  if (status.value?.llm.keySource === 'account') return '已配置，留空保留当前 key'
  if (status.value?.llm.keySource === 'global') return '当前使用全局 key；留空继续使用全局'
  return 'sk-...'
})

const backfillLabel = computed(() => ({
  idle: '未开始', running: '回填中', paused: '已暂停', completed: '已完成',
  failed: '失败', cancelled: '已停止',
}[status.value?.data.backfill.status ?? 'idle'] ?? status.value?.data.backfill.status ?? '未开始'))

const backfillTagType = computed<'default' | 'success' | 'warning' | 'error' | 'info'>(() => {
  switch (status.value?.data.backfill.status) {
    case 'running': return 'info'
    case 'completed': return 'success'
    case 'paused': return 'warning'
    case 'failed':
    case 'cancelled': return 'error'
    default: return 'default'
  }
})

const canStartBackfill = computed(() => {
  const s = status.value?.data.backfill.status
  const hasIndex = (status.value?.data.stockIndexCodes ?? 0) > 0
  return hasIndex && (s === 'idle' || s === 'paused' || s === 'failed' || s === 'cancelled')
})

function sourceLabel(source: string) {
  return source === 'account' ? '当前账户' : source === 'global' ? '全局配置' : '未配置'
}

function attentionLabel(attention: string) {
  return ({
    invalid_key: 'Key 无效', insufficient_balance: '余额不足', rate_limited: '被限流',
    unreachable: '网关不可达', unverified: '尚未验证',
  } as Record<string, string>)[attention] || attention
}

function applyPreset(value: 'deepseek' | 'custom') {
  if (value !== 'deepseek') return
  baseUrl.value = 'https://api.deepseek.com/v1'
  fastModel.value = 'deepseek-v4-flash'
  deepModel.value = 'deepseek-v4-pro'
}
function prefillFromStatus(s: SetupStatus) {
  if (prefilled) return
  prefilled = true
  if (s.llm.baseUrl) baseUrl.value = s.llm.baseUrl
  if (s.llm.fastModel) fastModel.value = s.llm.fastModel
  if (s.llm.deepModel) deepModel.value = s.llm.deepModel
  preset.value = s.llm.baseUrl.includes('api.deepseek.com') ? 'deepseek' : 'custom'
}
watch(status, (s) => { if (s) prefillFromStatus(s) }, { immediate: true })
// 改过任一字段，旧测试结果不再代表当前配置；在途测试响应也一并作废。
watch([baseUrl, fastModel, deepModel, apiKey], () => {
  testSeq++
  testing.value = false
  testResult.value = null
  saveError.value = ''
})

async function refreshStatus() {
  backfillError.value = ''
  await setup.load({ probe: true })
  restartTimer()
}

async function test() {
  const seq = ++testSeq
  testing.value = true
  saveError.value = ''
  testResult.value = null
  try {
    const result = await api.post<SetupLlmTestResult>('/api/setup/llm/test', {
      baseUrl: baseUrl.value.trim(),
      fastModel: fastModel.value.trim(),
      deepModel: deepModel.value.trim(),
      apiKey: apiKey.value.trim() || undefined,
    })
    if (seq !== testSeq) return
    testResult.value = result
  } catch (e: any) {
    if (seq !== testSeq) return
    testResult.value = {
      ok: false,
      message: e instanceof ApiError
        ? (e.help ? `${e.message}（${e.help}）` : e.message)
        : '连接测试失败',
      checks: [],
    }
  } finally {
    if (seq === testSeq) testing.value = false
  }
}

async function save() {
  if (!testResult.value?.ok) {
    saveError.value = '请先测试连接，通过后再保存'
    return
  }
  saving.value = true
  saveError.value = ''
  try {
    const values: Record<string, string> = {
      LLM_BASE_URL: baseUrl.value.trim(),
      LLM_FAST_MODEL: fastModel.value.trim(),
      LLM_DEEP_MODEL: deepModel.value.trim(),
    }
    // 空 key 表示“保留当前 key”，绝不能写空串（后端空串=不改）。
    if (apiKey.value.trim()) values.LLM_API_KEY = apiKey.value.trim()
    // 向导没有备用网关字段；换主网关时显式清掉旧备用地址，避免把新 key 发到旧 backup。
    await api.put('/api/settings/keys', {
      scope: 'account', values, clear: ['LLM_BACKUP_URL'],
    })
    // key 只应存在于这次请求的内存里。
    apiKey.value = ''
    saved.value = true
    await setup.load({ probe: true })
    if (status.value?.llm.configured) {
      router.push('/chat')
    }
  } catch (e: any) {
    saveError.value = e instanceof ApiError ? e.message : '保存失败'
  } finally {
    saving.value = false
  }
}

async function startBackfill() {
  if (!canStartBackfill.value) return
  startingBackfill.value = true
  backfillError.value = ''
  try {
    await api.post('/api/data/backfill?phases=kline_daily,periods,adjfactor')
    await setup.load()
    restartTimer()
  } catch (e: any) {
    backfillError.value = e?.message || '启动回填失败'
  } finally {
    startingBackfill.value = false
  }
}

function restartTimer() {
  if (!alive) return
  if (timer) clearInterval(timer)
  const ms = status.value?.data.backfill.running ? 3_000 : 15_000
  timer = setInterval(() => {
    if (!alive || setup.unavailable) return
    setup.load()
  }, ms)
}

watch(() => status.value?.data.backfill.running, restartTimer)

onMounted(async () => {
  await setup.load({ probe: true })
  if (!alive) return
  restartTimer()
})

onUnmounted(() => {
  alive = false
  if (timer) {
    clearInterval(timer)
    timer = null
  }
})
</script>

<style scoped>
.setup-view { padding: 12px; height: 100%; overflow: auto; }
.mb { margin-bottom: 12px; }
.mt { margin-top: 12px; }
.muted { color: #888; font-size: 12px; }
.hint { color: #888; font-size: 11px; line-height: 1.5; }
.status-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 12px; }
.grid { display: grid; grid-template-columns: minmax(320px, 1.15fr) minmax(280px, 0.85fr); gap: 16px; }
.form-pane, .data-pane { min-width: 0; }
.actions { margin-top: 4px; }
.check-line { display: flex; align-items: center; gap: 6px; margin-top: 6px; font-size: 12px; }
.data-line { display: flex; align-items: baseline; gap: 8px; font-size: 13px; margin-bottom: 6px; }
.data-line strong { font-size: 16px; }
.progress { margin: 8px 0; }
@media (max-width: 900px) { .grid { grid-template-columns: 1fr; } }
:global(.light-mode) .muted, :global(.light-mode) .hint { color: #555; }
</style>
