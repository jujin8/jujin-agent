import { defineStore } from 'pinia'
import { ref } from 'vue'
import { api, apiUrl, getApiHost } from '../api/client'
import type { DiagnosisHistory, DiagnosisHistoryRow, DiagnosisView } from '../api/generated'

type Market = 'CN' | 'US' | 'HK'


/** 流式 result 只带展示所需字段；完整报告类型仍以 DiagnosisView 为准。 */
type DiagnosisResult = Pick<DiagnosisView,
  | 'ticker' | 'tickerName' | 'date' | 'decision' | 'confidence'
  | 'calibratedConfidence' | 'calibrationApplied' | 'position' | 'reasoning'
  | 'analystReports' | 'debateSummary' | 'investmentPlan' | 'tradingPlan'
  | 'riskDebateSummary'> & { rawConfidence: number }

interface DiagnosisError {
  error: string
  help: string
}

let activeDiagStream: { close(): void } | null = null
let activeDiagFinish: (() => void) | null = null

/** 流式分区的固定顺序（与 DAG 先后一致；未列出的排在最后）。 */
const STREAM_ORDER: Record<string, number> = {
  研报综合: 1,
  投资计划: 2,
  交易方案: 3,
  最终决策: 4,
}

export const useDiagnosisStore = defineStore('diagnosis', () => {
  const diagnosis = ref<DiagnosisResult | DiagnosisError | null>(null)
  const diagLoading = ref(false)
  const diagProgress = ref(0)
  const diagLabel = ref('')
  /**
   * 流式正文**分区**：每个节点一栏，各自累积、同时可见。
   *
   * <p>为什么不是"只有一个当前节点"：四个节点的正文是**依次**生成的，但它们讲的是同一只股票
   * 的不同侧面（经理论点 → 执行计划 → 交易方案 → 最终理由）。用户往下看时才对照得起来；
   * 换节点就清空，等于逼他记住上一栏写了什么。
   */
  const diagStreams = ref<{ label: string; text: string }[]>([])
  /** 最近一次有增量的分区（光标画在它上面）。 */
  const diagStreamActive = ref('')
  const diagStages = ref<
    { label: string; status: string; progress: number; sentiment?: string; summary?: string }[]
  >([])
  const diagHistory = ref<DiagnosisHistoryRow[]>([])

  function mapResult(evt: any): DiagnosisResult {
    let analystReports = []
    try { analystReports = JSON.parse(evt.analystReportsJson || '[]') } catch (_) {}
    const rawConfidence = parseFloat(evt.confidence) || 0
    const calibratedConfidence = evt.calibratedConfidence != null
      ? (parseFloat(evt.calibratedConfidence) || rawConfidence)
      : rawConfidence
    return {
      ticker: evt.ticker,
      tickerName: evt.tickerName,
      date: evt.date,
      decision: evt.decision,
      confidence: calibratedConfidence,
      rawConfidence,
      calibratedConfidence,
      calibrationApplied: evt.calibrationApplied === true || evt.calibrationApplied === 'true',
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
    const finish = activeDiagFinish
    activeDiagFinish = null
    try { activeDiagStream?.close() } catch (_) { /* ignore */ }
    activeDiagStream = null
    // EventSource.close() 不会触发 error/onmessage；必须显式收口在途 Promise，
    // 否则取消后 runDiagnosis 永远 pending、诊断锁无法释放。
    if (finish) finish()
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
    diagStreams.value = []
    diagStreamActive.value = ''
    try {
      // apiUrl 负责把 /api 映射到当前宿主（cloud 为 /bff/v1），不能写死 /api。
      let streamPath: string
      if (activeMarket === 'US') streamPath = `/api/us/analysis/${code}/stream`
      else if (activeMarket === 'HK') streamPath = `/api/hk/analysis/${code}/stream`
      else streamPath = `/api/analysis/${code}/stream`
      let sep = '?'
      if (mode && mode !== 'full') { streamPath += sep + `mode=${mode}`; sep = '&' }
      if (investStyle && investStyle !== 'value') streamPath += sep + `investStyle=${investStyle}`
      lastStyle.value = investStyle || 'value'
      const streamUrl = apiUrl(streamPath)
      const bearer = getApiHost()?.sse.auth === 'bearer'
      await new Promise<void>((resolve) => {
        let received = false
        let lastError = ''
        let settled = false
        const finish = () => {
          if (settled) return
          settled = true
          try { activeDiagStream?.close() } catch (_) { /* ignore */ }
          activeDiagStream = null
          if (activeDiagFinish === finish) activeDiagFinish = null
          resolve()
        }
        activeDiagFinish = finish
        const failIfNeeded = () => {
          if (!received) {
            diagnosis.value = lastError
              ? { error: `诊断失败 — ${lastError}`, help: '关键节点执行失败，请重试诊股' }
              : { error: 'SSE 连接中断', help: '请重试诊股' }
          }
        }
        const handleData = (raw: string) => {
          if (settled) return
          try {
            const evt = JSON.parse(raw)
            // 流式增量：不是节点状态，不能进 stage 列表（否则会用空 summary 覆盖已有阶段）
            if (evt.status === 'delta') {
              const label = evt.label || '模型'
              const chunk = evt.message || ''
              let slot = diagStreams.value.find((s) => s.label === label)
              if (!slot) {
                slot = { label, text: '' }
                diagStreams.value.push(slot)
                // 固定顺序：与 DAG 里的先后一致，不受到达顺序影响
                diagStreams.value.sort(
                  (a, b) => (STREAM_ORDER[a.label] || 99) - (STREAM_ORDER[b.label] || 99),
                )
              }
              // 只留尾部：一栏几千字全留在 DOM 里没意义
              slot.text = (slot.text + chunk).slice(-800)
              diagStreamActive.value = label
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
              finish()
            }
          } catch (_) { /* ignore parse errors on non-result events */ }
        }

        if (bearer) {
          // Cloud 的 SSE 需要 Authorization: Bearer；EventSource 不能自定义头，
          // 改用 api.stream() 的 fetch + ReadableStream（401 刷新与普通请求一致）。
          const controller = new AbortController()
          activeDiagStream = { close: () => controller.abort() }
          void (async () => {
            try {
              const response = await api.stream(streamPath, { signal: controller.signal })
              const reader = response.body?.getReader()
              if (!reader) throw new Error('SSE 响应没有 body')
              const decoder = new TextDecoder()
              let buffer = ''
              const dispatchFrame = (frame: string) => {
                let event = 'message'
                const data: string[] = []
                for (const line of frame.split(/\r\n|\r|\n/)) {
                  if (line.startsWith('event:')) event = line.slice(6).trim()
                  else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''))
                }
                if (data.length && (event === 'message' || event === 'agent')) {
                  handleData(data.join('\n'))
                }
              }
              while (!settled && !controller.signal.aborted) {
                const { value, done } = await reader.read()
                if (done) break
                buffer += decoder.decode(value, { stream: true })
                let match = /(?:\r\n|\r|\n){2}/.exec(buffer)
                while (match && !settled) {
                  const frame = buffer.slice(0, match.index)
                  buffer = buffer.slice(match.index + match[0].length)
                  dispatchFrame(frame)
                  match = /(?:\r\n|\r|\n){2}/.exec(buffer)
                }
              }
              if (!settled && !controller.signal.aborted) {
                if (buffer.length > 0) {
                  buffer += decoder.decode()
                  if (buffer.length > 0) dispatchFrame(buffer)
                }
                if (!settled) { failIfNeeded(); finish() }
              } else {
                finish()
              }
            } catch (_) {
              if (!controller.signal.aborted) failIfNeeded()
              finish()
            }
          })()
          return
        }

        const es = new EventSource(streamUrl)
        activeDiagStream = es
        es.onmessage = (e) => handleData(e.data)
        es.onerror = () => {
          failIfNeeded()
          finish()
        }
      })
    } catch (_) {
    } finally {
      activeDiagStream = null
      activeDiagFinish = null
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

  let historySeq = 0
  async function fetchDiagHistory(code: string) {
    const seq = ++historySeq
    try {
      const style = lastStyle.value ? `&style=${lastStyle.value}` : ''
      const body = await api.get<DiagnosisHistory | DiagnosisHistoryRow[]>(
        `/api/analysis/${code}/history?limit=15${style}`)
      if (seq !== historySeq) return
      // 后端返回 {code, style, total, history: [...]} — 取 history 数组（旧契约错位修复）
      diagHistory.value = Array.isArray(body) ? body : (body?.history ?? [])
    } catch {
      if (seq === historySeq) diagHistory.value = []
    }
  }

  return {
    diagnosis,
    diagStreams,
    diagStreamActive,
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
