<template>
  <details v-if="tools.length" class="tool-timeline" :open="open" @toggle="onToggle">
    <summary class="tool-summary">执行过程 · {{ tools.length }} 步</summary>
    <div class="tool-steps">
      <div v-for="(t, i) in tools" :key="`${t.name}-${i}`" class="tool-step" :class="t.status">
        <span class="step-icon">{{ icon(t.status) }}</span>
        <span class="step-name">{{ t.name }}</span>
        <span v-if="duration(t)" class="step-duration">{{ duration(t) }}</span>
        <span v-if="t.status === 'failed' && t.error"
              class="step-error"
              :title="t.error">{{ t.error }}</span>
      </div>
    </div>
  </details>
</template>

<script setup lang="ts">
import { ref, watch } from 'vue'
import type { ToolStep } from '../../utils/chatState'

const props = defineProps<{
  tools: ToolStep[]
  /** live=true 时默认展开；轮次结束后默认收起（用户手动展开/收起不被覆盖）。 */
  live?: boolean
}>()

const open = ref(props.live === true)
watch(() => props.live, (v) => { open.value = v === true })

function onToggle(e: Event) {
  const target = e.target as HTMLDetailsElement | null
  if (target) open.value = target.open
}

function icon(status: ToolStep['status']) {
  return status === 'ok' ? '✅' : status === 'failed' ? '❌' : '⏳'
}

function duration(t: ToolStep) {
  if (typeof t.elapsedMs !== 'number' || !Number.isFinite(t.elapsedMs)) return ''
  if (t.status === 'running') return ''
  return (t.elapsedMs / 1000).toFixed(1) + 's'
}
</script>

<style scoped>
.tool-timeline {
  margin-top: 8px;
  font-size: 12px;
  color: #aaa;
  border: 1px solid #3a3a52;
  border-radius: 6px;
  background: rgba(32, 128, 240, 0.04);
  padding: 6px 10px;
  max-width: 100%;
}
.tool-summary {
  cursor: pointer;
  color: #9aa4b2;
  user-select: none;
  padding: 2px 0;
  list-style: none;
}
.tool-summary::-webkit-details-marker { display: none; }
.tool-summary::before { content: '▸ '; color: #777; }
.tool-timeline[open] .tool-summary::before { content: '▾ '; }
.tool-steps { margin-top: 6px; display: flex; flex-direction: column; gap: 4px; }
.tool-step {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 6px;
  min-width: 0;
}
.step-icon { flex: 0 0 auto; }
.step-name {
  color: #ccc;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  word-break: break-all;
}
.step-duration {
  color: #888;
  font-variant-numeric: tabular-nums;
  flex: 0 0 auto;
}
.step-error {
  color: #d03050;
  flex: 1 1 160px;
  min-width: 0;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.tool-step.running .step-name { color: #2080f0; }
</style>
