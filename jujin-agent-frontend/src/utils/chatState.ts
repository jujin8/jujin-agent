/**
 * 对话页的数据形状与纯状态变换 —— 从 ChatView.vue 抽出的类型与归一逻辑。
 *
 * 为什么单独成文件：这些形状（消息、审批、问题、进度）同时被视图、组件与
 * 事件流共用；放在组件里改一处要翻整页，搬到这里之后 normalizeApproval /
 * upsertQuestion 这类"后端字段 → 视图字段"的映射可以单独测。
 */

import type {
  ApprovalBatch,
  ApprovalCall,
  Citation,
  Question,
  RewindInfo as ApiRewindInfo,
} from '../api/generated'

export type ChatCitation = Citation

/** 一次工具调用的过程记录（live 时间线与轮次结束快照共用）。 */
export interface ToolStep {
  name: string
  status: 'running' | 'ok' | 'failed'
  startedAt: number
  elapsedMs?: number
  error?: string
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
  /** 当前 assistant 是否正在流式输出（用于闪烁光标；收到最终 message 后置 false）。 */
  streaming?: boolean
  /** 轮次结束时从 live 进度快照下来的工具执行过程（结束后仍可展开查看）。 */
  tools?: ToolStep[]
}

/** 回退提示只需要展示字段；cutSeq 等审计字段留在 API 类型里。 */
export type RewindInfo = Pick<ApiRewindInfo,
  'throughTurnId' | 'hiddenTurns' | 'hiddenMessageCount'> & { at?: string }

/** 问题卡：状态收敛为三种视图状态，时间/会话字段允许缺失。 */
export type PendingQuestion = Omit<Question, 'status' | 'sessionId' | 'createdAt'> & {
  sessionId?: string
  status: 'pending' | 'answered' | 'withdrawn'
  createdAt?: number
}

export type PendingApprovalCall = ApprovalCall

/** 审批卡：decisions 在视图里按 callId 收窄成布尔值。 */
export type PendingApproval = Omit<ApprovalBatch,
  | 'sessionId' | 'assistantText' | 'decisions' | 'status'
  | 'createdAt' | 'expiresAt' | 'allDecided'> & {
  sessionId?: string
  assistantText?: string
  decisions?: Record<string, boolean>
  status?: string
  createdAt?: number
  expiresAt?: number
  allDecided?: boolean
}

export interface DiagProgress {
  active: boolean
  code: string
  turnId: string
  /** 本轮开始时间（毫秒时间戳）；0 = 未开始（进度条据此显示已等待秒数）。 */
  startedAt: number
  percent: number
  status: string
  analysts: { name: string; label: string; status: string }[]
  tools: ToolStep[]
}

/** 空闲进度快照 —— 每次开始新一轮都从这里重建，避免上一轮的节点残留。 */
export function emptyProgress(): DiagProgress {
  return {
    active: false,
    code: '',
    turnId: '',
    startedAt: 0,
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
export function normalizeApproval(data: unknown): PendingApproval | null {
  const raw = asRecord(data)
  if (!raw?.approvalId) return null
  return {
    approvalId: String(raw.approvalId),
    assistantText: typeof raw.assistantText === 'string' ? raw.assistantText : '',
    calls: Array.isArray(raw.calls) ? raw.calls as ApprovalCall[] : [],
    decisions: (asRecord(raw.decisions) ?? {}) as Record<string, boolean>,
    status: typeof raw.status === 'string' ? raw.status : undefined,
  }
}

/** 问题事件 → 视图形状。 */
export function normalizeQuestion(data: unknown): PendingQuestion | null {
  const raw = asRecord(data)
  if (!raw?.questionId) return null
  return {
    questionId: String(raw.questionId),
    sessionId: typeof raw.sessionId === 'string' ? raw.sessionId : undefined,
    text: String(raw.text || ''),
    options: Array.isArray(raw.options) ? raw.options.map(String) : [],
    status: raw.status === 'answered' ? 'answered'
      : raw.status === 'withdrawn' ? 'withdrawn' : 'pending',
    answer: typeof raw.answer === 'string' ? raw.answer : '',
    createdAt: typeof raw.createdAt === 'number' ? raw.createdAt : undefined,
  }
}

/** 按 questionId 合并（同 id 覆盖字段，新 id 追加）。返回新数组，便于测试与响应式更新。 */
export function upsertQuestion(list: PendingQuestion[], data: unknown): PendingQuestion[] {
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
export function normalizeHistoryMessages(raw: unknown): ChatMsg[] {
  if (!Array.isArray(raw)) return []
  return raw.map((item) => {
    const m = asRecord(item) ?? {}
    return {
      role: m.role === 'user' ? 'user' : 'assistant',
      content: typeof m.content === 'string' ? m.content : '',
      timestamp: typeof m.at === 'string' ? Date.parse(m.at) || Date.now() : Date.now(),
      turnId: typeof m.turnId === 'string' ? m.turnId : undefined,
      citations: Array.isArray(m.citations) ? m.citations as ChatCitation[] : [],
      stop: typeof m.stop === 'string' ? m.stop : undefined,
      kind: typeof m.kind === 'string' ? m.kind : undefined,
      usable: typeof m.usable === 'boolean' ? m.usable : undefined,
    }
  })
}

function asRecord(value: unknown): Record<string, unknown> | null {
  return value !== null && typeof value === 'object'
    ? value as Record<string, unknown>
    : null
}
