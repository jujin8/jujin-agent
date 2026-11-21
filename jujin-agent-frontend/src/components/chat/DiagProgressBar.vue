<template>
  <div v-if="progress.active" class="diag-progress-bar">
    <div class="progress-header">
      <span class="progress-icon">🔍</span>
      <span class="progress-status">{{ progress.status || '思考中...' }}</span>
      <span class="progress-elapsed">已等待 {{ elapsed }}s</span>
      <span v-if="progress.percent > 0" class="progress-percent">{{ progress.percent }}%</span>
    </div>
    <div class="progress-track">
      <div v-if="progress.percent > 0"
           class="progress-fill"
           :style="{ width: progress.percent + '%' }"></div>
      <!-- 没有真实百分比时用不确定态，不伪造成 0% -->
      <div v-else class="progress-fill indeterminate"></div>
    </div>
    <ToolTimeline :tools="progress.tools" live />
    <div v-if="progress.analysts.length" class="progress-analysts">
      <div v-for="a in progress.analysts" :key="a.name" :class="['pa-item', a.status]">
        <span>{{ a.status === 'done' ? '✅' : a.status === 'running' ? '⏳' : '⏸️' }}</span>
        <span>{{ a.label }}</span>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { onUnmounted, ref, watch } from 'vue'
import ToolTimeline from './ToolTimeline.vue'
import type { DiagProgress } from '../../utils/chatState'

const props = defineProps<{ progress: DiagProgress }>()

/** 本地秒表：用 startedAt 算，不依赖事件到达频率。 */
const elapsed = ref(0)
let timer: ReturnType<typeof setInterval> | null = null

function tick() {
  elapsed.value = props.progress.startedAt > 0
    ? Math.max(0, Math.floor((Date.now() - props.progress.startedAt) / 1000))
    : 0
}

function stopTimer() {
  if (timer !== null) {
    clearInterval(timer)
    timer = null
  }
}

function syncTimer() {
  stopTimer()
  if (!props.progress.active) return
  tick()
  timer = setInterval(tick, 1000)
}

watch(() => props.progress.active, syncTimer, { immediate: true })
watch(() => props.progress.startedAt, () => { if (props.progress.active) tick() })
onUnmounted(stopTimer)
</script>

<style scoped>
.diag-progress-bar {
  padding: 12px 16px;
  background: #1e1e32;
  border-top: 1px solid #333;
  border-bottom: 1px solid #333;
}
.progress-header { display: flex; align-items: center; gap: 8px; margin-bottom: 8px; font-size: 13px; }
.progress-icon { font-size: 16px; }
.progress-status { flex: 1; color: #aaa; }
.progress-elapsed { color: #888; font-size: 12px; font-variant-numeric: tabular-nums; }
.progress-percent { color: #2080f0; font-weight: 600; }
.progress-track { height: 4px; background: #444; border-radius: 2px; overflow: hidden; position: relative; }
.progress-fill { height: 100%; background: #2080f0; border-radius: 2px; transition: width .3s ease; }
.progress-fill.indeterminate {
  width: 35%;
  animation: indeterminate 1.2s ease-in-out infinite;
}
@keyframes indeterminate {
  0% { margin-left: -35%; }
  100% { margin-left: 100%; }
}
.progress-analysts { margin-top: 8px; display: flex; flex-wrap: wrap; gap: 4px; }
.pa-item { display: flex; align-items: center; gap: 4px; padding: 3px 8px; background: #2a2a42; border-radius: 4px; font-size: 12px; }
.pa-item.done { color: #18a058; }
.pa-item.running { color: #2080f0; animation: pulse 1.5s ease-in-out infinite; }
@keyframes pulse { 0%,100% { opacity: 1; } 50% { opacity: .6; } }
</style>
