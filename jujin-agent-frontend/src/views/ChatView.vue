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
      <div v-if="rewindInfo" class="rewind-banner">
        <span>↩ 已回退到 {{ rewindInfo.throughTurnId.slice(0, 10) }}（隐藏 {{ rewindInfo.hiddenMessageCount }} 条消息）</span>
        <span class="rewind-warning">只截断对话上下文，工具副作用未撤销</span>
      </div>
      <div v-for="(m, i) in messages"
           :key="`${m.turnId || 'local'}-${m.role}-${i}`"
           :class="['chat-msg', m.role]">
        <div class="chat-avatar">{{ m.role === 'user' ? '👤' : '🤖' }}</div>
        <div class="chat-bubble">
          <div class="chat-timestamp">{{ formatTime(m.timestamp) }}</div>

          <!-- 推荐卡片 -->
          <div v-if="m.type === 'recommendations' && m.recommendations?.length" class="rec-cards">
            <div v-for="rec in m.recommendations" :key="rec.code" class="rec-card" @click="quickSend(rec.code)">
              <div class="rec-header">
                <span class="rec-code">{{ rec.code }}</span>
                <span class="rec-name">{{ rec.name }}</span>
                <span class="rec-score">{{ rec.score }}分</span>
              </div>
              <div class="rec-reason">{{ rec.reason }}</div>
              <NButton size="tiny" @click.stop="quickSend(rec.code + '怎么样')">诊股</NButton>
            </div>
          </div>

          <!-- 普通文本内容 -->
          <div v-if="m.content" class="chat-content" v-html="renderCitationContent(m)" />
          <div v-if="m.incomplete" class="chat-incomplete">
            回答达到长度上限，可继续追问以补全。
          </div>
          <div v-if="m.citations?.length" class="chat-sources">
            <span class="sources-label">来源</span>
            <div class="source-card" v-for="(c, ci) in m.citations" :key="ci">
              <a class="source-title" :href="safeHttpUrl(c.url) || undefined" target="_blank" rel="noreferrer">
                <span v-if="c.id" class="source-id">[{{ c.id }}]</span>{{ c.title || c.url }}
              </a>
              <div v-if="c.siteName || c.publishedAt" class="source-meta">
                {{ [c.siteName, c.publishedAt].filter(Boolean).join(' · ') }}
              </div>
              <div v-if="c.summary" class="source-summary">{{ c.summary }}</div>
            </div>
          </div>
          <div v-if="m.role === 'assistant' && m.turnId" class="chat-actions">
            <NButton text size="tiny" :disabled="rewindBusy || thinking || diagProgress.active" @click="rewindTo(m, i)">
              ↩ 从此处重问
            </NButton>
          </div>
        </div>
      </div>

      <!-- 独立用户问题：不阻塞当前轮，也不伪装成审批 -->
      <div v-if="visibleQuestions.length" class="question-cards">
        <div v-for="q in visibleQuestions" :key="q.questionId" class="question-card">
          <div class="question-head">
            <span class="question-icon">❓</span>
            <span class="question-label">需要你确认</span>
            <span class="question-id">{{ q.questionId.slice(0, 10) }}</span>
          </div>
          <div class="question-text">{{ q.text }}</div>
          <div v-if="q.status === 'pending'">
            <div v-if="q.options?.length" class="question-options">
              <NButton v-for="opt in q.options" :key="opt" size="tiny" secondary
                :disabled="questionBusy[q.questionId]"
                @click="answerQuestion(q, opt, false)">
                {{ opt }}
              </NButton>
            </div>
            <div class="question-answer-row">
              <NInput v-model:value="questionDrafts[q.questionId]" size="small"
                placeholder="输入回答，或点上面的选项" :disabled="questionBusy[q.questionId]" />
              <NButton size="small" type="primary" :loading="questionBusy[q.questionId]"
                :disabled="!questionDrafts[q.questionId]?.trim()"
                @click="answerQuestion(q, undefined, false)">回答</NButton>
              <NButton size="small" secondary :loading="questionBusy[q.questionId]"
                :disabled="!questionDrafts[q.questionId]?.trim()"
                @click="answerQuestion(q, undefined, true)">回答并继续</NButton>
              <NButton size="small" text :disabled="questionBusy[q.questionId]"
                @click="withdrawQuestion(q)">忽略</NButton>
            </div>
          </div>
          <div v-else-if="q.status === 'answered'" class="question-answered">
            ✅ 已回答：{{ q.answer }}
          </div>
        </div>
      </div>

      <!-- HITL：按 tool call 审批，整批决策后 resume 原调用 -->
      <div v-if="pendingApproval" class="approval-card">
        <div class="approval-head">
          <span class="approval-icon">🔐</span>
          <span class="approval-label">工具审批</span>
          <span class="approval-id">{{ pendingApproval.approvalId.slice(0, 10) }}</span>
        </div>
        <div v-if="pendingApproval.assistantText" class="approval-text">
          {{ pendingApproval.assistantText }}
        </div>
        <div v-for="c in approvalCalls" :key="c.callId" class="approval-row">
          <div class="approval-tool">
            <span class="mono">{{ c.tool }}</span>
            <span class="approval-args" :title="formatArgs(c.args)">{{ formatArgs(c.args) }}</span>
          </div>
          <div class="approval-actions">
            <NButton size="tiny" type="primary" :loading="approvalBusy[c.callId]"
              :disabled="approvalBusy[c.callId]"
              @click="decideApproval(c, true)">允许</NButton>
            <NButton size="tiny" type="error" quaternary :loading="approvalBusy[c.callId]"
              :disabled="approvalBusy[c.callId]"
              @click="decideApproval(c, false)">拒绝</NButton>
          </div>
        </div>
      </div>

      <!-- Typing indicator -->
      <div v-if="thinking && !diagProgress.active" class="chat-msg assistant">
        <div class="chat-avatar">🤖</div>
        <div class="chat-bubble thinking">
          <span class="dot">●</span><span class="dot">●</span><span class="dot">●</span>
          <span class="thinking-text">AI思考中...</span>
        </div>
      </div>

      <!-- Empty state -->
      <div v-if="!messages.length && !thinking && !diagProgress.active" class="chat-empty">
        <div class="empty-icon">💬</div>
        <div class="empty-title">开始对话</div>
        <div class="empty-desc">可以问我关于股票的任何问题</div>
        <div class="quick-actions">
          <NButton size="small" @click="quickSend('茅台怎么样')">茅台怎么样</NButton>
          <NButton size="small" @click="quickSend('帮我设置投资画像')">设置画像</NButton>
          <NButton size="small" @click="quickSend('推荐股票')">推荐股票</NButton>
        </div>
      </div>
    </div>

    <!-- 诊断进度条（独立于对话消息） -->
    <div v-if="diagProgress.active" class="diag-progress-bar">
      <div class="progress-header">
        <span class="progress-icon">🔍</span>
        <span class="progress-status">{{ diagProgress.status || '诊断中...' }}</span>
        <span class="progress-percent">{{ diagProgress.percent }}%</span>
      </div>
      <div class="progress-track">
        <div class="progress-fill" :style="{ width: diagProgress.percent + '%' }"></div>
      </div>
      <div v-if="diagProgress.tools.length" class="progress-tools">
        <span v-for="t in diagProgress.tools" :key="t.name" class="pt-item"
          :class="t.status">
          {{ t.status === 'ok' ? '✅' : t.status === 'failed' ? '❌' : '⏳' }}
          {{ t.name }}
        </span>
      </div>
      <div v-if="diagProgress.analysts.length" class="progress-analysts">
        <div v-for="a in diagProgress.analysts" :key="a.name" :class="['pa-item', a.status]">
          <span>{{ a.status === 'done' ? '✅' : a.status === 'running' ? '⏳' : '⏸️' }}</span>
          <span>{{ a.label }}</span>
        </div>
      </div>
    </div>

    <NModal v-model:show="showArchives" preset="card" title="归档箱"
      style="max-width:560px">
      <div v-if="archivedLoading" class="archive-empty">读取中…</div>
      <div v-else-if="!archivedSessions.length" class="archive-empty">还没有归档会话</div>
      <div v-else class="archive-list">
        <div v-for="a in archivedSessions" :key="a.sessionId" class="archive-row">
          <div class="archive-main">
            <div class="archive-id">{{ a.sessionId }}</div>
            <div class="archive-meta">
              {{ a.messageCount }} 条消息 · {{ formatDate(a.updatedAt) }}
            </div>
          </div>
          <div class="archive-actions">
            <NButton size="tiny" type="primary" :loading="archivedRestoring === a.sessionId"
              :disabled="archivedRestoring === a.sessionId"
              @click="restoreArchived(a)">恢复</NButton>
            <NButton size="tiny" type="error" quaternary
              :loading="archivedRestoring === a.sessionId"
              :disabled="archivedRestoring === a.sessionId"
              @click="permanentlyDelete(a)">永久删除</NButton>
          </div>
        </div>
      </div>
    </NModal>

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
        <NButton type="primary" @click="sendMessage" :loading="thinking" :disabled="!inputText.trim() || diagProgress.active" size="small" class="send-btn">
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
import { safeHttpUrl } from '../utils/url'
import { ref, reactive, computed, nextTick, onMounted, onUnmounted } from 'vue'
import { NInput, NButton, NModal, NTag, useMessage } from 'naive-ui'

interface ChatCitation {
  id?: string
  url: string
  title?: string
  siteName?: string
  publishedAt?: string
  summary?: string
  startIndex?: number
  endIndex?: number
}

interface ChatMsg {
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

interface RewindInfo {
  throughTurnId: string
  hiddenTurns: number
  hiddenMessageCount: number
  at?: string
}

interface PendingQuestion {
  questionId: string
  sessionId?: string
  text: string
  options: string[]
  status: 'pending' | 'answered' | 'withdrawn'
  answer?: string
  createdAt?: number
}

interface PendingApprovalCall {
  callId: string
  tool: string
  args: Record<string, unknown>
  decision: string
}

interface PendingApproval {
  approvalId: string
  assistantText?: string
  calls: PendingApprovalCall[]
  decisions?: Record<string, boolean>
  status?: string
}

interface DiagProgress {
  active: boolean
  code: string
  turnId: string
  percent: number
  status: string
  analysts: { name: string; label: string; status: string }[]
  tools: { name: string; status: string }[]
}

const messages = ref<ChatMsg[]>([])
const pendingQuestions = ref<PendingQuestion[]>([])
const pendingApproval = ref<PendingApproval | null>(null)
const approvalBusy = reactive<Record<string, boolean>>({})
const approvalCalls = computed(() =>
  (pendingApproval.value?.calls || []).filter(c => c.decision === 'ASK'))
const questionDrafts = reactive<Record<string, string>>({})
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
const archivedSessions = ref<{ sessionId: string; messageCount: number; updatedAt: string }[]>([])
const messageApi = useMessage()
const rewindBusy = ref(false)
const rewindInfo = ref<RewindInfo | null>(null)

const diagProgress = reactive<DiagProgress>({
  active: false,
  code: '',
  turnId: '',
  percent: 0,
  status: '',
  analysts: [],
  tools: [],
})

const examplePrompts = [
  '茅台怎么样', '宁德时代怎么样', '招商银行怎么样',
  '帮我设置投资画像', '推荐股票', '推荐消费股'
]

let diagEventSource: EventSource | null = null

// 离开页面即关流 — 否则 EventSource 持续向已卸载组件写入（泄漏 + 幽灵进度）
onUnmounted(() => {
  if (diagEventSource) { diagEventSource.close(); diagEventSource = null }
})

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
    const loaded = (chosen.messages || []).map((m: any) => ({
      role: m.role === 'user' ? 'user' : 'assistant',
      content: m.content || '',
      timestamp: Date.parse(m.at) || Date.now(),
      turnId: m.turnId || undefined,
      citations: Array.isArray(m.citations) ? m.citations : [],
      stop: m.stop,
      kind: m.kind,
      usable: m.usable,
    }))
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

function upsertApproval(data: any) {
  if (!data?.approvalId) return
  pendingApproval.value = {
    approvalId: String(data.approvalId),
    assistantText: data.assistantText || '',
    calls: Array.isArray(data.calls) ? data.calls : [],
    decisions: data.decisions && typeof data.decisions === 'object' ? data.decisions : {},
    status: data.status,
  }
}

async function decideApproval(call: PendingApprovalCall, granted: boolean) {
  const approval = pendingApproval.value
  if (!approval || approvalBusy[call.callId]) return
  approvalBusy[call.callId] = true
  try {
    if (!diagEventSource) startSessionProgress()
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
      upsertApproval(data.approval)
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

function formatArgs(args: unknown): string {
  try {
    const text = JSON.stringify(args || {})
    return text.length > 100 ? text.slice(0, 100) + '…' : text
  } catch {
    return ''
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

function upsertQuestion(data: any) {
  if (!data?.questionId) return
  const q: PendingQuestion = {
    questionId: String(data.questionId),
    sessionId: data.sessionId,
    text: String(data.text || ''),
    options: Array.isArray(data.options) ? data.options.map(String) : [],
    status: data.status === 'answered' ? 'answered'
      : data.status === 'withdrawn' ? 'withdrawn' : 'pending',
    answer: data.answer || '',
    createdAt: data.createdAt,
  }
  const i = pendingQuestions.value.findIndex(x => x.questionId === q.questionId)
  if (i >= 0) pendingQuestions.value[i] = { ...pendingQuestions.value[i], ...q }
  else pendingQuestions.value.push(q)
}

async function answerQuestion(q: PendingQuestion, preset?: string, continueTurn = false) {
  if (questionBusy[q.questionId]) return
  const answer = (preset ?? questionDrafts[q.questionId] ?? '').trim()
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
    if (data.question) upsertQuestion(data.question)
    delete questionDrafts[q.questionId]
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
    if (data.question) upsertQuestion(data.question)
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
    // 随 ChatResponse 一起退场 —— 诊断进度改由**会话事件流**提供（见 startSessionProgress）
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
    if (diagEventSource) { diagEventSource.close(); diagEventSource = null }

  } catch (err: any) {
    diagProgress.active = false
    if (diagEventSource) { diagEventSource.close(); diagEventSource = null }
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

/**
 * 订阅**会话事件流**（`/api/sessions/{id}/events`）显示进度。
 *
 * 旧实现订阅的是诊断专用 SSE（`/api/analysis/{code}/stream`），只有网页端能拿到，
 * 且 agent 模式下那条通道不走了 —— 诊断是 `deep_diagnosis` 工具，进度落在会话事件里。
 * 现在 Web 与 TUI 用同一条流。
 */
let lastEventSeq = 0

function startSessionProgress() {
  if (diagEventSource) { diagEventSource.close(); diagEventSource = null }

  diagProgress.active = true
  diagProgress.turnId = ''
  diagProgress.percent = 0
  diagProgress.status = '思考中…'
  diagProgress.analysts = []
  diagProgress.tools = []

  const sid = sessionId.value || 'main'
  const es = new EventSource(`/api/sessions/${encodeURIComponent(sid)}/events?after=${lastEventSeq}`)
  diagEventSource = es

  es.onmessage = (e) => {
    try {
      const env = JSON.parse(e.data)
      if (typeof env.seq === 'number') lastEventSeq = Math.max(lastEventSeq, env.seq)

      const eventTurn = env.data && typeof env.data.turnId === 'string' ? env.data.turnId : ''
      // turnId 分组：迟到的旧轮事件不能改写新一轮的进度/工具列表。
      if (eventTurn && diagProgress.turnId && eventTurn !== diagProgress.turnId) {
        if (!(env.type === 'turn_state' && env.data?.state === 'RUNNING')) return
        diagProgress.tools = []
        diagProgress.analysts = []
      }
      if (eventTurn) diagProgress.turnId = eventTurn

      switch (env.type) {
        case 'diagnosis_node': {
          // 诊断节点进度：progress 是 0–100，label 是节点名
          const d = env.data || {}
          if (typeof d.progress === 'number') diagProgress.percent = d.progress
          diagProgress.status = d.label || d.node || '诊断中…'
          if (d.node) {
            const i = diagProgress.analysts.findIndex((a: any) => a.name === d.node)
            const st = d.status === 'done' ? 'done' : d.status === 'start' ? 'running' : 'pending'
            if (i >= 0) diagProgress.analysts[i].status = st
            else diagProgress.analysts.push({ name: d.node, label: d.label || d.node, status: st })
          }
          break
        }
        case 'turn_state': {
          const st = env.data?.state
          if (st === 'RUNNING') diagProgress.status = '运行中…'
          else if (st === 'AWAITING_USER') {
            diagProgress.status = '等待你的答复'
            diagProgress.active = false
          } else if (st === 'IDLE') {
            diagProgress.percent = 100
            diagProgress.status = '完成'
            diagProgress.active = false
          }
          break
        }
        case 'tool_started': {
          const d = env.data || {}
          if (d.tool && !diagProgress.tools.some(t => t.name === d.tool)) {
            diagProgress.tools.push({ name: String(d.tool), status: 'running' })
          }
          break
        }
        case 'tool_finished': {
          const d = env.data || {}
          const tool = diagProgress.tools.find(t => t.name === d.tool)
          if (tool) tool.status = d.ok === true ? 'ok' : 'failed'
          break
        }
        case 'approval_requested': {
          upsertApproval(env.data || {})
          break
        }
        case 'approval_decided': {
          const d = env.data || {}
          const a = pendingApproval.value
          if (a && a.approvalId === d.approvalId) {
            a.decisions = { ...(a.decisions || {}), [d.callId]: d.granted === true }
          }
          break
        }
        case 'approval_resumed':
        case 'approval_expired': {
          pendingApproval.value = null
          break
        }
        case 'question_requested': {
          upsertQuestion(env.data || {})
          break
        }
        case 'question_answered': {
          const d = env.data || {}
          const existing = pendingQuestions.value.find(x => x.questionId === d.questionId)
          if (existing) {
            existing.status = 'answered'
            existing.answer = d.answer || ''
          } else {
            loadPendingQuestions()
          }
          break
        }
        case 'question_withdrawn': {
          const d = env.data || {}
          const existing = pendingQuestions.value.find(x => x.questionId === d.questionId)
          if (existing) existing.status = 'withdrawn'
          break
        }
        case 'context_rebuild': {
          // 上下文恢复是可见状态：不能静默丢历史，也不能无限重试。
          const d = env.data || {}
          if (d.state === 'required') diagProgress.status = '上下文待重建…'
          else if (d.state === 'rebuilding') {
            diagProgress.status = `重建上下文（第 ${d.attempt || 1} 次）…`
          } else if (d.state === 'completed') diagProgress.status = '上下文已重建'
          else if (d.state === 'failed') {
            diagProgress.status = d.exhausted ? '上下文重建失败，请开新会话' : '上下文重建失败'
          }
          break
        }
        case 'resync':
          // 服务端说"你落后了，重连" —— 带自己的 seq 重订阅即可
          lastEventSeq = env.data?.resumeAfter ?? lastEventSeq
          break
        default:
          break // message / tool_* 本版不渲染（Web 会重做）
      }
    } catch (_) { /* 单帧解析失败跳过，不断流 */ }
  }

  es.onerror = () => {
    // 后端没起来 / 断流：解锁输入并说清，而不是让页面永久卡住
    if (!diagProgress.active) return
    diagProgress.active = false
    diagProgress.status = '⚠️ 事件流中断（后端可能未启动）'
    es.close()
    diagEventSource = null
  }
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

async function permanentlyDelete(a: { sessionId: string }) {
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

async function restoreArchived(a: { sessionId: string }) {
  archivedRestoring.value = a.sessionId
  try {
    const res = await fetch(`/api/chat/session/restore?sessionId=${encodeURIComponent(a.sessionId)}`,
      { method: 'POST' })
    const data = await res.json().catch(() => ({}))
    if (!res.ok) throw new Error(data.reason || data.error || `HTTP ${res.status}`)
    if (diagEventSource) { diagEventSource.close(); diagEventSource = null }
    lastEventSeq = 0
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

function formatDate(value: string): string {
  if (!value) return ''
  const t = Date.parse(value)
  return Number.isNaN(t) ? value : new Date(t).toLocaleString('zh-CN')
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
    if (diagEventSource) { diagEventSource.close(); diagEventSource = null }
    lastEventSeq = 0
    diagProgress.active = false
    pendingQuestions.value = []
    pendingApproval.value = null
    Object.keys(questionDrafts).forEach(k => delete questionDrafts[k])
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

function formatTime(ts: number): string {
  return new Date(ts).toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })
}

function renderCitationContent(m: ChatMsg): string {
  let html = renderMarkdown(m.content)
  for (const c of m.citations || []) {
    if (!c.id) continue
    const marker = `[${c.id}]`
    const title = escapeHtml(c.title || c.id)
    const url = safeHttpUrl(c.url)
    const link = url
      ? `<a class="inline-cite" href="${escapeHtml(url)}" target="_blank" rel="noreferrer" title="${title}">${escapeHtml(marker)}</a>`
      : `<span class="inline-cite" title="${title}">${escapeHtml(marker)}</span>`
    html = html.split(marker).join(link)
  }
  return html
}

function escapeHtml(text: string): string {
  return String(text || '').replace(/&/g, '&amp;').replace(/</g, '&lt;')
    .replace(/>/g, '&gt;').replace(/"/g, '&quot;')
}

function renderMarkdown(text: string): string {
  if (!text) return ''
  // 先转义再上色 — LLM/用户文本经 v-html 直插，未转义即 XSS（DiagnosisPanel
  // 的 formatDebateHtml 早已这么做，此处曾是反面教材）
  text = text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
  return text
    .replace(/\*\*(.+?)\*\*/g, '<b>$1</b>').replace(/`(.+?)`/g, '<code>$1</code>')
    .replace(/\n/g, '<br>')
    .replace(/✅/g, '<span style="color:#18a058">✅</span>')
    .replace(/❌/g, '<span style="color:#d03050">❌</span>')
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
.chat-msg { display: flex; gap: 10px; max-width: 85%; animation: slideIn .3s ease-out; }
@keyframes slideIn { from { opacity: 0; transform: translateY(10px); } to { opacity: 1; transform: translateY(0); } }
.chat-msg.user { align-self: flex-end; flex-direction: row-reverse; }
.chat-msg.assistant { align-self: flex-start; }
.chat-avatar { width: 36px; height: 36px; border-radius: 50%; background: #333; display: flex; align-items: center; justify-content: center; font-size: 18px; flex-shrink: 0; }
.chat-bubble { padding: 12px 16px; border-radius: 12px; font-size: 14px; line-height: 1.7; max-width: 100%; overflow-wrap: break-word; }
.chat-msg.user .chat-bubble { background: #2080f0; color: #fff; border-bottom-right-radius: 4px; }
.chat-msg.assistant .chat-bubble { background: #2a2a3e; color: #ddd; border-bottom-left-radius: 4px; }
.chat-timestamp { font-size: 11px; color: #888; margin-bottom: 4px; }
.inline-cite { color: #6ca8ff; text-decoration: none; font-size: .85em; font-weight: 600; }
.inline-cite:hover { text-decoration: underline; }
.chat-bubble.thinking { padding: 16px 24px; display: flex; align-items: center; gap: 8px; }
.thinking-text { font-size: 13px; color: #888; }
.chat-incomplete { margin-top: 8px; font-size: 12px; color: #e0a020; }
.chat-actions { margin-top: 8px; display: flex; justify-content: flex-end; }
.rewind-banner {
  display: flex; flex-wrap: wrap; gap: 8px; align-items: center;
  padding: 8px 12px; border: 1px solid #a08040; border-radius: 6px;
  background: rgba(160, 128, 64, 0.08); font-size: 12px;
}
.rewind-warning { color: #999; }
.chat-sources { margin-top: 8px; display: flex; flex-wrap: wrap; gap: 6px; align-items: center; }
.sources-label { font-size: 12px; color: #888; }
.source-link { font-size: 12px; color: #6ca8ff; text-decoration: none; max-width: 320px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.source-id { color: #aaa; margin-right: 2px; }
.source-meta { color: #888; margin-left: 4px; font-size: 11px; }
.source-link:hover { text-decoration: underline; }
.dot { animation: blink 1.4s infinite; margin: 0 2px; color: #888; font-size: 20px; }
.dot:nth-child(2) { animation-delay: .2s; }
.dot:nth-child(3) { animation-delay: .4s; }
@keyframes blink { 0%,60%,100% { opacity: .2; } 30% { opacity: 1; } }

/* 诊断进度条（独立于对话消息） */
.diag-progress-bar {
  padding: 12px 16px;
  background: #1e1e32;
  border-top: 1px solid #333;
  border-bottom: 1px solid #333;
}
.progress-header { display: flex; align-items: center; gap: 8px; margin-bottom: 8px; font-size: 13px; }
.progress-icon { font-size: 16px; }
.progress-status { flex: 1; color: #aaa; }
.progress-percent { color: #2080f0; font-weight: 600; }
.progress-track { height: 4px; background: #444; border-radius: 2px; overflow: hidden; }
.progress-fill { height: 100%; background: #2080f0; border-radius: 2px; transition: width .3s ease; }
.progress-analysts { margin-top: 8px; display: flex; flex-wrap: wrap; gap: 4px; }
.pa-item { display: flex; align-items: center; gap: 4px; padding: 3px 8px; background: #2a2a42; border-radius: 4px; font-size: 12px; }
.pa-item.done { color: #18a058; }
.pa-item.running { color: #2080f0; animation: pulse 1.5s ease-in-out infinite; }
@keyframes pulse { 0%,100% { opacity: 1; } 50% { opacity: .6; } }

/* 归档箱 */
.archive-empty { color: #888; font-size: 13px; padding: 16px 0; text-align: center; }
.archive-list { display: flex; flex-direction: column; gap: 8px; max-height: 55vh; overflow-y: auto; }
.archive-row { display: flex; align-items: center; gap: 10px; padding: 10px; background: #2a2a3e; border-radius: 6px; }
.archive-main { flex: 1; min-width: 0; }
.archive-id { color: #ddd; font-family: monospace; font-size: 12px; overflow: hidden; text-overflow: ellipsis; }
.archive-meta { color: #888; font-size: 11px; margin-top: 3px; }
.archive-actions { display: flex; align-items: center; gap: 6px; flex-shrink: 0; }

/* HITL 审批卡 */
.approval-card {
  border: 1px solid #6a4a2a; border-left: 3px solid #f0a020; background: #2b2620;
  border-radius: 8px; padding: 12px 14px;
}
.approval-head { display: flex; align-items: center; gap: 8px; margin-bottom: 8px; }
.approval-icon { font-size: 16px; }
.approval-label { color: #f0a020; font-weight: 600; font-size: 12px; }
.approval-id { margin-left: auto; color: #777; font-family: monospace; font-size: 10px; }
.approval-text { color: #ddd; font-size: 13px; line-height: 1.6; margin-bottom: 8px; }
.approval-row { display: flex; align-items: center; gap: 8px; padding: 8px 0; border-top: 1px solid #40382e; }
.approval-tool { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 3px; }
.approval-tool .mono { color: #6ca8ff; font-family: monospace; font-size: 12px; }
.approval-args { color: #888; font-size: 11px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.approval-actions { display: flex; gap: 4px; flex-shrink: 0; }

/* 独立用户问题 */
.question-cards { display: flex; flex-direction: column; gap: 10px; padding: 0 4px; }
.question-card {
  background: #25253a; border: 1px solid #4a4a72; border-left: 3px solid #f0a020;
  border-radius: 8px; padding: 12px 14px;
}
.question-head { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.question-icon { font-size: 16px; }
.question-label { color: #f0a020; font-weight: 600; font-size: 12px; }
.question-id { margin-left: auto; color: #666; font-family: monospace; font-size: 10px; }
.question-text { color: #ddd; font-size: 14px; line-height: 1.6; margin-bottom: 10px; }
.question-options { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 8px; }
.question-answer-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.question-answer-row :deep(.n-input) { flex: 1; min-width: 160px; }
.question-answered { color: #18a058; font-size: 13px; margin-top: 4px; }

/* 推荐卡片 */
.rec-cards { display: flex; flex-direction: column; gap: 8px; margin: 8px 0; }
.rec-card { background: #333; border-radius: 8px; padding: 12px; cursor: pointer; transition: background .2s; border: 1px solid #444; }
.rec-card:hover { background: #3a3a4e; }
.rec-header { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.rec-code { font-weight: 600; color: #2080f0; font-family: monospace; }
.rec-name { flex: 1; color: #ddd; }
.rec-score { color: #f0a020; font-weight: 600; font-size: 13px; }
.rec-reason { font-size: 12px; color: #888; margin-bottom: 8px; }

.chat-empty { flex: 1; display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 12px; color: #888; }
.empty-icon { font-size: 48px; opacity: .5; }
.empty-title { font-size: 18px; font-weight: 600; color: #aaa; }
.empty-desc { font-size: 13px; }
.quick-actions { display: flex; gap: 8px; margin-top: 16px; }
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
