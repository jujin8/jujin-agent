import { defineStore } from 'pinia'
import { ref } from 'vue'
import { api, apiUrl, getApiHost } from '../api/client'

let eventSource: EventSource | null = null
let activeStream: { close(): void } | null = null
let reconnectTimer: ReturnType<typeof setTimeout> | null = null
let reconnectDelayMs = 10_000
let connectionSeq = 0
let reconnectHook: (() => void) | null = null

function clearReconnect() {
  if (reconnectTimer !== null) {
    clearTimeout(reconnectTimer)
    reconnectTimer = null
  }
}

function scheduleReconnect(expectedSeq: number) {
  if (expectedSeq !== connectionSeq || reconnectTimer !== null) return
  const delay = reconnectDelayMs
  reconnectDelayMs = Math.min(reconnectDelayMs * 2, 300_000)
  reconnectTimer = setTimeout(() => {
    reconnectTimer = null
    if (expectedSeq === connectionSeq) reconnectHook?.()
  }, delay)
}

function closeConnections() {
  if (eventSource) {
    eventSource.close()
    eventSource = null
  }
  if (activeStream) {
    activeStream.close()
    activeStream = null
  }
}

export const useNotificationStore = defineStore('notification', () => {
  const notifications = ref<{ type: string; message: string; time: number }[]>([])

  function handleData(raw: string) {
    try {
      const evt = JSON.parse(raw)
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

  function connectEvents() {
    reconnectHook = connectEvents
    clearReconnect()
    closeConnections()
    const seq = ++connectionSeq
    // apiUrl 会把本地 /api 映射到 cloud 的 /bff/v1，不能把 /api 写死绕过宿主映射。
    const path = '/api/events/stream'
    const host = getApiHost() as { sse?: { auth?: string } } | null
    const bearer = host?.sse?.auth === 'bearer'
    if (bearer) {
      // Cloud 的 SSE 需要 Authorization: Bearer；EventSource 不能自定义头，
      // 改用 api.stream() 的 fetch + ReadableStream（与诊断流一致，支持 401 刷新）。
      const controller = new AbortController()
      activeStream = { close: () => controller.abort() }
      const isCurrent = () => connectionSeq === seq && !controller.signal.aborted
      void (async () => {
        try {
          const response = await api.stream(path, { signal: controller.signal })
          const reader = response.body?.getReader()
          if (!reader) throw new Error('SSE 响应没有 body')
          if (!isCurrent()) return
          reconnectDelayMs = 10_000
          const decoder = new TextDecoder()
          let buffer = ''
          const dispatchFrame = (frame: string) => {
            let event = 'message'
            const data: string[] = []
            for (const line of frame.split(/\r\n|\r|\n/)) {
              if (line.startsWith('event:')) event = line.slice(6).trim()
              else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''))
            }
            if (data.length && (event === 'message' || event === 'agent')) {
              handleData(data.join('\n'))
            }
          }
          while (isCurrent()) {
            const { value, done } = await reader.read()
            if (done) break
            if (!isCurrent()) return
            buffer += decoder.decode(value, { stream: true })
            let match = /(?:\r\n|\r|\n){2}/.exec(buffer)
            while (match) {
              const frame = buffer.slice(0, match.index)
              buffer = buffer.slice(match.index + match[0].length)
              dispatchFrame(frame)
              match = /(?:\r\n|\r|\n){2}/.exec(buffer)
            }
          }
          if (isCurrent() && buffer.length > 0) {
            buffer += decoder.decode()
            if (buffer.trim().length > 0) dispatchFrame(buffer)
          }
          if (isCurrent()) {
            activeStream = null
            scheduleReconnect(seq)
          }
        } catch (_) {
          if (isCurrent()) {
            activeStream = null
            scheduleReconnect(seq)
          }
        }
      })()
      return
    }
    const es = new EventSource(apiUrl(path))
    eventSource = es
    const isCurrent = () => eventSource === es
    es.onopen = () => {
      if (isCurrent()) reconnectDelayMs = 10_000
    }
    es.onmessage = (e) => {
      if (!isCurrent()) return
      handleData(e.data)
    }
    es.onerror = () => {
      // 旧连接/已被替换的连接触发的 error 不能再调度重连（否则连接与定时器叠加）。
      if (!isCurrent()) return
      es.close()
      eventSource = null
      scheduleReconnect(seq)
    }
  }

  function disconnectEvents() {
    connectionSeq++
    clearReconnect()
    closeConnections()
    reconnectDelayMs = 10_000
  }

  return { notifications, connectEvents, disconnectEvents }
})
