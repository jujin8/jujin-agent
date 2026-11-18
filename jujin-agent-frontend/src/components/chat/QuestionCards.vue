<template>
  <div v-if="questions.length" class="question-cards">
    <div v-for="q in questions" :key="q.questionId" class="question-card">
      <div class="question-head">
        <span class="question-icon">❓</span>
        <span class="question-label">需要你确认</span>
        <span class="question-id">{{ q.questionId.slice(0, 10) }}</span>
      </div>
      <div class="question-text">{{ q.text }}</div>
      <div v-if="q.status === 'pending'">
        <div v-if="q.options?.length" class="question-options">
          <NButton v-for="opt in q.options" :key="opt" size="tiny" secondary
            :disabled="busy[q.questionId]"
            @click="emit('answer', q, opt, false)">
            {{ opt }}
          </NButton>
        </div>
        <div class="question-answer-row">
          <NInput v-model:value="drafts[q.questionId]" size="small"
            placeholder="输入回答，或点上面的选项" :disabled="busy[q.questionId]" />
          <NButton size="small" type="primary" :loading="busy[q.questionId]"
            :disabled="!drafts[q.questionId]?.trim()"
            @click="answerTyped(q, false)">回答</NButton>
          <NButton size="small" secondary :loading="busy[q.questionId]"
            :disabled="!drafts[q.questionId]?.trim()"
            @click="answerTyped(q, true)">回答并继续</NButton>
          <NButton size="small" text :disabled="busy[q.questionId]"
            @click="emit('withdraw', q)">忽略</NButton>
        </div>
      </div>
      <div v-else-if="q.status === 'answered'" class="question-answered">
        ✅ 已回答：{{ q.answer }}
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { reactive } from 'vue'
import { NButton, NInput } from 'naive-ui'
import type { PendingQuestion } from '../../utils/chatState'

defineProps<{
  questions: PendingQuestion[]
  busy: Record<string, boolean>
}>()

const emit = defineEmits<{
  answer: [question: PendingQuestion, text: string, continueTurn: boolean]
  withdraw: [question: PendingQuestion]
}>()

/** 草稿只是面板内的输入态：随组件生命周期存在，不参与会话状态。 */
const drafts = reactive<Record<string, string>>({})

function answerTyped(q: PendingQuestion, continueTurn: boolean) {
  const text = (drafts[q.questionId] ?? '').trim()
  if (!text) return
  delete drafts[q.questionId]
  emit('answer', q, text, continueTurn)
}
</script>

<style scoped>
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
</style>
