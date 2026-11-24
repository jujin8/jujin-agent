import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { api, ApiError } from '../api/client'
import type { SetupStatus } from '../api/generated'

/**
 * 首启 setup 状态。
 *
 * 失败必须 fail-open：状态接口超时/500 时隐藏 setup UI、不拦截发送；
 * 只有明确拿到 `llm.configured=false` 才在聊天入口提示“先连接模型”。
 */
export const useSetupStore = defineStore('setup', () => {
  const status = ref<SetupStatus | null>(null)
  const loaded = ref(false)
  const unavailable = ref(false)
  const loading = ref(false)
  const error = ref('')

  const configured = computed(() => status.value?.llm.configured === true)
  const setupRequired = computed(() => status.value?.setupRequired === true)
  const attention = computed(() => status.value?.llm.attention ?? '')
  const nextStep = computed(() => status.value?.nextStep ?? '')

  let inflight: Promise<void> | null = null
  let inflightProbe = false

  /** 默认只读缓存；setup 页首次加载/手动刷新才传 probe=true。 */
  async function load(opts: { probe?: boolean } = {}) {
    // 并发调用共享同一个请求；probe 请求在普通请求之后再补一次，
    // 避免 App 首启条与 /setup 同时挂载时把健康探测吞掉。
    if (inflight) {
      await inflight
      if (!opts.probe || inflightProbe) return
    }
    const probe = opts.probe === true
    loading.value = true
    error.value = ''
    inflightProbe = probe
    inflight = (async () => {
      try {
        const path = probe ? '/api/setup/status?probe=1' : '/api/setup/status'
        status.value = await api.get<SetupStatus>(path)
        unavailable.value = false
      } catch (e: any) {
        if (e instanceof ApiError && e.status === 404) {
          // cloud 或旧后端：这是“不适用”，不是错误。
          status.value = null
          unavailable.value = true
          error.value = ''
        } else {
          // fail-open：不展示“需要设置”，也不阻止聊天。
          status.value = null
          error.value = e?.message || '读取模型状态失败'
        }
      } finally {
        loaded.value = true
        loading.value = false
        inflight = null
      }
    })()
    await inflight
  }

  return {
    status, loaded, unavailable, loading, error,
    configured, setupRequired, attention, nextStep, load,
  }
})
