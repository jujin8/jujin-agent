import { onUnmounted, reactive } from 'vue'
import { emptyProgress, type DiagProgress, type ToolStep } from '../utils/chatState'
import { api, getApiHost } from '../api/client'
import { sessionEventsUrl } from '../api/host'

/**
 * 会话事件流（/api/sessions/{id}/events）—— 从 ChatView 抽出的订阅与归约。
 *
 * 为什么单独成 composable：这条流不只服务进度条，还承载审批、问题、上下文重建
 * 三类"必须看见"的状态；订阅生命周期（先订阅后提交、离开页面关流、断流解锁输入）
 * 集中在这里，视图只处理"收到之后改哪块 UI"。
 *
 * 归约规则保持原样（不是重写）：
 * - 迟到的旧轮事件不能改写新一轮进度，除非它是新轮的 RUNNING；
 * - resync 表示服务端认为客户端落后，按其 resumeAfter 重订阅；
 * - 断流必须解锁输入，不能让页面永久卡住。
 */
export interface SessionStreamHandlers {
  onApproval(data: any): void
  onApprovalDecided(data: any): void
  onApprovalClosed(): void
  onQuestion(data: any): void
  onQuestionAnswered(data: any): void
  onQuestionWithdrawn(data: any): void
  // ── 本轮正文/生命周期（可选：老调用方不关心也能不传） ──
  onTurnStarted?(data: any): void
  onDelta?(data: any): void
  /** 本轮先前流出的正文作废（缺证据补工具后重写），调用方应清空当前气泡正文。 */
  onRetract?(data: any): void
  onMessage?(data: any): void
  onFinished?(data: any): void
  onTurnState?(data: any): void
  onStreamError?(): void
}

export function useSessionStream(handlers: SessionStreamHandlers) {
  const progress = reactive<DiagProgress>(emptyProgress())

  let source: { close(): void } | null = null
  let abortController: AbortController | null = null
  let lastSeq = 0
  let retryUsed = false
  let retryTimer: ReturnType<typeof setTimeout> | null = null
  let stopped = false

  function closeStream() {
    if (abortController) {
      abortController.abort()
      abortController = null
    }
    if (source) {
      source.close()
      source = null
    }
  }

  function stop() {
    stopped = true
    retryUsed = true // 关流后不再安排重连（start 会重新置 false）
    if (retryTimer !== null) {
      clearTimeout(retryTimer)
      retryTimer = null
    }
    closeStream()
  }

  /** 会话切换 / 清空后调用：下一次订阅从头读。 */
  function resetSeq() {
    lastSeq = 0
  }

  /**
   * 订阅会话事件流。
   *
   * @param afterSeq 从该 seq 之后开始读（默认 0 = 回放全部历史）。
   *                 发起新一轮时必须传“当前最新 seq”，否则历史 message/model_delta/
   *                 turn_state 会被当成本轮事件，造成串轮与提前收口。
   */
  function start(sessionId: string, afterSeq = 0) {
    stop()
    Object.assign(progress, emptyProgress())
    lastSeq = Math.max(0, Number.isFinite(afterSeq) ? afterSeq : 0)
    progress.active = true
    progress.startedAt = Date.now()
    progress.status = '思考中…'
    retryUsed = false
    stopped = false
    open(sessionId)
  }

  /**
   * 先订阅再 POST 时，首次会话的事件文件可能还没创建，EventSource 会 400。
   * POST 完成后文件已存在，所以只做一次有界重连；仍失败才显示可读错误。
   */
  function open(sessionId: string) {
    const profile = getApiHost()
    const path = profile
      ? sessionEventsUrl(profile, sessionId, lastSeq)
      : `/api/sessions/${encodeURIComponent(sessionId)}/events?after=${lastSeq}`
    if (profile?.sse.auth === 'bearer') {
      void openFetchStream(path, sessionId)
      return
    }
    openEventSource(path, sessionId)
  }

  function applyAgentFrame(raw: string) {
    try {
      const env = JSON.parse(raw)
      if (!env || typeof env !== 'object' || typeof env.type !== 'string') return
      const seq = typeof env.seq === 'number' && Number.isSafeInteger(env.seq) && env.seq >= 0
        ? env.seq : null
      apply(env)
      // Advance the replay cursor only after the consumer accepted the event. If a handler
      // throws, reconnect must be able to replay this sequence instead of silently skipping it.
      if (seq !== null) lastSeq = Math.max(lastSeq, seq)
      // Only a successfully parsed and applied protocol frame proves the stream recovered.
      // Malformed payloads must not reset the one-retry budget.
      retryUsed = false
    } catch (_) { /* 单帧解析失败跳过，不断流 */ }
  }

  function openEventSource(path: string, sessionId: string) {
    const es = new EventSource(path)
    source = es

    const isCurrent = () => source === es && !stopped
    const onAgentEvent = (e: MessageEvent) => {
      // close() cannot retract an event callback already queued by the browser.
      // Ignore callbacks from a previous session/connection after source replacement.
      if (!isCurrent()) return
      applyAgentFrame(e.data)
    }
    // 后端 SSE 使用 `event: agent`；EventSource.onmessage 只收默认 message 事件，
    // 必须显式监听命名事件，否则实时正文/工具进度一条都到不了。
    es.addEventListener('agent', onAgentEvent)
    es.onmessage = onAgentEvent

    es.onerror = () => {
      if (!isCurrent() || !progress.active) return
      closeStream()
      retryOrFail(sessionId)
    }
  }

  async function openFetchStream(path: string, sessionId: string) {
    const controller = new AbortController()
    const localSource = { close: () => controller.abort() }
    abortController = controller
    source = localSource
    // 身份校验必须绑定本次连接：start() 重置 stopped/active 后，旧连接的迟到回调
    // 不能把旧会话帧写进新会话，更不能 retryOrFail 去关掉/重连新会话。
    const isCurrent = () => source === localSource && !stopped && !controller.signal.aborted
    try {
      const response = await api.stream(path, { signal: controller.signal })
      if (!isCurrent()) return
      const reader = response.body?.getReader()
      if (!reader) throw new Error('SSE 响应没有 body')
      const decoder = new TextDecoder()
      let buffer = ''
      while (isCurrent() && progress.active) {
        const { value, done } = await reader.read()
        // A read may settle at the same time as a session switch aborts this controller.
        // Never apply a late frame from the previous session to the new session's state.
        if (!isCurrent() || !progress.active || done) break
        buffer += decoder.decode(value, { stream: true })
        // SSE permits LF, CRLF and CR line endings. A CRLF separator may also
        // be split across network chunks, so search the accumulated buffer each time.
        let separator = /(?:\r\n|\r|\n){2}/
        let match = separator.exec(buffer)
        while (match) {
          const frame = buffer.slice(0, match.index)
          buffer = buffer.slice(match.index + match[0].length)
          dispatchFrame(frame)
          match = separator.exec(buffer)
        }
      }
      if (!isCurrent() || !progress.active) return
      // A final SSE event is valid even when the server closes without a blank-line
      // terminator. Flush any buffered UTF-8 bytes before dispatching that last frame.
      if (buffer.length > 0) {
        buffer += decoder.decode()
        if (buffer.length > 0) dispatchFrame(buffer)
      }
      if (isCurrent() && progress.active) retryOrFail(sessionId)
    } catch (e: any) {
      if (!isCurrent() || e?.name === 'AbortError') return
      retryOrFail(sessionId)
    }
  }

  function dispatchFrame(frame: string) {
    let event = 'message'
    const data: string[] = []
    for (const line of frame.split(/\r\n|\r|\n/)) {
      if (line.startsWith('event:')) event = line.slice(6).trim()
      else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''))
    }
    if (data.length && (event === 'agent' || event === 'message')) {
      applyAgentFrame(data.join('\n'))
    }
  }

  function retryOrFail(sessionId: string) {
    if (stopped || !progress.active) return
    closeStream()
    if (!retryUsed) {
      retryUsed = true
      retryTimer = setTimeout(() => {
        retryTimer = null
        if (!stopped && progress.active) open(sessionId)
      }, 400)
      return
    }
    // 后端没起来 / 断流：解锁输入并说清，而不是让页面永久卡住。
    progress.active = false
    progress.status = '⚠️ 事件流中断（后端可能未启动）'
    handlers.onStreamError?.()
  }

  function apply(env: any) {
    const eventTurn = env.data && typeof env.data.turnId === 'string' ? env.data.turnId : ''
    // turnId 分组：迟到的旧轮事件不能改写新一轮的进度/工具列表。
    if (eventTurn && progress.turnId && eventTurn !== progress.turnId) {
      if (!(env.type === 'turn_state' && env.data?.state === 'RUNNING')) return
      progress.tools = []
      progress.analysts = []
    }
    if (eventTurn) progress.turnId = eventTurn

    switch (env.type) {
      case 'diagnosis_node': {
        // 诊断节点进度：progress 是 0–100，label 是节点名
        const d = env.data || {}
        if (typeof d.progress === 'number') progress.percent = d.progress
        progress.status = d.label || d.node || '诊断中…'
        if (d.node) {
          const i = progress.analysts.findIndex((a: any) => a.name === d.node)
          const st = d.status === 'done' ? 'done' : d.status === 'start' ? 'running' : 'pending'
          if (i >= 0) progress.analysts[i].status = st
          else progress.analysts.push({ name: d.node, label: d.label || d.node, status: st })
        }
        break
      }
      case 'turn_started': {
        const d = env.data || {}
        progress.status = '已开始处理…'
        handlers.onTurnStarted?.(d)
        break
      }
      case 'turn_state': {
        const d = env.data || {}
        const st = d.state
        if (st === 'RUNNING') {
          progress.status = '运行中…'
          // 重连/历史回放后进度条也要恢复：RUNNING 是“这一轮正在跑”的唯一凭据。
          progress.active = true
          if (!(progress.startedAt > 0)) progress.startedAt = Date.now()
        } else if (st === 'AWAITING_USER') {
          progress.status = '等待你的答复'
          progress.active = false
        } else if (st === 'IDLE') {
          progress.percent = 100
          progress.status = '完成'
          progress.active = false
        } else if (st === 'INTERRUPTED') {
          progress.status = '已中断'
          progress.active = false
        } else if (st === 'FAILED') {
          progress.status = '执行失败'
          progress.active = false
        }
        handlers.onTurnState?.(d)
        break
      }
      case 'model_responded': {
        const d = env.data || {}
        if (d.hasText === true) progress.status = '整理答案…'
        else if (Number(d.toolCalls) > 0) progress.status = '准备调用工具…'
        else progress.status = '模型返回中…'
        break
      }
      case 'answer_retracted': {
        // 已流出的正文不该留在界面上：清空后继续接收重写后的 delta。
        progress.status = '补取证据后重写答案…'
        handlers.onRetract?.(env.data || {})
        break
      }
      case 'model_delta': {
        const d = env.data || {}
        if (typeof d.text === 'string' && d.text.length > 0) {
          progress.status = '正在回答…'
          handlers.onDelta?.(d)
        }
        break
      }
      case 'tool_started': {
        const d = env.data || {}
        if (d.tool) {
          progress.tools.push({
            name: String(d.tool),
            status: 'running',
            startedAt: Date.now(),
          })
          progress.status = `正在执行 ${d.tool}…`
        }
        break
      }
      case 'tool_finished': {
        const d = env.data || {}
        if (d.tool) {
          // 同名工具可能连续调用多次：更新“最近一条 running”，找不到就补一条已完成记录
          // （重连/回放丢失 tool_started 时也不能丢这次调用）。
          let tool: ToolStep | null = null
          for (let i = progress.tools.length - 1; i >= 0; i--) {
            const t = progress.tools[i]
            if (t.name === d.tool && t.status === 'running') { tool = t; break }
          }
          if (!tool) {
            tool = { name: String(d.tool), status: 'running', startedAt: Date.now() }
            progress.tools.push(tool)
          }
          tool.status = d.ok === true ? 'ok' : 'failed'
          const elapsed = Number(d.elapsedMs)
          if (Number.isFinite(elapsed) && elapsed >= 0) tool.elapsedMs = elapsed
          if (typeof d.error === 'string' && d.error.trim()) tool.error = d.error
          progress.status = d.ok === true
            ? `已完成 ${d.tool}，继续思考…`
            : `${d.tool} 失败，模型正在处理…`
        }
        break
      }
      case 'message': {
        handlers.onMessage?.(env.data || {})
        break
      }
      case 'finished': {
        progress.status = '收尾中…'
        handlers.onFinished?.(env.data || {})
        break
      }
      case 'approval_requested':
        handlers.onApproval(env.data || {})
        break
      case 'approval_decided':
        handlers.onApprovalDecided(env.data || {})
        break
      case 'approval_resumed':
      case 'approval_expired':
        handlers.onApprovalClosed()
        break
      case 'question_requested':
        handlers.onQuestion(env.data || {})
        break
      case 'question_answered':
        handlers.onQuestionAnswered(env.data || {})
        break
      case 'question_withdrawn':
        handlers.onQuestionWithdrawn(env.data || {})
        break
      case 'context_rebuild': {
        // 上下文恢复是可见状态：不能静默丢历史，也不能无限重试。
        const d = env.data || {}
        if (d.state === 'required') progress.status = '上下文待重建…'
        else if (d.state === 'rebuilding') {
          progress.status = `重建上下文（第 ${d.attempt || 1} 次）…`
        } else if (d.state === 'completed') progress.status = '上下文已重建'
        else if (d.state === 'failed') {
          progress.status = d.exhausted ? '上下文重建失败，请开新会话' : '上下文重建失败'
        }
        break
      }
      case 'resync':
        // 服务端说"你落后了，重连" —— 带自己的 seq 重订阅即可
        lastSeq = env.data?.resumeAfter ?? lastSeq
        break
      default:
        break // message / tool_* 本版不渲染（Web 会重做）
    }
  }

  // 离开页面即关流 — 否则 EventSource 持续向已卸载组件写入（泄漏 + 幽灵进度）
  onUnmounted(stop)

  return { progress, start, stop, resetSeq }
}
