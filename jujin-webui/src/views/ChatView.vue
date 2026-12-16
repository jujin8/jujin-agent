<template>
  <div class="chat-container">
    <!-- Header -->
    <div class="chat-header">
      <div class="header-left">
        <span class="chat-title">💬 AI 对话</span>
        <span class="session-id" v-if="sessionId">会话: {{ sessionId.substring(0, 8) }}</span>
      </div>
      <div class="header-right">
        <NButton text size="tiny" @click="openArchives" :disabled="thinking">📦 归档箱</NButton>
        <NButton text size="tiny" @click="clearHistory" :disabled="thinking || clearing">🗑️ 清空</NButton>
        <NButton text size="tiny" @click="exportChat" :disabled="!messages.length">💾 导出</NButton>
      </div>
    </div>

    <!-- Messages -->
    <div class="chat-messages" ref="msgContainer">
      <ChatMessageList
        :messages="messages"
        :rewind-info="rewindInfo"
        :thinking="thinking"
        :diag-active="stream.progress.active"
        :status="stream.progress.status"
        :rewind-busy="rewindBusy"
        @quick-send="quickSend"
        @rewind="rewindTo" />

      <!-- 独立用户问题：不阻塞当前轮，也不伪装成审批 -->
      <QuestionCards
        :questions="visibleQuestions"
        :busy="questionBusy"
        @answer="answerQuestion"
        @withdraw="withdrawQuestion" />

      <!-- HITL：按 tool call 审批，整批决策后 resume 原调用 -->
      <ApprovalCard
        :approval="pendingApproval"
        :busy="approvalBusy"
        @decide="decideApproval" />
    </div>

    <!-- 诊断进度条（独立于对话消息） -->
    <DiagProgressBar :progress="stream.progress" />
    <NAlert v-if="needSetup" type="warning" :show-icon="false" class="setup-alert">
      <span>模型还没有连接。打开设置向导，测试连接并保存后即可对话；已保存的账户配置立即生效。</span>
      <router-link to="/setup">
        <NButton size="tiny" type="primary" secondary style="margin-left:8px">去连接模型</NButton>
      </router-link>
    </NAlert>
    <NAlert v-else-if="stream.progress.status.startsWith('⚠️')" type="error" :show-icon="false" class="setup-alert">
      {{ stream.progress.status }}
    </NAlert>

    <SessionArchivesModal
      v-model:show="showArchives"
      :sessions="archivedSessions"
      :loading="archivedLoading"
      :restoring="archivedRestoring"
      @restore="restoreArchived"
      @delete="permanentlyDelete" />

    <!-- Input area -->
    <div class="chat-input-area">
      <div class="input-toolbar">
        <div class="toolbar-left">
          <NButton text size="tiny" @click="showExamples = !showExamples">💡 示例</NButton>
          <span class="char-count" :class="{ warn: inputText.length > 500 }">{{ inputText.length }}/500</span>
        </div>
        <div class="toolbar-right">
          <NButton v-if="busy" size="tiny" type="error" secondary
                   :loading="stopping" :disabled="stopping" @click="stopTurn">
            {{ stopping ? '停止中…' : '停止' }}
          </NButton>
          <NButton v-if="queuePaused" size="tiny" secondary @click="resumeQueue">
            继续
          </NButton>
        </div>
      </div>
      <div class="input-row">
        <NInput
          v-model:value="inputText"
          type="textarea"
          :autosize="{minRows:1,maxRows:4}"
          :placeholder="busy ? '运行中可输入补充（插话），下一轮模型调用前生效' : '输入消息... 支持股票名称/代码、画像引导、推荐请求'"
          @keydown.enter.exact.prevent="submitInput"
          :disabled="!!pendingApproval || stopping"
          :maxlength="500"
        />
        <NButton type="primary" @click="submitInput"
                 :loading="busy ? steering : thinking"
                 :disabled="!inputText.trim() || stopping || steering || !!pendingApproval"
                 size="small" class="send-btn">
          {{ busy ? (steering ? '插话中…' : '插话') : (thinking ? '发送中' : '发送') }}
        </NButton>
      </div>
      <div v-if="showExamples" class="example-prompts">
        <span class="example-label">示例:</span>
        <NTag v-for="ex in examplePrompts" :key="ex" size="small" @click="quickSend(ex)" style="cursor:pointer">{{ ex }}</NTag>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, nextTick, onMounted, onUnmounted } from 'vue'
import { NAlert, NInput, NButton, NTag, useMessage } from 'naive-ui'
import ChatMessageList from '../components/chat/ChatMessageList.vue'
import DiagProgressBar from '../components/chat/DiagProgressBar.vue'
import ApprovalCard from '../components/chat/ApprovalCard.vue'
import QuestionCards from '../components/chat/QuestionCards.vue'
import SessionArchivesModal, { type ArchivedSession } from '../components/chat/SessionArchivesModal.vue'
import { useSessionStream } from '../composables/useSessionStream'
import { api, ApiError } from '../api/client'
import { useSetupStore } from '../stores/setup'
import type {
  ApprovalDecision,
  ApprovalPending,
  ChatAccepted,
  ChatHistory,
  QuestionAnswer,
  QuestionList,
  QuestionWithdraw,
  RewindResult,
  SessionContinued,
  SessionInterrupted,
  SessionStatus,
  SessionSteered,
} from '../api/generated'
import { formatTime } from '../utils/chatFormat'
import { downloadBlob } from '../utils/download'
import {
  normalizeApproval,
  normalizeHistoryMessages,
  normalizeQuestion,
  upsertQuestion,
  type ChatCitation,
  type ChatMsg,
  type PendingApproval,
  type PendingApprovalCall,
  type PendingQuestion,
  type RewindInfo,
} from '../utils/chatState'

const messages = ref<ChatMsg[]>([])
/** push 后从数组取回响应式代理；直接把裸对象赋给 activeAssistant 会让流式更新不渲染。 */
function pushMessage(msg: ChatMsg): ChatMsg {
  messages.value.push(msg)
  return messages.value[messages.value.length - 1]
}
const pendingQuestions = ref<PendingQuestion[]>([])
const pendingApproval = ref<PendingApproval | null>(null)
const approvalBusy = reactive<Record<string, boolean>>({})
const questionBusy = reactive<Record<string, boolean>>({})
const visibleQuestions = computed(() =>
  pendingQuestions.value.filter(q => q.status !== 'withdrawn'))
const inputText = ref('')
const thinking = ref(false)
const clearing = ref(false)
const sessionId = ref(localStorage.getItem('chat_session') || '')
const msgContainer = ref<HTMLElement>()
const showExamples = ref(false)
const showArchives = ref(false)
const archivedLoading = ref(false)
const archivedRestoring = ref('')
const archivedSessions = ref<ArchivedSession[]>([])
const messageApi = useMessage()
const setupStore = useSetupStore()
const needSetup = ref(false)
const rewindBusy = ref(false)
const rewindInfo = ref<RewindInfo | null>(null)

// ── 当前轮（异步提交 + SSE 逐字正文）──
let activeAssistant: ChatMsg | null = null
let activeUser: ChatMsg | null = null
let finalMessageReceived = false
let turnFinalized = false
let settled = false
let settleTimer: ReturnType<typeof setTimeout> | null = null
const SETTLE_FALLBACK_MS = 1500
let viewAlive = true
let sending = false


const examplePrompts = [
  '茅台怎么样', '宁德时代怎么样', '招商银行怎么样',
  '帮我设置投资画像', '推荐股票', '推荐消费股'
]

/**
 * 会话事件流：审批/问题/进度都从这条流同步。
 * 视图只提供"收到之后改哪块 UI"，订阅与归约在 composable 里。
 */
const stream = useSessionStream({
  onApproval(data) {
    const a = normalizeApproval(data)
    if (a) pendingApproval.value = a
  },
  onApprovalDecided(data) {
    const a = pendingApproval.value
    if (a && a.approvalId === data.approvalId) {
      a.decisions = { ...(a.decisions || {}), [data.callId]: data.granted === true }
    }
  },
  onApprovalClosed() {
    pendingApproval.value = null
  },
  onQuestion(data) {
    pendingQuestions.value = upsertQuestion(pendingQuestions.value, data)
  },
  onQuestionAnswered(data) {
    const existing = pendingQuestions.value.find(x => x.questionId === data.questionId)
    if (existing) {
      existing.status = 'answered'
      existing.answer = data.answer || ''
    } else {
      loadPendingQuestions()
    }
  },
  onQuestionWithdrawn(data) {
    const existing = pendingQuestions.value.find(x => x.questionId === data.questionId)
    if (existing) existing.status = 'withdrawn'
  },
  onTurnStarted(data) {
    const turnId = typeof data?.turnId === 'string' ? data.turnId : ''
    if (!turnId) return
    if (activeUser) activeUser.turnId = turnId
    if (activeAssistant) activeAssistant.turnId = turnId
    diagProgress.turnId = turnId
  },
  onDelta(data) {
    if (!activeAssistant || finalMessageReceived) return
    const text = typeof data?.text === 'string' ? data.text : ''
    if (!text) return
    activeAssistant.content += text
    activeAssistant.streaming = true
    if (typeof data?.turnId === 'string') activeAssistant.turnId = data.turnId
    scheduleScroll()
  },
  onRetract() {
    // 缺证据重写：旧正文作废。清空气泡并允许后续 delta 继续流入
    // （finalMessageReceived 只对上一段正文有效，忘了重置就会把重写的内容全丢掉）。
    if (!activeAssistant) return
    activeAssistant.content = ''
    activeAssistant.streaming = true
    finalMessageReceived = false
  },
  onMessage(data) {
    const role = data?.role === 'user' ? 'user' : data?.role === 'assistant' ? 'assistant' : ''
    const turnId = typeof data?.turnId === 'string' ? data.turnId : undefined
    if (role === 'user') {
      // 本地已乐观插入用户消息，这里只补 turnId，不重复渲染。
      if (activeUser && turnId) activeUser.turnId = turnId
      return
    }
    if (role !== 'assistant') return
    let msg = activeAssistant
    if (!msg) {
      // 没有当前轮气泡时：只在最后一条 assistant 还是空壳时复用它，否则新开一条，
      // 避免把历史回答覆盖成本轮正文。
      const last = messages.value[messages.value.length - 1]
      if (last?.role === 'assistant' && !last.content.trim()) {
        msg = last
      } else {
        msg = pushMessage({ role: 'assistant', content: '', timestamp: Date.now() })
      }
      activeAssistant = msg
    }
    // 最终 message 是权威正文：覆盖流式拼接的内容（可能因断线/重连少帧）。
    msg.content = typeof data.text === 'string' ? data.text : msg.content
    msg.citations = Array.isArray(data.citations) ? data.citations as ChatCitation[] : []
    msg.stop = typeof data.stop === 'string' ? data.stop : undefined
    msg.kind = typeof data.kind === 'string' ? data.kind : undefined
    msg.usable = typeof data.usable === 'boolean' ? data.usable : undefined
    // 异步路径不再有 ChatReply.incomplete；用 message 的稳定分类还原同一提示。
    msg.incomplete = data.kind === 'INCOMPLETE'
    if (turnId) msg.turnId = turnId
    msg.streaming = false
    finalMessageReceived = true
    if (turnFinalized) completeSettle()
    else scrollDown(false)
  },
  onFinished() {
    // 只更新状态（归约器已写“收尾中…”）；收口要等最终 assistant message。
  },
  onTurnState(data) {
    const st = data?.state
    if (st === 'IDLE') beginSettle('完成')
    else if (st === 'AWAITING_USER') {
      beginSettle('等待你的操作')
      loadPendingApproval()
    } else if (st === 'INTERRUPTED') {
      beginSettle('已中断', typeof data?.error === 'string' && data.error ? data.error : '本轮已中断')
    } else if (st === 'FAILED') {
      beginSettle('执行失败', typeof data?.error === 'string' && data.error ? data.error : '本轮执行失败')
    }
  },
  onStreamError() {
    failSend('事件流中断（后端可能未启动），本轮未完成')
  },
})

const diagProgress = stream.progress

// ── 停止 / 插话 / 队列暂停 ──
const stopping = ref(false)
const steering = ref(false)
const queuePaused = ref(false)
const busy = computed(() => thinking.value || diagProgress.active)

async function loadHistory() {
  try {
    const data = await api.get<ChatHistory>('/api/chat/history')
    const sessions = Array.isArray(data.sessions) ? data.sessions : []
    const chosen = sessions.find((x) => x.sessionId === (sessionId.value || 'main'))
      || sessions.find((x) => x.sessionId === 'main') || sessions[0]
    if (!chosen) return
    sessionId.value = chosen.sessionId
    localStorage.setItem('chat_session', chosen.sessionId)
    rewindInfo.value = chosen.rewoundThroughTurnId ? {
      throughTurnId: String(chosen.rewoundThroughTurnId),
      hiddenTurns: Number(chosen.hiddenTurns || 0),
      hiddenMessageCount: Number(chosen.hiddenMessageCount || 0),
      at: chosen.rewoundAt,
    } : null
    messages.value = normalizeHistoryMessages(chosen.messages)
  } catch (e) {
    console.warn('读取对话历史失败', e)
  }
}

onMounted(async () => {
  await loadHistory()
  await loadPendingQuestions()
  await loadPendingApproval()
  await refreshQueueState()
  if (!messages.value.length) {
    messages.value.push({
      role: 'assistant',
      content: '你好！我是智能选股助手 🤖\n\n可以帮你：\n• 📊 诊断股票（输入名称或代码）\n• 👤 设置投资画像（说"设置画像"）\n• 🎯 推荐股票（说"推荐股票"）\n\n试试问我「茅台怎么样」',
      timestamp: Date.now()
    })
  }
})

onUnmounted(() => {
  viewAlive = false
  clearSettleTimer()
  stream.stop()
})

async function loadPendingApproval() {
  const sid = sessionId.value || 'main'
  try {
    const data = await api.get<ApprovalPending>(
      `/api/sessions/${encodeURIComponent(sid)}/approvals/pending`)
    // 服务端说没有待审批时必须清掉旧卡片；否则切会话后点旧 approvalId 会 404。
    pendingApproval.value = data.pending && data.approval
      ? normalizeApproval(data.approval) : null
  } catch (e) {
    console.warn('读取待审批失败', e)
  }
}

async function decideApproval(call: PendingApprovalCall, granted: boolean) {
  const approval = pendingApproval.value
  if (!approval || approvalBusy[call.callId]) return
  approvalBusy[call.callId] = true
  try {
    armContinuation()
    await startSessionProgress()
    if (!viewAlive) return
    const sid = sessionId.value || 'main'
    const data = await api.post<ApprovalDecision>(`/api/sessions/${encodeURIComponent(sid)}/approvals/`
      + `${encodeURIComponent(approval.approvalId)}/decide`,
      { callId: call.callId, granted, hitl: true })
    if (data.resumed) {
      pendingApproval.value = null
      const text = data.text ? String(data.text) : ''
      // 最终正文以 SSE message 为准：这里只在“当前 assistant 还没有任何正文”时兜底，
      // 避免同一次回答被写入两遍。
      if (text) {
        const msg = activeAssistant ?? lastAssistantMessage()
        if (!msg) {
          const created: ChatMsg = {
            role: 'assistant', content: text, timestamp: Date.now(),
            stop: data.stop, turnId: data.turnId ? String(data.turnId) : undefined,
          }
          const reactiveCreated = pushMessage(created)
          activeAssistant = reactiveCreated
        } else if (!finalMessageReceived && !msg.content.trim()) {
          msg.content = text
          if (data.stop) msg.stop = data.stop
          if (data.turnId) msg.turnId = String(data.turnId)
        }
        scrollDown(false)
      }
      messageApi.success(granted ? '已允许并继续' : '已拒绝并继续')
    } else if (data.approval) {
      const next = normalizeApproval(data.approval)
      if (next) pendingApproval.value = next
      // 尚未整批完成，本轮不会执行：把提前 arm 的进度状态收回等待态。
      clearSettleTimer()
      thinking.value = false
      diagProgress.active = false
      diagProgress.status = '等待其余工具决策…'
      messageApi.success('决策已记录，等待其余工具决策')
    }
  } catch (e: any) {
    const code = e instanceof ApiError ? e.code : ''
    if (code === 'APPROVAL_EXPIRED' || code === 'APPROVAL_NOT_FOUND') {
      pendingApproval.value = null
      clearSettleTimer()
      thinking.value = false
      diagProgress.active = false
      stream.stop()
      messageApi.error('审批已失效：' + (e.message || '请重新发起'))
    } else {
      failSend('审批失败：' + (e.message || '网络错误'))
      messageApi.error('审批失败：' + (e.message || '网络错误'))
      await loadPendingApproval()
    }
  } finally {
    approvalBusy[call.callId] = false
  }
}

/**
 * 消息级 rewind：只截断对话上下文，不撤销工具副作用。
 * 服务端会追加 message_rewind 标记；这里同步裁掉本地视图并刷新待处理卡片。
 */
async function rewindTo(target: ChatMsg, index: number) {
  if (rewindBusy.value || thinking.value || diagProgress.active || !target.turnId) return
  const ok = window.confirm(
    '回退到这条回答？\n\n'
    + '只截断之后的对话上下文；报告、记忆、自选、账本、账单和已执行工具副作用不会撤销。')
  if (!ok) return
  rewindBusy.value = true
  try {
    const sid = sessionId.value || 'main'
    const data = await api.post<RewindResult>(`/api/sessions/${encodeURIComponent(sid)}/rewind`,
      { throughTurnId: target.turnId, reason: '从消息处重问' })
    messages.value = messages.value.slice(0, index + 1)
    await loadHistory()
    await loadPendingQuestions()
    await loadPendingApproval()
    if (!rewindInfo.value) {
      rewindInfo.value = {
        throughTurnId: String(target.turnId),
        hiddenTurns: Number(data.hiddenTurns || 0),
        hiddenMessageCount: Math.max(0, (index + 1 > 0 ? messages.value.length - index - 1 : 0)),
      }
    }
    messageApi.success(`已回退到该轮（隐藏 ${data.hiddenTurns ?? 0} 轮）`)
  } catch (e: any) {
    messageApi.error('回退失败：' + (e.message || '网络错误'))
  } finally {
    rewindBusy.value = false
  }
}

async function loadPendingQuestions() {
  const sid = sessionId.value || 'main'
  try {
    const data = await api.get<QuestionList>(
      `/api/sessions/${encodeURIComponent(sid)}/questions?status=pending`)
    if (Array.isArray(data.questions)) {
      pendingQuestions.value = data.questions
        .map(normalizeQuestion)
        .filter((q): q is PendingQuestion => q !== null)
    }
  } catch (e) {
    console.warn('读取待答问题失败', e)
  }
}

async function answerQuestion(q: PendingQuestion, text: string, continueTurn: boolean) {
  if (questionBusy[q.questionId]) return
  const answer = (text ?? '').trim()
  if (!answer) { messageApi.warning('请先填写回答'); return }
  questionBusy[q.questionId] = true
  try {
    if (continueTurn) {
      armContinuationBubble()
      await startSessionProgress()
      if (!viewAlive) return
    }
    const sid = sessionId.value || 'main'
    const data = await api.post<QuestionAnswer>(`/api/sessions/${encodeURIComponent(sid)}/questions/`
      + `${encodeURIComponent(q.questionId)}/answer`,
      { answer, continue: continueTurn })
    if (data.question) pendingQuestions.value = upsertQuestion(pendingQuestions.value, data.question)
    if (continueTurn) {
      if (data.continued) {
        thinking.value = true
        messageApi.success('回答已提交，正在继续')
      } else {
        const reason = data.continuationError || '未受理'
        failSend('继续执行未受理：' + reason)
      }
    } else {
      messageApi.success('回答已记录')
    }
  } catch (e: any) {
    if (continueTurn) failSend('回答提交失败：' + (e.message || '网络错误'))
    else messageApi.error('回答提交失败：' + (e.message || '网络错误'))
  } finally {
    questionBusy[q.questionId] = false
  }
}

async function withdrawQuestion(q: PendingQuestion) {
  if (questionBusy[q.questionId]) return
  questionBusy[q.questionId] = true
  try {
    const sid = sessionId.value || 'main'
    const data = await api.post<QuestionWithdraw>(`/api/sessions/${encodeURIComponent(sid)}/questions/`
      + `${encodeURIComponent(q.questionId)}/withdraw`)
    if (data.question) pendingQuestions.value = upsertQuestion(pendingQuestions.value, data.question)
    else q.status = 'withdrawn'
  } catch (e: any) {
    messageApi.error('撤回失败：' + (e.message || '网络错误'))
  } finally {
    questionBusy[q.questionId] = false
  }
}

function quickSend(text: string) {
  inputText.value = text
  submitInput()
}

/** 运行中 = 插话；空闲 = 正常新一轮。 */
function submitInput() {
  if (busy.value) void steerMessage()
  else void sendMessage()
}

// ── 停止 / 继续 / 插话 ──────────────────────────────────

/** 停止当前轮：只请求中止，等事件流 turn_state=INTERRUPTED 收口，不立即关流。 */
async function stopTurn() {
  if (!busy.value || stopping.value) return
  stopping.value = true
  diagProgress.status = '已请求停止，等待安全点…'
  try {
    const sid = sessionId.value || 'main'
    const data = await api.post<SessionInterrupted>(
      `/api/sessions/${encodeURIComponent(sid)}/interrupt`, {})
    queuePaused.value = data.queuePaused === true
    if (!data.wasRunning) {
      // 点下去时其实已经结束：按正常终态收口，别让按钮一直转。
      stopping.value = false
      beginSettle('本轮已结束')
      return
    }
    if (!data.requested) {
      stopping.value = false
      messageApi.warning('停止请求未受理（本轮可能已结束）')
      return
    }
    diagProgress.status = '已请求停止，等待安全点…'
    // 不关流：真实结束由 turn_state INTERRUPTED/IDLE 触发 beginSettle。
  } catch (e: any) {
    stopping.value = false
    messageApi.error('停止失败：' + (e.message || '网络错误'))
  }
}

/** Stop 会暂停队列；用户显式“继续”才恢复（不隐式撤销用户的停止意图）。 */
async function resumeQueue() {
  try {
    const sid = sessionId.value || 'main'
    const data = await api.post<SessionContinued>(
      `/api/sessions/${encodeURIComponent(sid)}/continue`, {})
    if (data.resumed) {
      queuePaused.value = false
      messageApi.success(data.queued > 0 ? `已继续（队列 ${data.queued} 条）` : '已继续')
    } else {
      messageApi.warning('没有可恢复的队列')
    }
  } catch (e: any) {
    messageApi.error('继续失败：' + (e.message || '网络错误'))
  }
}

/** 运行中补充一句：走 /steer，而不是新起一轮。 */
async function steerMessage() {
  const text = inputText.value.trim()
  if (!text || steering.value || stopping.value) return
  if (text.length > 500) { messageApi.warning('补充内容不能超过500字符'); return }

  steering.value = true
  diagProgress.status = '正在发送补充…'
  const sid = sessionId.value || 'main'
  try {
    const data = await api.post<SessionSteered>(
      `/api/sessions/${encodeURIComponent(sid)}/steer`,
      { message: text, hitl: true })

    // 只有送达（steered/queued/turn）才清输入并插入本地 user 气泡；
    // 失败时保留输入，方便用户修改后重试。
    inputText.value = ''
    const userMsg = pushMessage({ role: 'user', content: text, timestamp: Date.now() })
    scrollDown(false)

    if (data.mode === 'steered') {
      diagProgress.status = '已收到补充…'
      messageApi.success('已插话，下一轮模型调用前生效')
    } else if (data.mode === 'queued') {
      const pos = data.position != null ? `（位置 ${data.position}）` : ''
      diagProgress.status = `补充已排队${pos}…`
      messageApi.info('本轮结束后排队执行' + pos)
    } else if (data.mode === 'turn') {
      await beginSteerTurnMode(userMsg)
    } else {
      messageApi.warning('插话结果不可确认：' + (data.reason || data.error || '请刷新或查看会话'))
    }
  } catch (err: any) {
    steerFailed(err)
  } finally {
    steering.value = false
  }
}

/** mode=turn：会话其实空闲，后端已当新一轮启动 —— 准备空 assistant 气泡并确保订阅。 */
async function beginSteerTurnMode(userMsg: ChatMsg) {
  const wasActive = diagProgress.active
  resetTurnLocal()
  const assistantMsg = pushMessage({
    role: 'assistant', content: '', timestamp: Date.now(), streaming: false,
  })
  activeUser = userMsg
  activeAssistant = assistantMsg
  thinking.value = true
  diagProgress.active = true
  diagProgress.percent = 0
  // 新的一轮：清掉上一轮的工具时间线与 turnId（沿用旧流时也必须清，否则新轮事件会被按旧轮过滤）。
  diagProgress.turnId = ''
  diagProgress.tools = []
  diagProgress.analysts = []
  if (!wasActive) await startSessionProgress()
  if (!viewAlive) return
  diagProgress.status = '已开始新一轮…'
  scrollDown()
}

function steerFailed(err: any) {
  const status = err instanceof ApiError ? err.status : 0
  const code = err instanceof ApiError ? err.code : ''
  const msg = err?.message || '网络错误'
  if (status === 503 || code === 'ADMISSION_UNKNOWN') {
    diagProgress.status = '⚠️ 插话结果不可确认'
    messageApi.error('插话结果不可确认：' + msg + '。请刷新或查看会话，不要自动重发。')
    return
  }
  if (status === 429) {
    messageApi.warning('插话未送达（排队已满）：' + msg)
  } else if (status === 400) {
    messageApi.warning('插话未送达：' + msg)
  } else {
    messageApi.error('插话失败：' + msg)
  }
  // 输入内容保留（上面没有清空），用户可以修改后重试。
}

/** 恢复页面上一次 Stop 留下的队列暂停状态（只读，不改队列）。 */
async function refreshQueueState() {
  const sid = sessionId.value || 'main'
  try {
    const status = await api.get<SessionStatus>(
      `/api/sessions/${encodeURIComponent(sid)}/status`)
    queuePaused.value = status.queuePaused === true
  } catch {
    // 会话不存在/网络失败：保持现状，不阻断页面
  }
}

async function sendMessage() {
  const text = inputText.value.trim()
  if (!text || thinking.value || diagProgress.active || stopping.value || steering.value || sending) return
  if (text.length > 500) { messageApi.warning('消息长度不能超过500字符'); return }
  // 同步占位：setupStore.load() 等首个 await 之前就必须挡住第二次 Enter/点击。
  sending = true
  try {
    // 所有发送路径（Enter / 快捷发送 / 按钮）都经过这里。只凭服务端真实返回的
    // configured=false 拦截；状态未知、请求失败或 health 异常都放行。
    if (!setupStore.loaded) await setupStore.load()
    if (!viewAlive) return
    if (thinking.value || diagProgress.active) return
    if (setupStore.status && !setupStore.configured) {
      needSetup.value = true
      messageApi.warning('请先连接模型')
      return
    }
    needSetup.value = false

    inputText.value = ''
    showExamples.value = false

    const userMsg = pushMessage({ role: 'user', content: text, timestamp: Date.now() })
    const assistantMsg = pushMessage({
      role: 'assistant', content: '', timestamp: Date.now(), streaming: false,
    })

    resetTurnLocal()
    activeUser = userMsg
    activeAssistant = assistantMsg
    thinking.value = true
    scrollDown()

    try {
      // 先订阅再提交：从当前最新 seq 之后开始，避免回放历史事件串到本轮。
      await startSessionProgress()
      if (!viewAlive) return

      const subscribedSid = sessionId.value || 'main'
      const data = await api.post<ChatAccepted>('/api/chat/async', {
        message: text,
        sessionId: sessionId.value || undefined,
        // 有审批卡 UI：让写操作走 HITL，而不是默认全放行。
        hitl: true,
      })
      if (!viewAlive) return

      // 以服务端返回的 sessionId 为准：首轮若分配了新 id，预订阅的是旧 id，必须改订阅。
      const serverSid = String(data.sessionId || '')
      if (serverSid) {
        sessionId.value = serverSid
        localStorage.setItem('chat_session', serverSid)
        if (serverSid !== subscribedSid) {
          // 新会话：本轮事件是刚产生的，必须从 0 开始回放（不能先查 lastSeq，否则会跳过）。
          stream.start(serverSid, 0)
        }
      }

      if (!data.accepted) {
        failSend('消息未被受理' + (data.queued ? '（已排队但未受理）' : ''))
        return
      }
      if (data.queued) {
        diagProgress.status = '排队中' + (data.queuePosition ? `（位置 ${data.queuePosition}）` : '') + '…'
      } else {
        diagProgress.status = '已提交，等待处理…'
      }
      // 这里不再写正文、不关流、不解锁输入：正文与终态都来自会话事件流。
    } catch (err: any) {
      handleSendError(err)
    }
  } finally {
    sending = false
  }
}

/** 发送失败：区分未配置 / 未受理 / 排队满 / 其它；一律落到可读终态。 */
function handleSendError(err: any) {
  console.error('Chat error:', err)
  const status = err instanceof ApiError ? err.status : 0
  const code = err instanceof ApiError ? err.code : ''
  const message = err?.message || '网络错误'
  if (status === 503 || status === 401 || code === 'LLM_NOT_CONFIGURED') {
    needSetup.value = true
    failSend('模型未连接或认证失败。' + (err.help || '请打开设置向导检查配置。'))
    return
  }
  if (status === 409) {
    failSend('未受理：' + message)
    loadPendingApproval()
    return
  }
  if (status === 429) {
    failSend('排队已满：' + message)
    return
  }
  failSend('请求失败：' + message)
}

// ── settle（IDLE 后等最终正文，最多 1.5s 兜底）──────────────

function lastAssistantMessage(): ChatMsg | null {
  for (let i = messages.value.length - 1; i >= 0; i--) {
    if (messages.value[i].role === 'assistant') return messages.value[i]
  }
  return null
}

function clearSettleTimer() {
  if (settleTimer !== null) {
    clearTimeout(settleTimer)
    settleTimer = null
  }
}

function resetTurnLocal() {
  clearSettleTimer()
  activeUser = null
  activeAssistant = null
  finalMessageReceived = false
  turnFinalized = false
  settled = false
  stopping.value = false
  steering.value = false
}

/**
 * 终态收口：幂等；成功时 percent=100。
 * IDLE 可能先于最终 assistant message 到达，所以这里先等 message，超时才兜底收口。
 */
function beginSettle(status: string, error?: string) {
  if (turnFinalized) return
  turnFinalized = true
  diagProgress.active = false
  diagProgress.status = error ? `⚠️ ${status}` : status
  if (!error) diagProgress.percent = 100
  if (finalMessageReceived) {
    completeSettle(error)
    return
  }
  clearSettleTimer()
  settleTimer = setTimeout(() => {
    settleTimer = null
    completeSettle(error)
  }, SETTLE_FALLBACK_MS)
}

function completeSettle(error?: string) {
  if (settled) {
    scrollDown(false)
    return
  }
  settled = true
  clearSettleTimer()
  stopping.value = false
  steering.value = false
  thinking.value = false
  diagProgress.active = false
  let msg = activeAssistant
  if (!msg) {
    const last = messages.value[messages.value.length - 1]
    if (last?.role === 'assistant' && !last.content.trim()) msg = last
  }
  if (msg) {
    msg.streaming = false
    if (!msg.content.trim()) {
      msg.content = error ? `❌ ${error}` : '本轮没有文本回复。'
      if (error) msg.stop = 'error'
    }
    // 轮次结束后仍能回看执行过程：把 live 时间线快照挂到这条 assistant 消息上。
    if (diagProgress.tools.length) {
      msg.tools = diagProgress.tools.map(t => ({ ...t }))
    }
  }
  stream.stop()
  scrollDown()
}

/** 失败也是一条终态：写到最后一条 assistant 气泡，别让 UI 永久卡住。 */
function failSend(message: string) {
  if (settled) return
  clearSettleTimer()
  turnFinalized = true
  settled = true
  stopping.value = false
  steering.value = false
  thinking.value = false
  diagProgress.active = false
  diagProgress.percent = 0
  diagProgress.status = '⚠️ ' + message
  const msg = activeAssistant ?? lastAssistantMessage()
  if (msg) {
    // 已经流出的正文要保留：错误追加在后面，而不是覆盖掉用户已经看到的内容。
    const errText = '❌ ' + message
    msg.content = msg.content.trim() ? msg.content + '\n\n' + errText : errText
    msg.streaming = false
    msg.stop = 'error'
    // 失败也保留已发生的工具步骤（否则用户看不到失败前做了什么）。
    if (diagProgress.tools.length) {
      msg.tools = diagProgress.tools.map(t => ({ ...t }))
    }
  }
  stream.stop()
  scrollDown()
}

/** 审批/问题继续执行前：允许事件流重新填充正文，但保留已有内容避免重复。 */
function armContinuation() {
  clearSettleTimer()
  turnFinalized = false
  finalMessageReceived = false
  settled = false
  thinking.value = true
  if (!activeAssistant) activeAssistant = lastAssistantMessage()
}

/** 问题回答触发的“新一轮正文”：若上一条 assistant 已有内容，则新开一个气泡。 */
function armContinuationBubble() {
  armContinuation()
  const last = messages.value[messages.value.length - 1]
  if (!last || last.role !== 'assistant' || last.content.trim() || last.streaming) {
    const msg = pushMessage({ role: 'assistant', content: '', timestamp: Date.now(), streaming: false })
    activeAssistant = msg
  } else {
    activeAssistant = last
  }
  scrollDown()
}

/**
 * 订阅会话事件流（subscription 与归约都在 useSessionStream）。
 *
 * 新一轮必须从**当前最新 seq 之后**开始：否则 EventSource 会回放全部历史，
 * 历史 message/model_delta/turn_state 会被当成本轮事件（串轮/提前收口）。
 * 显式传 afterSeq 时直接用；否则先查 /status.lastSeq，失败按 0。
 */
async function startSessionProgress(afterSeq?: number) {
  if (!viewAlive) return
  const sid = sessionId.value || 'main'
  let after = afterSeq
  if (after === undefined) {
    try {
      const status = await api.get<SessionStatus>(
        `/api/sessions/${encodeURIComponent(sid)}/status`)
      after = typeof status?.lastSeq === 'number' ? Math.max(0, status.lastSeq) : 0
      queuePaused.value = status.queuePaused === true
    } catch {
      after = 0
    }
  }
  if (!viewAlive) return
  stream.start(sid, after ?? 0)
}

async function openArchives() {
  showArchives.value = true
  archivedLoading.value = true
  try {
    const data = await api.get<ChatHistory>('/api/chat/history?includeArchived=true')
    archivedSessions.value = (data.sessions || [])
      .filter((x) => x.visible === false)
      .map((x) => ({
        sessionId: x.sessionId,
        messageCount: x.messageCount || 0,
        updatedAt: x.updatedAt,
      }))
  } catch (e: any) {
    messageApi.error('读取归档箱失败：' + (e.message || '网络错误'))
  } finally {
    archivedLoading.value = false
  }
}

async function permanentlyDelete(a: ArchivedSession) {
  if (!confirm(`永久删除会话 ${a.sessionId}？\n\n这会删除事件、消息、队列和授权，且不可恢复。`)) return
  archivedRestoring.value = a.sessionId
  try {
    await api.del(`/api/chat/session/permanent?sessionId=`
      + `${encodeURIComponent(a.sessionId)}&confirm=true`)
    archivedSessions.value = archivedSessions.value.filter(x => x.sessionId !== a.sessionId)
    messageApi.success('会话已永久删除')
  } catch (e: any) {
    messageApi.error('永久删除失败：' + (e.message || '网络错误'))
  } finally {
    archivedRestoring.value = ''
  }
}

async function restoreArchived(a: ArchivedSession) {
  archivedRestoring.value = a.sessionId
  try {
    await api.post(`/api/chat/session/restore?sessionId=${encodeURIComponent(a.sessionId)}`)
    stream.stop()
    stream.resetSeq()
    resetTurnLocal()
    thinking.value = false
    queuePaused.value = false
    sessionId.value = a.sessionId
    localStorage.setItem('chat_session', a.sessionId)
    pendingApproval.value = null
    pendingQuestions.value = []
    diagProgress.active = false
    await loadHistory()
    await loadPendingQuestions()
    await loadPendingApproval()
    await refreshQueueState()
    showArchives.value = false
    messageApi.success('会话已恢复')
  } catch (e: any) {
    messageApi.error('恢复失败：' + (e.message || '网络错误'))
  } finally {
    archivedRestoring.value = ''
  }
}

async function clearHistory() {
  if (!confirm('确定清空当前对话吗？会话会被归档，数据不会物理删除。')) return
  clearing.value = true
  try {
    const sid = sessionId.value || 'main'
    const data = await api.del<{ nextSessionId?: string; alreadyArchived?: boolean }>(
      `/api/chat/session?sessionId=${encodeURIComponent(sid)}`)
    stream.stop()
    stream.resetSeq()
    resetTurnLocal()
    thinking.value = false
    queuePaused.value = false
    diagProgress.active = false
    pendingQuestions.value = []
    pendingApproval.value = null
    messages.value = []
    rewindInfo.value = null
    if (data.nextSessionId) {
      sessionId.value = data.nextSessionId
      localStorage.setItem('chat_session', data.nextSessionId)
    }
    messageApi.success(data.alreadyArchived ? '会话此前已归档，已开始新会话' : '会话已归档，已开始新会话')
  } catch (e: any) {
    messageApi.error('清空失败：' + (e.message || '网络错误'))
  } finally {
    clearing.value = false
  }
}

function exportChat() {
  const text = messages.value
    .map(m => `[${formatTime(m.timestamp)}] ${m.role === 'user' ? '用户' : 'AI'}:\n${m.content}`)
    .join('\n\n')
  const blob = new Blob([text], { type: 'text/plain' })
  downloadBlob(blob, `chat-${Date.now()}.txt`)
  messageApi.success('对话已导出')
}

let scrollScheduled = false

/** 流式 token 很密：每帧最多滚一次，且不用 smooth（避免动画追不上）。 */
function scheduleScroll() {
  if (scrollScheduled) return
  scrollScheduled = true
  requestAnimationFrame(() => {
    scrollScheduled = false
    scrollDown(false)
  })
}

function scrollDown(smooth = true) {
  nextTick(() => {
    msgContainer.value?.scrollTo({
      top: msgContainer.value.scrollHeight,
      behavior: smooth ? 'smooth' : 'auto',
    })
  })
}

</script>

<style scoped>
.chat-container {
  display: flex; flex-direction: column; height: 100%;
  background: #1a1a2e; border-radius: 8px; overflow: hidden;
}
.chat-header {
  display: flex; align-items: center; justify-content: space-between;
  padding: 12px 16px; border-bottom: 1px solid #333; background: #252538;
}
.header-left { display: flex; align-items: center; gap: 12px; }
.chat-title { font-weight: 600; font-size: 15px; color: #fff; }
.session-id { font-size: 11px; color: #888; font-family: monospace; }
.header-right { display: flex; gap: 8px; }
.chat-messages { flex: 1; overflow-y: auto; padding: 16px; display: flex; flex-direction: column; gap: 16px; scroll-behavior: smooth; }
.chat-messages::-webkit-scrollbar { width: 6px; }
.chat-messages::-webkit-scrollbar-thumb { background: #444; border-radius: 3px; }
.chat-input-area { padding: 12px 16px; border-top: 1px solid #333; background: #252538; }
.input-toolbar { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; margin-bottom: 8px; }
.toolbar-left, .toolbar-right { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.char-count { font-size: 11px; color: #888; }
.char-count.warn { color: #f0a020; }
.input-row { display: flex; gap: 8px; align-items: flex-end; }
.input-row :deep(.n-input) { flex: 1; }
.send-btn { height: 32px; }
.setup-alert { margin: 0 16px 8px; font-size: 12px; }
.example-prompts { margin-top: 8px; display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.example-label { font-size: 12px; color: #888; }
</style>
