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
        <NButton text size="tiny" @click="showExamples = !showExamples">💡 示例</NButton>
        <span class="char-count" :class="{ warn: inputText.length > 500 }">{{ inputText.length }}/500</span>
      </div>
      <div class="input-row">
        <NInput
          v-model:value="inputText"
          type="textarea"
          :autosize="{minRows:1,maxRows:4}"
          placeholder="输入消息... 支持股票名称/代码、画像引导、推荐请求"
          @keydown.enter.exact.prevent="sendMessage"
          :disabled="thinking || !!pendingApproval"
          :maxlength="500"
        />
        <NButton type="primary" @click="sendMessage" :loading="thinking" :disabled="!inputText.trim() || stream.progress.active" size="small" class="send-btn">
          {{ thinking ? '发送中' : '发送' }}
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
import { ref, reactive, computed, nextTick, onMounted } from 'vue'
import { NInput, NButton, NTag, useMessage } from 'naive-ui'
import ChatMessageList from '../components/chat/ChatMessageList.vue'
import DiagProgressBar from '../components/chat/DiagProgressBar.vue'
import ApprovalCard from '../components/chat/ApprovalCard.vue'
import QuestionCards from '../components/chat/QuestionCards.vue'
import SessionArchivesModal, { type ArchivedSession } from '../components/chat/SessionArchivesModal.vue'
import { useSessionStream } from '../composables/useSessionStream'
import { formatTime } from '../utils/chatFormat'
import {
  normalizeApproval,
  normalizeHistoryMessages,
  upsertQuestion,
  type ChatMsg,
  type PendingApproval,
  type PendingApprovalCall,
  type PendingQuestion,
  type RewindInfo,
} from '../utils/chatState'

const messages = ref<ChatMsg[]>([])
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
const rewindBusy = ref(false)
const rewindInfo = ref<RewindInfo | null>(null)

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
})

const diagProgress = stream.progress

async function loadHistory() {
  try {
    const res = await fetch('/api/chat/history')
    if (!res.ok) return
    const data = await res.json()
    const sessions = Array.isArray(data.sessions) ? data.sessions : []
    const chosen = sessions.find((x: any) => x.sessionId === (sessionId.value || 'main'))
      || sessions.find((x: any) => x.sessionId === 'main') || sessions[0]
    if (!chosen) return
    sessionId.value = chosen.sessionId
    localStorage.setItem('chat_session', chosen.sessionId)
    rewindInfo.value = chosen.rewoundThroughTurnId ? {
      throughTurnId: String(chosen.rewoundThroughTurnId),
      hiddenTurns: Number(chosen.hiddenTurns || 0),
      hiddenMessageCount: Number(chosen.hiddenMessageCount || 0),
      at: chosen.rewoundAt,
    } : null
    const loaded = normalizeHistoryMessages(chosen.messages)
    if (loaded.length) messages.value = loaded
  } catch (e) {
    console.warn('读取对话历史失败', e)
  }
}

onMounted(async () => {
  await loadHistory()
  await loadPendingQuestions()
  await loadPendingApproval()
  if (!messages.value.length) {
    messages.value.push({
      role: 'assistant',
      content: '你好！我是智能选股助手 🤖\n\n可以帮你：\n• 📊 诊断股票（输入名称或代码）\n• 👤 设置投资画像（说"设置画像"）\n• 🎯 推荐股票（说"推荐股票"）\n\n试试问我「茅台怎么样」',
      timestamp: Date.now()
    })
  }
})

async function loadPendingApproval() {
  const sid = sessionId.value || 'main'
  try {
    const res = await fetch(`/api/sessions/${encodeURIComponent(sid)}/approvals/pending`)
    if (!res.ok) return
    const data = await res.json()
    if (data.pending && data.approval) pendingApproval.value = data.approval
  } catch (e) {
    console.warn('读取待审批失败', e)
  }
}

async function decideApproval(call: PendingApprovalCall, granted: boolean) {
  const approval = pendingApproval.value
  if (!approval || approvalBusy[call.callId]) return
  approvalBusy[call.callId] = true
  try {
    if (!diagProgress.active) startSessionProgress()
    const sid = sessionId.value || 'main'
    const res = await fetch(`/api/sessions/${encodeURIComponent(sid)}/approvals/`
      + `${encodeURIComponent(approval.approvalId)}/decide`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ callId: call.callId, granted, hitl: true }),
    })
    const data = await res.json().catch(() => ({}))
    if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`)
    if (data.resumed) {
      pendingApproval.value = null
      if (data.text) {
        messages.value.push({
          role: 'assistant', content: String(data.text), timestamp: Date.now(),
          stop: data.stop, turnId: data.turnId ? String(data.turnId) : undefined,
        })
        scrollDown()
      }
      messageApi.success(granted ? '已允许并继续' : '已拒绝并继续')
    } else if (data.approval) {
      const next = normalizeApproval(data.approval)
      if (next) pendingApproval.value = next
      messageApi.success('决策已记录，等待其余工具决策')
    }
  } catch (e: any) {
    messageApi.error('审批失败：' + (e.message || '网络错误'))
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
    const res = await fetch(`/api/sessions/${encodeURIComponent(sid)}/rewind`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ throughTurnId: target.turnId, reason: '从消息处重问' }),
    })
    const data = await res.json().catch(() => ({}))
    if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`)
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
    const res = await fetch(`/api/sessions/${encodeURIComponent(sid)}/questions?status=pending`)
    if (!res.ok) return
    const data = await res.json()
    if (Array.isArray(data.questions)) {
      pendingQuestions.value = data.questions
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
  if (continueTurn) startSessionProgress()
  try {
    const sid = sessionId.value || 'main'
    const res = await fetch(`/api/sessions/${encodeURIComponent(sid)}/questions/`
      + `${encodeURIComponent(q.questionId)}/answer`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ answer, continue: continueTurn }),
    })
    const data = await res.json().catch(() => ({}))
    if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`)
    if (data.question) pendingQuestions.value = upsertQuestion(pendingQuestions.value, data.question)
    if (continueTurn) {
      if (data.continued) {
        thinking.value = true
        messageApi.success('回答已提交，正在继续')
      } else {
        diagProgress.active = false
        messageApi.warning('回答已保存，但继续执行未受理：' + (data.continuationError || ''))
      }
    } else {
      messageApi.success('回答已记录')
    }
  } catch (e: any) {
    messageApi.error('回答提交失败：' + (e.message || '网络错误'))
  } finally {
    questionBusy[q.questionId] = false
  }
}

async function withdrawQuestion(q: PendingQuestion) {
  if (questionBusy[q.questionId]) return
  questionBusy[q.questionId] = true
  try {
    const sid = sessionId.value || 'main'
    const res = await fetch(`/api/sessions/${encodeURIComponent(sid)}/questions/`
      + `${encodeURIComponent(q.questionId)}/withdraw`, { method: 'POST' })
    const data = await res.json().catch(() => ({}))
    if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`)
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
  sendMessage()
}

async function sendMessage() {
  const text = inputText.value.trim()
  if (!text || thinking.value || diagProgress.active) return
  if (text.length > 500) { messageApi.warning('消息长度不能超过500字符'); return }

  inputText.value = ''
  showExamples.value = false

  const userMsg: ChatMsg = { role: 'user', content: text, timestamp: Date.now() }
  messages.value.push(userMsg)
  scrollDown()

  thinking.value = true
  const assistantMsg: ChatMsg = { role: 'assistant', content: '', timestamp: Date.now() }
  messages.value.push(assistantMsg)
  scrollDown()

  try {
    // 先订阅再提交：事件流会回放 after 之后的历史，所以顺序不敏感，
    // 但先订阅能让"提交到首个事件"之间的间隔不计入等待感。
    startSessionProgress()

    const res = await fetch('/api/chat', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        message: text,
        sessionId: sessionId.value || undefined,
        // 有审批卡 UI：让写操作走 HITL，而不是默认全放行。
        hitl: true,
      })
    })
    // 持久化会话 id — 旧实现只读 localStorage 从不写入 → 会话恒 default
    if (sessionId.value) localStorage.setItem('chat_session', sessionId.value)

    if (!res.ok) {
      const err = await res.text()
      throw new Error(`HTTP ${res.status}: ${err}`)
    }

    const data = await res.json()

    // 后端已 cutover 到能力池 agent 路径：响应统一为 {"type":"TEXT","text":"..."}
    // 旧的 DIAGNOSIS_STREAMING / DIAGNOSIS / RECOMMENDATIONS / PROFILE_GUIDANCE 分支
    // 随 ChatResponse 一起退场 —— 诊断进度改由**会话事件流**提供（见 useSessionStream）
    assistantMsg.content = data.text ?? data.result ?? JSON.stringify(data)
    assistantMsg.citations = Array.isArray(data.citations) ? data.citations : []
    assistantMsg.incomplete = data.incomplete === true
    if (data.turnId) {
      const turnId = String(data.turnId)
      userMsg.turnId = turnId
      assistantMsg.turnId = turnId
      diagProgress.turnId = turnId
    }
    if (data.awaitingUser) await loadPendingApproval()

    // 这一轮已结束：关流并解锁输入（正文已在上面写入，不重复渲染）
    diagProgress.active = false
    diagProgress.percent = 100
    stream.stop()

  } catch (err: any) {
    diagProgress.active = false
    stream.stop()
    console.error('Chat error:', err)
    const lastMsg = messages.value[messages.value.length - 1]
    if (lastMsg?.role === 'assistant') {
      lastMsg.content = '❌ 请求失败: ' + (err.message || '网络错误')
    }
  } finally {
    thinking.value = false
    scrollDown()
  }
}

/** 订阅会话事件流（subscription 与归约都在 useSessionStream）。 */
function startSessionProgress() {
  stream.start(sessionId.value || 'main')
}

async function openArchives() {
  showArchives.value = true
  archivedLoading.value = true
  try {
    const res = await fetch('/api/chat/history?includeArchived=true')
    if (!res.ok) throw new Error(`HTTP ${res.status}`)
    const data = await res.json()
    archivedSessions.value = (data.sessions || [])
      .filter((x: any) => x.visible === false)
      .map((x: any) => ({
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
    const res = await fetch(`/api/chat/session/permanent?sessionId=`
      + `${encodeURIComponent(a.sessionId)}&confirm=true`, { method: 'DELETE' })
    const data = await res.json().catch(() => ({}))
    if (!res.ok) throw new Error(data.reason || data.error || `HTTP ${res.status}`)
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
    const res = await fetch(`/api/chat/session/restore?sessionId=${encodeURIComponent(a.sessionId)}`,
      { method: 'POST' })
    const data = await res.json().catch(() => ({}))
    if (!res.ok) throw new Error(data.reason || data.error || `HTTP ${res.status}`)
    stream.stop()
    stream.resetSeq()
    sessionId.value = a.sessionId
    localStorage.setItem('chat_session', a.sessionId)
    await loadHistory()
    await loadPendingQuestions()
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
    const res = await fetch(`/api/chat/session?sessionId=${encodeURIComponent(sid)}`,
      { method: 'DELETE' })
    const data = await res.json().catch(() => ({}))
    if (!res.ok) throw new Error(data.reason || data.error || `HTTP ${res.status}`)
    stream.stop()
    stream.resetSeq()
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
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url; a.download = `chat-${Date.now()}.txt`; a.click()
  URL.revokeObjectURL(url)
  messageApi.success('对话已导出')
}

function scrollDown() {
  nextTick(() => { msgContainer.value?.scrollTo({ top: msgContainer.value.scrollHeight, behavior: 'smooth' }) })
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
.input-toolbar { display: flex; align-items: center; justify-content: space-between; margin-bottom: 8px; }
.char-count { font-size: 11px; color: #888; }
.char-count.warn { color: #f0a020; }
.input-row { display: flex; gap: 8px; align-items: flex-end; }
.input-row :deep(.n-input) { flex: 1; }
.send-btn { height: 32px; }
.example-prompts { margin-top: 8px; display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.example-label { font-size: 12px; color: #888; }
</style>
