import { defineStore } from 'pinia'
import { ref } from 'vue'
import { apiUrl } from '../api/client'

let eventSource: EventSource | null = null
let reconnectTimer: ReturnType<typeof setTimeout> | null = null
let reconnectDelayMs = 10_000

function clearReconnect() {
  if (reconnectTimer !== null) {
    clearTimeout(reconnectTimer)
    reconnectTimer = null
  }
}

export const useNotificationStore = defineStore('notification', () => {
  const notifications = ref<{ type: string; message: string; time: number }[]>([])

  function connectEvents() {
    clearReconnect()
    if (eventSource) eventSource.close()
    // apiUrl 会把本地 /api 映射到 cloud 的 /bff/v1，不能把 /api 写死绕过宿主映射。
    const es = new EventSource(apiUrl('/api/events/stream'))
    eventSource = es
    const isCurrent = () => eventSource === es
    es.onopen = () => {
      if (isCurrent()) reconnectDelayMs = 10_000
    }
    es.onmessage = (e) => {
      if (!isCurrent()) return
      try {
        const evt = JSON.parse(e.data)
        let message = ''
        if (evt.type === 'collect:progress')
          message = `采集进度: ${evt.code} (${evt.current}/${evt.total})`
        else if (evt.type === 'collect:done')
          message = `采集完成: ${evt.collected} 条`
        else if (evt.type === 'analysis:done')
          message = `${evt.code} 诊断完成: ${evt.decision} (${evt.confidence}%)`
        else if (evt.type === 'analysis:failed')
          message = `${evt.code} 诊断失败: ${evt.error}`
        else if (evt.type === 'collect:failed')
          message = `采集失败: ${evt.error || evt.message || ''}`
        else return
        notifications.value.unshift({ type: evt.type, message, time: Date.now() })
        if (notifications.value.length > 10) notifications.value.pop()
      } catch (_) {}
    }
    es.onerror = () => {
      // 旧连接/已被替换的连接触发的 error 不能再调度重连（否则连接与定时器叠加）。
      if (!isCurrent()) return
      es.close()
      eventSource = null
      if (reconnectTimer !== null) return
      // 指数退避重连（10s 起步、5min 封顶）— 后端长时间缺席时不再 10s 固定死循环
      const delay = reconnectDelayMs
      reconnectDelayMs = Math.min(reconnectDelayMs * 2, 300_000)
      reconnectTimer = setTimeout(() => {
        reconnectTimer = null
        connectEvents()
      }, delay)
    }
  }

  return { notifications, connectEvents }
})
