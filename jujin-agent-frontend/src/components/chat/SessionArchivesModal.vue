<template>
  <NModal :show="show" preset="card" title="归档箱" style="max-width:560px"
    @update:show="emit('update:show', $event)">
    <div v-if="loading" class="archive-empty">读取中…</div>
    <div v-else-if="!sessions.length" class="archive-empty">还没有归档会话</div>
    <div v-else class="archive-list">
      <div v-for="a in sessions" :key="a.sessionId" class="archive-row">
        <div class="archive-main">
          <div class="archive-id">{{ a.sessionId }}</div>
          <div class="archive-meta">
            {{ a.messageCount }} 条消息 · {{ formatDate(a.updatedAt) }}
          </div>
        </div>
        <div class="archive-actions">
          <NButton size="tiny" type="primary" :loading="restoring === a.sessionId"
            :disabled="restoring === a.sessionId"
            @click="emit('restore', a)">恢复</NButton>
          <NButton size="tiny" type="error" quaternary
            :loading="restoring === a.sessionId"
            :disabled="restoring === a.sessionId"
            @click="emit('delete', a)">永久删除</NButton>
        </div>
      </div>
    </div>
  </NModal>
</template>

<script setup lang="ts">
import { NButton, NModal } from 'naive-ui'
import { formatDate } from '../../utils/chatFormat'

export interface ArchivedSession {
  sessionId: string
  messageCount: number
  updatedAt: string
}

defineProps<{
  show: boolean
  sessions: ArchivedSession[]
  loading: boolean
  restoring: string
}>()

const emit = defineEmits<{
  'update:show': [value: boolean]
  restore: [session: ArchivedSession]
  delete: [session: ArchivedSession]
}>()
</script>

<style scoped>
.archive-empty { color: #888; font-size: 13px; padding: 16px 0; text-align: center; }
.archive-list { display: flex; flex-direction: column; gap: 8px; max-height: 55vh; overflow-y: auto; }
.archive-row { display: flex; align-items: center; gap: 10px; padding: 10px; background: #2a2a3e; border-radius: 6px; }
.archive-main { flex: 1; min-width: 0; }
.archive-id { color: #ddd; font-family: monospace; font-size: 12px; overflow: hidden; text-overflow: ellipsis; }
.archive-meta { color: #888; font-size: 11px; margin-top: 3px; }
.archive-actions { display: flex; align-items: center; gap: 6px; flex-shrink: 0; }
</style>
