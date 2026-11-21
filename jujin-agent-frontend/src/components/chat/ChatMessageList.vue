<template>
  <div class="message-list">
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
          <div v-for="rec in m.recommendations" :key="rec.code" class="rec-card" @click="emit('quickSend', rec.code)">
            <div class="rec-header">
              <span class="rec-code">{{ rec.code }}</span>
              <span class="rec-name">{{ rec.name }}</span>
              <span class="rec-score">{{ rec.score }}分</span>
            </div>
            <div class="rec-reason">{{ rec.reason }}</div>
            <NButton size="tiny" @click.stop="emit('quickSend', rec.code + '怎么样')">诊股</NButton>
          </div>
        </div>

        <!-- 普通文本内容 -->
        <div v-if="m.content" :class="['chat-content', { streaming: m.streaming }]" v-html="renderCitationContent(m.content, m.citations)" />
        <div v-if="m.incomplete" class="chat-incomplete">
          回答达到长度上限，可继续追问以补全。
        </div>
        <ToolTimeline v-if="m.role === 'assistant' && m.tools?.length" :tools="m.tools" />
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
        <div v-if="m.role === 'assistant' && m.turnId && m.content" class="chat-actions">
          <NButton text size="tiny" :disabled="rewindBusy || thinking || diagActive" @click="emit('rewind', m, i)">
            ↩ 从此处重问
          </NButton>
        </div>
      </div>
    </div>

    <!-- Typing indicator：只在最后一条 assistant 还没有任何正文时显示 -->
    <div v-if="thinking && lastAssistantEmpty" class="chat-msg assistant">
      <div class="chat-avatar">🤖</div>
      <div class="chat-bubble thinking">
        <span class="dot">●</span><span class="dot">●</span><span class="dot">●</span>
        <span class="thinking-text">{{ status || 'AI思考中...' }}</span>
      </div>
    </div>

    <!-- Empty state -->
    <div v-if="!messages.length && !thinking && !diagActive" class="chat-empty">
      <div class="empty-icon">💬</div>
      <div class="empty-title">开始对话</div>
      <div class="empty-desc">可以问我关于股票的任何问题</div>
      <div class="quick-actions">
        <NButton size="small" @click="emit('quickSend', '茅台怎么样')">茅台怎么样</NButton>
        <NButton size="small" @click="emit('quickSend', '帮我设置投资画像')">设置画像</NButton>
        <NButton size="small" @click="emit('quickSend', '推荐股票')">推荐股票</NButton>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { NButton } from 'naive-ui'
import ToolTimeline from './ToolTimeline.vue'
import { renderCitationContent } from '../../utils/markdown'
import { safeHttpUrl } from '../../utils/url'
import { formatTime } from '../../utils/chatFormat'
import type { ChatMsg, RewindInfo } from '../../utils/chatState'

const props = defineProps<{
  messages: ChatMsg[]
  rewindInfo: RewindInfo | null
  thinking: boolean
  diagActive: boolean
  rewindBusy: boolean
  /** 事件流给的阶段文案（优先于默认“AI思考中...”）。 */
  status?: string
}>()

/** 最后一条消息是空 assistant → 显示打字动画；一旦有正文就交给流式光标。 */
const lastAssistantEmpty = computed(() => {
  const last = props.messages[props.messages.length - 1]
  return !!last && last.role === 'assistant' && !last.content.trim()
})

const emit = defineEmits<{
  quickSend: [text: string]
  rewind: [msg: ChatMsg, index: number]
}>()
</script>

<style scoped>
.message-list { display: flex; flex-direction: column; gap: 16px; }
.chat-msg { display: flex; gap: 10px; max-width: 85%; animation: slideIn .3s ease-out; }
@keyframes slideIn { from { opacity: 0; transform: translateY(10px); } to { opacity: 1; transform: translateY(0); } }
.chat-msg.user { align-self: flex-end; flex-direction: row-reverse; }
.chat-msg.assistant { align-self: flex-start; }
.chat-avatar { width: 36px; height: 36px; border-radius: 50%; background: #333; display: flex; align-items: center; justify-content: center; font-size: 18px; flex-shrink: 0; }
.chat-bubble { padding: 12px 16px; border-radius: 12px; font-size: 14px; line-height: 1.7; max-width: 100%; overflow-wrap: break-word; }
.chat-msg.user .chat-bubble { background: #2080f0; color: #fff; border-bottom-right-radius: 4px; }
.chat-msg.assistant .chat-bubble { background: #2a2a3e; color: #ddd; border-bottom-left-radius: 4px; }
.chat-timestamp { font-size: 11px; color: #888; margin-bottom: 4px; }
.chat-bubble.thinking { padding: 16px 24px; display: flex; align-items: center; gap: 8px; }
.thinking-text { font-size: 13px; color: #888; }
.chat-content.streaming::after {
  content: '▍';
  margin-left: 2px;
  color: #2080f0;
  animation: cursorBlink .9s steps(1) infinite;
}
@keyframes cursorBlink { 0%, 50% { opacity: 1; } 50.01%, 100% { opacity: 0; } }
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
.source-id { color: #aaa; margin-right: 2px; }
.source-meta { color: #888; margin-left: 4px; font-size: 11px; }
.dot { animation: blink 1.4s infinite; margin: 0 2px; color: #888; font-size: 20px; }
.dot:nth-child(2) { animation-delay: .2s; }
.dot:nth-child(3) { animation-delay: .4s; }
@keyframes blink { 0%,60%,100% { opacity: .2; } 30% { opacity: 1; } }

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
</style>
