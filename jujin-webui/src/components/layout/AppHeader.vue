<template>
  <NLayoutHeader bordered>
    <div class="hdr">
      <div class="hdr-l">
        <h2>jujin Agent</h2>
        <NTabs type="bar" :value="marketStore.activeMarket" @update:value="(v: any) => marketStore.switchMarket(v)"
          size="small" class="hdr-tabs">
          <NTab name="CN" :disabled="diagStore.diagLoading">A股</NTab>
          <NTab v-if="!auth.isCloud" name="US" :disabled="diagStore.diagLoading">美股</NTab>
          <NTab v-if="!auth.isCloud" name="HK" :disabled="diagStore.diagLoading">港股</NTab>
        </NTabs>
        <span class="hdr-health" v-if="healthTopics.length">
          <span v-for="t in healthTopics" :key="t.topic" class="health-dot"
            :class="{ ok: t.ok === true, warn: t.ok === null, fail: t.ok === false }"
            :title="topicLabel(t.topic) + (t.ok === true ? ' ✓' : t.ok === null ? ' ⚠ no data' : ' ✗ ' + (t.err||''))"></span>
        </span>
      </div>
      <NSpace align="center" :size="8">
        <NInput v-model:value="diagCode" :placeholder="diagPlaceholder" style="width:120px" size="small"
          :disabled="diagStore.diagLoading" @keyup.enter="goDiagnosis" />
        <NSelect v-model:value="diagMode" :options="diagModeOptions" size="tiny" style="width:72px" />
        <NSelect v-model:value="investStyle" :options="investStyleOptions" size="tiny" style="width:80px" />
        <NButton @click="goDiagnosis" :loading="diagStore.diagLoading" :disabled="diagStore.diagLoading" size="small" type="primary">
          诊股
        </NButton>
        <NButton v-if="diagStore.diagLoading" @click="diagStore.cancelDiagnosis()" size="small" type="warning" secondary>
          ✕ 取消
        </NButton>
        <NButton @click="uiStore.toggleTheme" size="small" secondary :title="uiStore.isLight ? '切暗色' : '切日间'">
          {{ uiStore.isLight ? '☀' : '☾' }}
        </NButton>
        <template v-if="auth.isCloud">
          <span class="cloud-user">{{ auth.user?.username || '云账户' }}</span>
          <NButton @click="logout" size="small" secondary>退出</NButton>
        </template>
        <router-link to="/chat">
          <NButton size="small" secondary>对话</NButton>
        </router-link>
        <router-link to="/reports" v-if="auth.can('reports')">
          <NButton size="small" secondary>报告</NButton>
        </router-link>
        <router-link to="/reports/saved" v-if="auth.can('reports')">
          <NButton size="small" secondary>已存</NButton>
        </router-link>
        <router-link to="/content-index" v-if="auth.can('content_index')">
          <NButton size="small" secondary>索引</NButton>
        </router-link>
        <router-link to="/agents">
          <NButton size="small" secondary>角色</NButton>
        </router-link>
        <router-link to="/data" v-if="auth.can('data_backfill')">
          <NButton size="small" secondary>数据</NButton>
        </router-link>
        <router-link to="/monitor" v-if="auth.can('metrics')">
          <NButton size="small" secondary>监控</NButton>
        </router-link>
        <router-link to="/settings" v-if="!auth.isCloud">
          <NButton size="small" secondary>设置</NButton>
        </router-link>
        <NButton @click="refresh" :loading="marketStore.loading" :disabled="diagStore.diagLoading" size="small">刷新</NButton>
        <NButton @click="collect" size="small" secondary :disabled="diagStore.diagLoading" v-if="!auth.isCloud && auth.can('data_backfill') && marketStore.activeMarket==='CN'">采集</NButton>
        <router-link to="/batch" v-if="auth.can('batch')">
          <NButton size="small" type="primary" secondary :disabled="diagStore.diagLoading" v-if="marketStore.activeMarket==='CN'">
            批量评分
          </NButton>
        </router-link>
        <router-link to="/backtest" v-if="auth.can('backtest')">
          <NButton size="small" secondary v-if="marketStore.activeMarket==='CN'">回测</NButton>
        </router-link>
        <div class="notif-stack" v-if="notifStore.notifications.length">
          <div v-for="(n,i) in notifStore.notifications.slice(0,3)" :key="i" class="notif-item"
            :class="{ 'notif-warn': n.type.includes('failed') || n.type.includes('alert'), 'notif-ok': n.type.includes('done') }">
            {{ n.message }}
          </div>
        </div>
      </NSpace>
    </div>
  </NLayoutHeader>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { NLayoutHeader, NTabs, NTab, NSpace, NInput, NSelect, NButton } from 'naive-ui'
import { useMarketStore } from '../../stores/market'
import { useDiagnosisStore } from '../../stores/diagnosis'
import { useNotificationStore } from '../../stores/notification'
import { useUiStore } from '../../stores/ui'
import { useSetupStore } from '../../stores/setup'
import { useAuthStore } from '../../stores/auth'
import { useRouter } from 'vue-router'
import { api } from '../../api/client'
import type { DataFeedInfo, SchedulerRunNow } from '../../api/generated'

const marketStore = useMarketStore()
const diagStore = useDiagnosisStore()
const notifStore = useNotificationStore()
const uiStore = useUiStore()
const setupStore = useSetupStore()
const auth = useAuthStore()
const router = useRouter()

const diagCode = ref(marketStore.selectedCode || '600519')
watch(() => marketStore.selectedCode, (v) => { if (v) diagCode.value = v })
const diagMode = ref(uiStore.defaultDiagMode) // 设置页的默认值此前无人读（M5）
// agent：PM 自己决定查哪个维度（DAG 的深/浅原样保留）
const diagModeOptions = [{label:'深',value:'full'},{label:'浅',value:'light'},{label:'Agent',value:'agent'}]
const investStyle = ref(uiStore.defaultInvestStyle)
const investStyleOptions = [
  {label:'价投',value:'value'},{label:'趋势',value:'momentum'},
  {label:'成长',value:'garp'},{label:'量化',value:'quant'}
]

const healthTopics = ref<{topic:string, ok:boolean | null, err?:string}[]>([])

const diagPlaceholder = computed(() =>
  marketStore.activeMarket === 'US' ? 'AAPL' : marketStore.activeMarket === 'HK' ? '00700' : '600519')

async function goDiagnosis() {
  if (!diagCode.value) return
  // 先看未门控的 setup 状态；/api/analysis/health 自己也在 LLM 白名单里，
  // 无 key 时它先返回 503，预检反而永远拿不到“未配置”。
  if (!setupStore.loaded) await setupStore.load()
  if (setupStore.status) {
    if (!setupStore.configured) {
      diagStore.diagnosis = {
        error: '模型未连接',
        help: '请打开 /setup 完成模型设置；保存后立即生效，无需重启',
      }
      return
    }
  } else {
    // cloud/旧后端没有 setup 接口：保留旧的健康检查作为兜底。
    try {
      const health = await api.get<{ llm?: string }>('/api/analysis/health')
      if (health.llm !== 'configured') {
        diagStore.diagnosis = { error: 'LLM 未配置', help: '请检查模型配置后重试' }
        return
      }
    } catch (e) {
      // 联网失败也试,后端可能自愈
    }
  }
  diagStore.runDiagnosis(diagCode.value, marketStore.activeMarket, diagMode.value, investStyle.value)
}

async function fetchHealth() {
  try {
    const data = await api.get<DataFeedInfo>('/api/datafeed')
    healthTopics.value = Object.entries(data.topics || {})
      .filter(([k]) => k !== 'empty')
      .map(([k, v]) => {
        if (v.registered === false) return { topic: k, ok: false as const, err: 'no adapter' }
        if (v.error) return { topic: k, ok: false as const, err: v.error }
        if (v.available) return { topic: k, ok: true as const }
        return { topic: k, ok: null, err: 'no data' }
      })
  } catch (e: any) { /* ignore */ }
}

function topicLabel(t: string) {
  return ({ QUOTE: '行情', KLINE_DAILY: 'K线', KLINE_WEEKLY: '周K', KLINE_MONTHLY: '月K', NEWS: '新闻', FINANCIALS: '财务', SENTIMENT: '情绪', FUND_FLOW: '资金', SIGNALS: '信号', INDUSTRY: '行业' } as any)[t] || t
}

function refresh() { marketStore.fetchQuotes() }
async function collect() {
  // 采集是 local-only：cloud BFF 已把 scheduler 运维端点移出代理白名单，避免 404。
  if (auth.isCloud) return
  try {
    // 契约：started（已排队，带 runId/note）/ skipped（带 reason）/ 未知任务（HTTP 400，带 error）
    const data = await api.post<SchedulerRunNow>('/api/scheduler/collect/run')
    if (data.status === 'started') {
      const lines = ['采集已启动']
      if (data.runId) lines.push('runId: ' + data.runId)
      if (data.note) lines.push(data.note)
      lines.push('进度见 GET /api/scheduler/collect/status 或「数据」页')
      alert(lines.join('\n'))
    } else if (data.status === 'skipped') {
      alert('未启动采集: ' + (data.reason || '未知原因'))
    } else {
      alert('采集失败: ' + (data.error || '未知错误'))
    }
  } catch (e) {
    // 400 的 body 就是 RunNow（含 error），client 已把 error 提取成 ApiError.message
    alert('采集失败: ' + (e instanceof Error && e.message ? e.message : '未知错误'))
  }
}

async function logout() {
  await auth.logout()
  await router.replace('/login')
}

onMounted(() => { fetchHealth() })
</script>

<style scoped>
.cloud-user { font-size: 12px; color: #8ab4e0; max-width: 100px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
</style>
