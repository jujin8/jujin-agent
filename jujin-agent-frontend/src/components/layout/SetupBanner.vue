<template>
  <div v-if="visible" class="setup-banner" :class="tone">
    <span class="dot"></span>
    <span class="text">{{ text }}</span>
    <router-link v-if="actionTo" :to="actionTo">
      <NButton size="tiny" secondary>{{ actionText }}</NButton>
    </router-link>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { useRoute } from 'vue-router'
import { NButton } from 'naive-ui'
import { useSetupStore } from '../../stores/setup'

const setup = useSetupStore()
const route = useRoute()

const visible = computed(() =>
  route.path !== '/setup' && !setup.unavailable && setup.status != null
  && (setup.setupRequired || setup.attention === 'invalid_key'
    || setup.attention === 'insufficient_balance' || setup.attention === 'rate_limited'
    || setup.attention === 'unreachable' || setup.status.data.backfill.running))

const tone = computed(() => {
  if (setup.setupRequired) return 'warn'
  if (['invalid_key', 'insufficient_balance', 'rate_limited', 'unreachable'].includes(setup.attention)) {
    return 'warn'
  }
  return 'info'
})

const text = computed(() => {
  if (setup.setupRequired) return '模型未连接 · 去设置后即可对话'
  if (setup.attention === 'invalid_key') return '模型 Key 无效 · 检查配置'
  if (setup.attention === 'insufficient_balance') return '模型账户余额不足 · 检查配置'
  if (setup.attention === 'rate_limited') return '模型请求被限流 · 检查配置'
  if (setup.attention === 'unreachable') return '模型网关暂时不可达 · 检查配置'
  const b = setup.status?.data.backfill
  if (b?.running) return `数据回填中 ${b.percent}%${b.currentWindow ? ' · ' + b.currentWindow : ''}`
  return ''
})

const actionTo = computed(() => {
  if (setup.setupRequired) return '/setup'
  if (setup.attention !== 'none' && setup.attention !== 'unverified') return '/setup'
  if (setup.status?.data.backfill.running) return '/data'
  return ''
})

const actionText = computed(() => {
  if (setup.setupRequired) return '去设置'
  if (setup.attention !== 'none' && setup.attention !== 'unverified') return '去设置'
  return '查看数据'
})

onMounted(() => { setup.load() })
</script>

<style scoped>
.setup-banner {
  display: flex; align-items: center; gap: 8px;
  padding: 5px 14px; font-size: 12px;
  border-bottom: 1px solid #2a2a3e; background: #15151f; color: #bbb;
}
.setup-banner.warn { background: #2a1d12; border-bottom-color: #6b4a20; color: #e0b070; }
.setup-banner.info { background: #121c2a; border-bottom-color: #24405e; color: #8ab4e0; }
.setup-banner .dot { width: 7px; height: 7px; border-radius: 50%; background: currentColor; flex-shrink: 0; }
.setup-banner .text { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
:global(.light-mode) .setup-banner { background: #f7f7f7; border-bottom-color: #ccc; color: #333; }
:global(.light-mode) .setup-banner.warn { background: #fff4e5; border-bottom-color: #d0a060; color: #6b4a20; }
:global(.light-mode) .setup-banner.info { background: #eef5ff; border-bottom-color: #a0c0e0; color: #24405e; }
</style>
