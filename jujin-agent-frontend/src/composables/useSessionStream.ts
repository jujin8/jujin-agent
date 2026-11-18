import { onUnmounted, reactive } from 'vue'
import { emptyProgress, type DiagProgress } from '../utils/chatState'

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
}

export function useSessionStream(handlers: SessionStreamHandlers) {
  const progress = reactive<DiagProgress>(emptyProgress())

  let source: EventSource | null = null
  let lastSeq = 0

  function stop() {
    if (source) {
      source.close()
      source = null
    }
  }

  /** 会话切换 / 清空后调用：下一次订阅从头读。 */
  function resetSeq() {
    lastSeq = 0
  }

  function start(sessionId: string) {
    stop()
    Object.assign(progress, emptyProgress())
    progress.active = true
    progress.status = '思考中…'

    const es = new EventSource(
      `/api/sessions/${encodeURIComponent(sessionId)}/events?after=${lastSeq}`)
    source = es

    es.onmessage = (e) => {
      try {
        const env = JSON.parse(e.data)
        if (typeof env.seq === 'number') lastSeq = Math.max(lastSeq, env.seq)
        apply(env)
      } catch (_) { /* 单帧解析失败跳过，不断流 */ }
    }

    es.onerror = () => {
      // 后端没起来 / 断流：解锁输入并说清，而不是让页面永久卡住
      if (!progress.active) return
      progress.active = false
      progress.status = '⚠️ 事件流中断（后端可能未启动）'
      es.close()
      source = null
    }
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
      case 'turn_state': {
        const st = env.data?.state
        if (st === 'RUNNING') progress.status = '运行中…'
        else if (st === 'AWAITING_USER') {
          progress.status = '等待你的答复'
          progress.active = false
        } else if (st === 'IDLE') {
          progress.percent = 100
          progress.status = '完成'
          progress.active = false
        }
        break
      }
      case 'tool_started': {
        const d = env.data || {}
        if (d.tool && !progress.tools.some(t => t.name === d.tool)) {
          progress.tools.push({ name: String(d.tool), status: 'running' })
        }
        break
      }
      case 'tool_finished': {
        const d = env.data || {}
        const tool = progress.tools.find(t => t.name === d.tool)
        if (tool) tool.status = d.ok === true ? 'ok' : 'failed'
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
