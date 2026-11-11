import { defineStore } from 'pinia'
import { ref } from 'vue'

type Market = 'CN' | 'US' | 'HK'

const apiBase = '/api'

let activeDiagES: EventSource | null = null

export const useDiagnosisStore = defineStore('diagnosis', () => {
  const diagnosis = ref<any>(null)
  const diagLoading = ref(false)
  const diagProgress = ref(0)
  const diagLabel = ref('')
  /** 流式正文（某个节点正在写的字）。只在 SSE 端点、且模型支持流式时才会有内容。 */
  const diagStream = ref('')
  /** 这段字是谁在写（"研报综合"/"最终决策"）—— 换节点时清空重来，别把两个人的话拼在一起。 */
  const diagStreamLabel = ref('')
  const diagStages = ref<
    { label: string; status: string; progress: number; sentiment?: string; summary?: string }[]
  >([])
  const diagHistory = ref<any[]>([])

  function mapResult(evt: any) {
    let analystReports = []
    try { analystReports = JSON.parse(evt.analystReportsJson || '[]') } catch (_) {}
    return {
      ticker: evt.ticker,
      tickerName: evt.tickerName,
      date: evt.date,
      decision: evt.decision,
      confidence: parseFloat(evt.confidence) || 0,
      position: parseFloat(evt.position) || 0,
      reasoning: evt.reasoning,
      analystReports,
      debateSummary: evt.debateSummary,
      investmentPlan: evt.investmentPlan || '',
      tradingPlan: evt.tradingPlan || '',
      riskDebateSummary: evt.riskDebateSummary || '',
    }
  }

  function abortDiagnosis() {
    try { activeDiagES?.close() } catch (_) { /* ignore */ }
    activeDiagES = null
  }

  /** 最近一次诊断使用的策略风格 — history 查询按它过滤（后端按 style 分桶，
   *  不带参数的旧实现恒查 value 桶：换个风格跑完诊断，历史看着仍是旧风格）。 */
  const lastStyle = ref<string | null>(null)

  async function runDiagnosis(code: string, activeMarket: Market, mode?: string, investStyle?: string) {
    if (diagLoading.value) return
    abortDiagnosis()
    diagLoading.value = true
    diagProgress.value = 0
    diagLabel.value = '启动中...'
    diagStages.value = []
    diagStream.value = ''
    diagStreamLabel.value = ''
    try {
      let streamUrl: string
      if (activeMarket === 'US') streamUrl = `${apiBase}/us/analysis/${code}/stream`
      else if (activeMarket === 'HK') streamUrl = `${apiBase}/hk/analysis/${code}/stream`
      else streamUrl = `${apiBase}/analysis/${code}/stream`
      let sep = streamUrl.includes('?') ? '&' : '?'
      if (mode && mode !== 'full') { streamUrl += sep + `mode=${mode}`; sep = '&' }
      if (investStyle && investStyle !== 'value') streamUrl += sep + `investStyle=${investStyle}`
      lastStyle.value = investStyle || 'value'
      await new Promise<void>((resolve) => {
        const es = new EventSource(streamUrl)
        activeDiagES = es
        let received = false
        let lastError = ''
        es.onmessage = (e) => {
          try {
            const evt = JSON.parse(e.data)
            // 流式增量：不是节点状态，不能进 stage 列表（否则会用空 summary 覆盖已有阶段）
            if (evt.status === 'delta') {
              const label = evt.label || ''
              if (label && label !== diagStreamLabel.value) {
                diagStream.value = ''
                diagStreamLabel.value = label
              }
              diagStream.value += evt.message || ''
              // 只留尾部：一次诊断的正文可能几千字，全量留在 DOM 里没意义
              if (diagStream.value.length > 600) {
                diagStream.value = diagStream.value.slice(-600)
              }
              return
            }
            diagProgress.value = evt.progress || 0
            diagLabel.value = evt.label || ''
            if (evt.node && evt.status && evt.label) {
              const idx = diagStages.value.findIndex((s) => s.label === evt.label)
              const extra = evt.extra || {}
              const stage = {
                label: evt.label,
                status: evt.status,
                progress: evt.progress,
                sentiment: extra.sentiment || '',
                summary: extra.summary || '',
              }
              if (idx >= 0) {
                diagStages.value[idx] = stage
              } else if (evt.status === 'start') {
                diagStages.value.push(stage)
              }
            }
            // 关键节点（plan/trader/pm）失败时后端不再发假 result，直接断流——
            // 记录最后一个错误供 onerror 展示真实原因
            if (evt.status === 'error') {
              lastError = `${evt.label || evt.node}：${evt.message || '节点失败'}`
            }
            if (evt.status === 'result' && evt.extra) {
              received = true
              try {
                diagnosis.value = mapResult(evt.extra)
              } catch (err) {
                diagnosis.value = { error: '结果解析失败', help: String(err) }
              }
              es.close()
              resolve()
            }
          } catch (_) { /* ignore parse errors on non-result events */ }
        }
        es.onerror = async () => {
          if (!received) {
            diagnosis.value = lastError
              ? { error: `诊断失败 — ${lastError}`, help: '关键节点执行失败，请重试诊股' }
              : { error: 'SSE 连接中断', help: '请重试诊股' }
          }
          es.close()
          resolve()
        }
      })
    } catch (_) {
    } finally {
      activeDiagES = null
      diagLoading.value = false
      diagProgress.value = 0
      diagLabel.value = ''
    }
  }

  function cancelDiagnosis() {
    abortDiagnosis()
    if (diagLoading.value) {
      diagLoading.value = false
      diagProgress.value = 0
      diagLabel.value = ''
    }
  }

  async function fetchDiagHistory(code: string) {
    try {
      const style = lastStyle.value ? `&style=${lastStyle.value}` : ''
      const r = await fetch(`${apiBase}/analysis/${code}/history?limit=15${style}`)
      const body = await r.json()
      // 后端返回 {code, style, total, history: [...]} — 取 history 数组（旧契约错位修复）
      diagHistory.value = Array.isArray(body) ? body : (body?.history ?? [])
    } catch { diagHistory.value = [] }
  }

  return {
    diagnosis,
    diagStream,
    diagStreamLabel,
    diagLoading,
    diagProgress,
    diagLabel,
    diagStages,
    diagHistory,
    runDiagnosis,
    cancelDiagnosis,
    fetchDiagHistory,
  }
})
