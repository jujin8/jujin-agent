<template>
  <div v-if="approval" class="approval-card">
    <div class="approval-head">
      <span class="approval-icon">🔐</span>
      <span class="approval-label">工具审批</span>
      <span class="approval-id">{{ approval.approvalId.slice(0, 10) }}</span>
    </div>
    <div v-if="approval.assistantText" class="approval-text">
      {{ approval.assistantText }}
    </div>
    <div v-for="c in askCalls" :key="c.callId" class="approval-row">
      <div class="approval-tool">
        <span class="mono">{{ c.tool }}</span>
        <span class="approval-args" :title="formatArgs(c.args)">{{ formatArgs(c.args) }}</span>
      </div>
      <div class="approval-actions">
        <NButton size="tiny" type="primary" :loading="busy[c.callId]"
          :disabled="busy[c.callId]"
          @click="emit('decide', c, true)">允许</NButton>
        <NButton size="tiny" type="error" quaternary :loading="busy[c.callId]"
          :disabled="busy[c.callId]"
          @click="emit('decide', c, false)">拒绝</NButton>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { NButton } from 'naive-ui'
import { formatArgs } from '../../utils/chatFormat'
import type { PendingApproval, PendingApprovalCall } from '../../utils/chatState'

const props = defineProps<{
  approval: PendingApproval | null
  busy: Record<string, boolean>
}>()

const emit = defineEmits<{
  decide: [call: PendingApprovalCall, granted: boolean]
}>()

/** 只展示仍待决策（ASK）的调用：已决策的留在 calls 里，再点一次会重复提交。 */
const askCalls = computed(() =>
  (props.approval?.calls || []).filter(c =>
    c.decision === 'ASK' && !(c.callId in (props.approval?.decisions || {}))))
</script>

<style scoped>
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
</style>
