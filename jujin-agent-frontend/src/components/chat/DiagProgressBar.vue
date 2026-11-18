<template>
  <div v-if="progress.active" class="diag-progress-bar">
    <div class="progress-header">
      <span class="progress-icon">🔍</span>
      <span class="progress-status">{{ progress.status || '诊断中...' }}</span>
      <span class="progress-percent">{{ progress.percent }}%</span>
    </div>
    <div class="progress-track">
      <div class="progress-fill" :style="{ width: progress.percent + '%' }"></div>
    </div>
    <div v-if="progress.tools.length" class="progress-tools">
      <span v-for="t in progress.tools" :key="t.name" class="pt-item" :class="t.status">
        {{ t.status === 'ok' ? '✅' : t.status === 'failed' ? '❌' : '⏳' }}
        {{ t.name }}
      </span>
    </div>
    <div v-if="progress.analysts.length" class="progress-analysts">
      <div v-for="a in progress.analysts" :key="a.name" :class="['pa-item', a.status]">
        <span>{{ a.status === 'done' ? '✅' : a.status === 'running' ? '⏳' : '⏸️' }}</span>
        <span>{{ a.label }}</span>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import type { DiagProgress } from '../../utils/chatState'

defineProps<{ progress: DiagProgress }>()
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
.progress-percent { color: #2080f0; font-weight: 600; }
.progress-track { height: 4px; background: #444; border-radius: 2px; overflow: hidden; }
.progress-fill { height: 100%; background: #2080f0; border-radius: 2px; transition: width .3s ease; }
.progress-analysts { margin-top: 8px; display: flex; flex-wrap: wrap; gap: 4px; }
.pa-item { display: flex; align-items: center; gap: 4px; padding: 3px 8px; background: #2a2a42; border-radius: 4px; font-size: 12px; }
.pa-item.done { color: #18a058; }
.pa-item.running { color: #2080f0; animation: pulse 1.5s ease-in-out infinite; }
@keyframes pulse { 0%,100% { opacity: 1; } 50% { opacity: .6; } }
</style>
