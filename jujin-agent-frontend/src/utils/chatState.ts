/**
 * 对话页的数据形状与纯状态变换 —— 从 ChatView.vue 抽出的类型与归一逻辑。
 *
 * 为什么单独成文件：这些形状（消息、审批、问题、进度）同时被视图、组件与
 * 事件流共用；放在组件里改一处要翻整页，搬到这里之后 normalizeApproval /
 * upsertQuestion 这类"后端字段 → 视图字段"的映射可以单独测。
 */

export interface ChatCitation {
  id?: string
  url: string
  title?: string
  siteName?: string
  publishedAt?: string
  summary?: string
  startIndex?: number
  endIndex?: number
}

export interface ChatMsg {
  role: 'user' | 'assistant'
  content: string
  timestamp: number
  /** 本轮归属；历史与同步响应都从后端带回，用于分组/去重。 */
  turnId?: string
  type?: 'text' | 'recommendations'
  recommendations?: { code: string; name: string; score: number; reason: string }[]
  citations?: ChatCitation[]
  incomplete?: boolean
  stop?: string
  kind?: string
  usable?: boolean
}

export interface RewindInfo {
  throughTurnId: string
  hiddenTurns: number
  hiddenMessageCount: number
  at?: string
}

export interface PendingQuestion {
  questionId: string
  sessionId?: string
  text: string
  options: string[]
  status: 'pending' | 'answered' | 'withdrawn'
  answer?: string
  createdAt?: number
}

export interface PendingApprovalCall {
  callId: string
  tool: string
  args: Record<string, unknown>
  decision: string
}

export interface PendingApproval {
  approvalId: string
  assistantText?: string
  calls: PendingApprovalCall[]
  decisions?: Record<string, boolean>
  status?: string
}

export interface DiagProgress {
  active: boolean
  code: string
  turnId: string
  percent: number
  status: string
  analysts: { name: string; label: string; status: string }[]
  tools: { name: string; status: string }[]
}

/** 空闲进度快照 —— 每次开始新一轮都从这里重建，避免上一轮的节点残留。 */
export function emptyProgress(): DiagProgress {
  return {
    active: false,
    code: '',
    turnId: '',
    percent: 0,
    status: '',
    analysts: [],
    tools: [],
  }
}

/**
 * 审批事件 / 待审批接口 → 视图形状。
 *
 * @returns null = 这条数据不构成审批（缺 approvalId），调用方应保持现状
 */
export function normalizeApproval(data: any): PendingApproval | null {
  if (!data?.approvalId) return null
  return {
    approvalId: String(data.approvalId),
    assistantText: data.assistantText || '',
    calls: Array.isArray(data.calls) ? data.calls : [],
    decisions: data.decisions && typeof data.decisions === 'object' ? data.decisions : {},
    status: data.status,
  }
}

/** 问题事件 → 视图形状。 */
export function normalizeQuestion(data: any): PendingQuestion | null {
  if (!data?.questionId) return null
  return {
    questionId: String(data.questionId),
    sessionId: data.sessionId,
    text: String(data.text || ''),
    options: Array.isArray(data.options) ? data.options.map(String) : [],
    status: data.status === 'answered' ? 'answered'
      : data.status === 'withdrawn' ? 'withdrawn' : 'pending',
    answer: data.answer || '',
    createdAt: data.createdAt,
  }
}

/** 按 questionId 合并（同 id 覆盖字段，新 id 追加）。返回新数组，便于测试与响应式更新。 */
export function upsertQuestion(list: PendingQuestion[], data: any): PendingQuestion[] {
  const q = normalizeQuestion(data)
  if (!q) return list
  const i = list.findIndex(x => x.questionId === q.questionId)
  if (i < 0) return [...list, q]
  return list.map((x, k) => (k === i ? { ...x, ...q } : x))
}

/**
 * 历史接口的消息 → 视图消息。
 *
 * 时间缺失时用 Date.now() 兜底：历史里个别老消息没有 at，
 * 丢掉它们比显示一个可疑时间是更糟的选择。
 */
export function normalizeHistoryMessages(raw: any): ChatMsg[] {
  if (!Array.isArray(raw)) return []
  return raw.map((m: any) => ({
    role: m.role === 'user' ? 'user' : 'assistant',
    content: m.content || '',
    timestamp: Date.parse(m.at) || Date.now(),
    turnId: m.turnId || undefined,
    citations: Array.isArray(m.citations) ? m.citations : [],
    stop: m.stop,
    kind: m.kind,
    usable: m.usable,
  }))
}
