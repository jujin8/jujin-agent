import { defineStore } from 'pinia'
import { ref } from 'vue'

const apiBase = '/api'
let eventSource: EventSource | null = null
let reconnectDelayMs = 10_000

export const useNotificationStore = defineStore('notification', () => {
  const notifications = ref<{ type: string; message: string; time: number }[]>([])

  function connectEvents() {
    if (eventSource) eventSource.close()
    eventSource = new EventSource(`${apiBase}/events/stream`)
    eventSource.onopen = () => { reconnectDelayMs = 10_000 }
    eventSource.onmessage = (e) => {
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
    eventSource.onerror = () => {
      // 指数退避重连（10s 起步、5min 封顶）— 后端长时间缺席时不再 10s 固定死循环
      eventSource?.close()
      eventSource = null
      setTimeout(connectEvents, reconnectDelayMs)
      reconnectDelayMs = Math.min(reconnectDelayMs * 2, 300_000)
    }
  }

  return { notifications, connectEvents }
})
