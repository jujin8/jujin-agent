import { effectScope, type EffectScope } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useSessionStream, type SessionStreamHandlers } from '../useSessionStream'
import { api, configureApiHost } from '../../api/client'

/**
 * 会话事件流归约的回归测试（fake EventSource）。
 *
 * 重点防两件事：
 * - 后端 SSE 帧是**命名事件 `agent`**：只挂 onmessage 会一条都收不到（P0 真实 bug）；
 * - 新一轮必须从 `after=<最新 seq>` 开始，不能回放历史串轮。
 */
class FakeEventSource {
  static all: FakeEventSource[] = []

  readonly url: string
  closed = false
  onmessage: ((e: any) => void) | null = null
  onerror: (() => void) | null = null
  private listeners = new Map<string, Set<(e: any) => void>>()

  constructor(url: string) {
    this.url = url
    FakeEventSource.all.push(this)
  }

  addEventListener(type: string, cb: (e: any) => void) {
    if (!this.listeners.has(type)) this.listeners.set(type, new Set())
    this.listeners.get(type)!.add(cb)
  }

  close() {
    this.closed = true
  }

  /** 模拟一帧 SSE：event 名 + JSON envelope（后端 Envelope.toMap 形状）。 */
  emit(eventName: string, type: string, data: any, seq = 1) {
    this.emitRaw(eventName, JSON.stringify({ v: 1, seq, type, at: Date.now(), data }))
  }

  /** 模拟任意原始 SSE data（用于 malformed 帧测试）。 */
  emitRaw(eventName: string, raw: string) {
    const e = { data: raw }
    this.listeners.get(eventName)?.forEach(cb => cb(e))
    if (eventName === 'message') this.onmessage?.(e)
  }

  fail() {
    this.onerror?.()
  }
}

function setup() {
  // 不标注为 SessionStreamHandlers：接口字段可选，测试里要直接调 mockImplementationOnce。
  const handlers = {
    onApproval: vi.fn(),
    onApprovalDecided: vi.fn(),
    onApprovalClosed: vi.fn(),
    onQuestion: vi.fn(),
    onQuestionAnswered: vi.fn(),
    onQuestionWithdrawn: vi.fn(),
    onTurnStarted: vi.fn(),
    onDelta: vi.fn(),
    onMessage: vi.fn(),
    onFinished: vi.fn(),
    onTurnState: vi.fn(),
    onStreamError: vi.fn(),
  } satisfies SessionStreamHandlers
  const scope: EffectScope = effectScope()
  const stream = scope.run(() => useSessionStream(handlers))!
  return { stream, handlers, scope }
}

beforeEach(() => {
  FakeEventSource.all = []
  ;(globalThis as any).EventSource = FakeEventSource
  // useSessionStream 注册 onUnmounted；单测没有组件实例，Vue 会打 warning。
  vi.spyOn(console, 'warn').mockImplementation(() => {})
})

afterEach(() => {
  configureApiHost(null)
  vi.useRealTimers()
  vi.restoreAllMocks()
})

describe('useSessionStream', () => {
  it('ignores queued EventSource callbacks from the previous session', () => {
    const { stream, handlers } = setup()
    stream.start('old-session')
    const oldSource = FakeEventSource.all.at(-1)!
    stream.start('new-session')
    const newSource = FakeEventSource.all.at(-1)!

    oldSource.emit('agent', 'model_delta', { text: 'STALE', turnId: 'old-turn' })
    expect(handlers.onDelta).not.toHaveBeenCalled()

    newSource.emit('agent', 'model_delta', { text: 'CURRENT', turnId: 'new-turn' })
    expect(handlers.onDelta).toHaveBeenCalledWith({ text: 'CURRENT', turnId: 'new-turn' })
    stream.stop()
  })

  it('接收命名事件 agent（不能只依赖 onmessage）', () => {
    const { stream, handlers } = setup()
    stream.start('s1')
    const es = FakeEventSource.all.at(-1)!

    es.emit('agent', 'model_delta', { text: '你好', turnId: 't1' })

    expect(handlers.onDelta).toHaveBeenCalledWith({ text: '你好', turnId: 't1' })
    expect(stream.progress.status).toBe('正在回答…')
  })

  it('model_delta 空文本不回调、不改“正在回答”状态', () => {
    const { stream, handlers } = setup()
    stream.start('s1')
    const es = FakeEventSource.all.at(-1)!
    stream.progress.status = '运行中…'

    es.emit('agent', 'model_delta', { text: '', turnId: 't1' })

    expect(handlers.onDelta).not.toHaveBeenCalled()
    expect(stream.progress.status).toBe('运行中…')
  })

  it('最终 message 只回调 onMessage，不在这里改正文/状态', () => {
    const { stream, handlers } = setup()
    stream.start('s1')
    const es = FakeEventSource.all.at(-1)!
    stream.progress.status = '正在回答…'

    const data = { role: 'assistant', text: '完整回答', turnId: 't1' }
    es.emit('agent', 'message', data)

    expect(handlers.onMessage).toHaveBeenCalledWith(data)
    expect(stream.progress.status).toBe('正在回答…')
  })

  it('turn_started 回调并更新状态', () => {
    const { stream, handlers } = setup()
    stream.start('s1')
    const es = FakeEventSource.all.at(-1)!

    es.emit('agent', 'turn_started', { turn: 1, turnId: 't1' })

    expect(stream.progress.status).toBe('已开始处理…')
    expect(handlers.onTurnStarted).toHaveBeenCalledWith({ turn: 1, turnId: 't1' })
  })

  it('turn_state RUNNING/IDLE/AWAITING_USER/INTERRUPTED/FAILED 的 active 与 status', () => {
    const { stream, handlers } = setup()
    stream.start('s1')
    const es = FakeEventSource.all.at(-1)!

    es.emit('agent', 'turn_state', { state: 'RUNNING', turnId: 't1' })
    expect(stream.progress.active).toBe(true)
    expect(stream.progress.startedAt).toBeGreaterThan(0)
    expect(stream.progress.status).toBe('运行中…')

    es.emit('agent', 'turn_state', { state: 'IDLE', turnId: 't1' })
    expect(stream.progress.active).toBe(false)
    expect(stream.progress.percent).toBe(100)
    expect(stream.progress.status).toBe('完成')

    es.emit('agent', 'turn_state', { state: 'AWAITING_USER', turnId: 't1' })
    expect(stream.progress.active).toBe(false)
    expect(stream.progress.status).toBe('等待你的答复')

    es.emit('agent', 'turn_state', { state: 'INTERRUPTED', turnId: 't1' })
    expect(stream.progress.active).toBe(false)
    expect(stream.progress.status).toBe('已中断')

    es.emit('agent', 'turn_state', { state: 'FAILED', turnId: 't1' })
    expect(stream.progress.active).toBe(false)
    expect(stream.progress.status).toBe('执行失败')

    expect(handlers.onTurnState).toHaveBeenCalledTimes(5)
    expect(handlers.onTurnState).toHaveBeenLastCalledWith({ state: 'FAILED', turnId: 't1' })
  })

  it('RUNNING 会把进度条从 inactive 恢复（重连/历史回放后）', () => {
    const { stream } = setup()
    stream.start('s1')
    const es = FakeEventSource.all.at(-1)!
    es.emit('agent', 'turn_state', { state: 'IDLE', turnId: 't1' })
    expect(stream.progress.active).toBe(false)
    stream.progress.startedAt = 0

    es.emit('agent', 'turn_state', { state: 'RUNNING', turnId: 't1' })

    expect(stream.progress.active).toBe(true)
    expect(stream.progress.startedAt).toBeGreaterThan(0)
  })

  it('tool_started/tool_finished 维护 tools 状态、耗时与错误', () => {
    const { stream } = setup()
    stream.start('s1')
    const es = FakeEventSource.all.at(-1)!

    es.emit('agent', 'tool_started', { tool: 'get_quote', turnId: 't1' })
    expect(stream.progress.tools).toHaveLength(1)
    expect(stream.progress.tools[0]).toMatchObject({
      name: 'get_quote', status: 'running', startedAt: expect.any(Number),
    })
    expect(stream.progress.status).toBe('正在执行 get_quote…')

    es.emit('agent', 'tool_finished', {
      tool: 'get_quote', ok: true, elapsedMs: 1234, turnId: 't1',
    })
    expect(stream.progress.tools[0]).toMatchObject({
      name: 'get_quote', status: 'ok', elapsedMs: 1234,
    })
    expect(stream.progress.tools[0].error).toBeUndefined()
    expect(stream.progress.status).toBe('已完成 get_quote，继续思考…')

    es.emit('agent', 'tool_started', { tool: 'web_search', turnId: 't1' })
    es.emit('agent', 'tool_finished', {
      tool: 'web_search', ok: false, elapsedMs: 250, error: 'rate limited', turnId: 't1',
    })
    expect(stream.progress.tools[1]).toMatchObject({
      name: 'web_search', status: 'failed', elapsedMs: 250, error: 'rate limited',
    })
    expect(stream.progress.status).toBe('web_search 失败，模型正在处理…')
  })

  it('同名工具连续调用时，tool_finished 更新最近一条 running', () => {
    const { stream } = setup()
    stream.start('s1')
    const es = FakeEventSource.all.at(-1)!

    es.emit('agent', 'tool_started', { tool: 'get_quote', turnId: 't1' })
    es.emit('agent', 'tool_finished', { tool: 'get_quote', ok: true, elapsedMs: 100, turnId: 't1' })
    es.emit('agent', 'tool_started', { tool: 'get_quote', turnId: 't1' })
    es.emit('agent', 'tool_finished', { tool: 'get_quote', ok: false, elapsedMs: 300, turnId: 't1' })

    expect(stream.progress.tools).toHaveLength(2)
    expect(stream.progress.tools[0]).toMatchObject({ status: 'ok', elapsedMs: 100 })
    expect(stream.progress.tools[1]).toMatchObject({ status: 'failed', elapsedMs: 300 })
  })

  it('只有 tool_finished（重连丢 start）也补一条已完成记录', () => {
    const { stream } = setup()
    stream.start('s1')
    const es = FakeEventSource.all.at(-1)!

    es.emit('agent', 'tool_finished', { tool: 'web_fetch', ok: true, elapsedMs: 88, turnId: 't1' })

    expect(stream.progress.tools).toHaveLength(1)
    expect(stream.progress.tools[0]).toMatchObject({
      name: 'web_fetch', status: 'ok', elapsedMs: 88, startedAt: expect.any(Number),
    })
  })

  it('finished 只更新“收尾中…”并回调，不自行收口', () => {
    const { stream, handlers } = setup()
    stream.start('s1')
    const es = FakeEventSource.all.at(-1)!

    es.emit('agent', 'finished', { reason: 'DONE', turns: 1, turnId: 't1' })

    expect(stream.progress.status).toBe('收尾中…')
    expect(handlers.onFinished).toHaveBeenCalled()
  })

  it('start(sessionId, afterSeq) 从最新 seq 之后订阅（历史不进入本轮）', () => {
    const { stream } = setup()

    stream.start('sess 1', 42)
    expect(FakeEventSource.all.at(-1)!.url)
      .toBe('/api/sessions/sess%201/events?after=42')

    stream.start('sess 1')
    expect(FakeEventSource.all.at(-1)!.url)
      .toBe('/api/sessions/sess%201/events?after=0')
  })

  it('does not advance the replay cursor when an event handler throws', () => {
    vi.useFakeTimers()
    const { stream, handlers } = setup()
    handlers.onDelta.mockImplementationOnce(() => { throw new Error('render failed') })
    stream.start('s-handler-failure')
    const first = FakeEventSource.all.at(-1)!
    first.emit('agent', 'model_delta', { text: 'retry me', turnId: 't-handler' }, 55)
    first.fail()
    vi.advanceTimersByTime(400)

    const retry = FakeEventSource.all.at(-1)!
    expect(retry.url).toContain('after=0')
    stream.stop()
  })

  it('malformed SSE frames do not reset the bounded retry budget', () => {
    vi.useFakeTimers()
    const { stream, handlers } = setup()
    stream.start('s-malformed')
    const first = FakeEventSource.all.at(-1)!
    first.fail()
    vi.advanceTimersByTime(400)

    const second = FakeEventSource.all.at(-1)!
    second.emitRaw('agent', 'not-json')
    second.fail()

    expect(handlers.onStreamError).toHaveBeenCalledOnce()
    expect(FakeEventSource.all, 'malformed payload must not grant another retry').toHaveLength(2)
    stream.stop()
  })

  it('switching sessions cancels a pending retry for the previous session', () => {
    vi.useFakeTimers()
    const { stream } = setup()
    stream.start('old-session')
    const oldSource = FakeEventSource.all.at(-1)!
    oldSource.fail()

    stream.start('new-session')
    const newSource = FakeEventSource.all.at(-1)!
    vi.advanceTimersByTime(400)

    expect(FakeEventSource.all, '旧会话的延迟重连不能在新会话 start 后重新打开旧流').toHaveLength(2)
    expect(newSource.url).toContain('/new-session/events')
    expect(oldSource.closed).toBe(true)
    stream.stop()
  })

  it('断流重连一次仍失败才 onStreamError，并解锁进度', () => {
    vi.useFakeTimers()
    const { stream, handlers } = setup()
    stream.start('s1')

    const first = FakeEventSource.all.at(-1)!
    first.fail()
    expect(handlers.onStreamError).not.toHaveBeenCalled()

    vi.advanceTimersByTime(400)
    const second = FakeEventSource.all.at(-1)!
    expect(second).not.toBe(first)

    second.fail()
    expect(handlers.onStreamError).toHaveBeenCalledTimes(1)
    expect(stream.progress.active).toBe(false)
    expect(stream.progress.status).toContain('事件流中断')
  })
})

describe('cloud fetch SSE', () => {
  it('ignores a late fetch SSE frame after switching sessions', async () => {
    configureApiHost({
      schemaVersion: 1,
      host: 'cloud',
      apiBase: '/bff/v1',
      auth: { mode: 'bearer', login: '/bff/v1/auth/login' },
      sse: { events: '/bff/v1/sessions/{id}/events', auth: 'bearer' },
      capabilities: ['chat'],
      limits: { maxDiagnosisCodes: 5 },
      server: { version: '0.2.0' },
    } as any)
    let oldController: ReadableStreamDefaultController<Uint8Array> | undefined
    const oldBody = new ReadableStream<Uint8Array>({
      start(controller) { oldController = controller },
    })
    const newBody = new ReadableStream<Uint8Array>({
      start(controller) { controller.enqueue(new TextEncoder().encode('')); },
    })
    vi.spyOn(api, 'stream')
      .mockResolvedValueOnce(new Response(oldBody, {
        status: 200, headers: { 'Content-Type': 'text/event-stream' },
      }))
      .mockResolvedValueOnce(new Response(newBody, {
        status: 200, headers: { 'Content-Type': 'text/event-stream' },
      }))
    const { stream, handlers } = setup()

    stream.start('old-session')
    await Promise.resolve()
    stream.start('new-session')
    await Promise.resolve()

    oldController!.enqueue(new TextEncoder().encode('event: agent\ndata: ' + JSON.stringify({
      v: 1, seq: 99, type: 'model_delta', at: Date.now(),
      data: { text: 'STALE OLD SESSION', turnId: 'old-turn' },
    }) + '\n\n'))
    await new Promise(resolve => setTimeout(resolve, 20))

    expect(handlers.onDelta).not.toHaveBeenCalled()
    expect(stream.progress.turnId).not.toBe('old-turn')
    stream.stop()
  })

  it('parses CRLF frames even when the blank-line separator crosses chunks', async () => {
    configureApiHost({
      schemaVersion: 1,
      host: 'cloud',
      apiBase: '/bff/v1',
      auth: { mode: 'bearer', login: '/bff/v1/auth/login' },
      sse: { events: '/bff/v1/sessions/{id}/events', auth: 'bearer' },
      capabilities: ['chat'],
      limits: { maxDiagnosisCodes: 5 },
      server: { version: '0.2.0' },
    } as any)
    const frame = 'event: agent\r\n' + 'data: ' + JSON.stringify({
      v: 1, seq: 8, type: 'model_delta', at: Date.now(),
      data: { text: 'CRLF 增量', turnId: 't-crlf' },
    }) + '\r\n\r\n'
    const separator = frame.lastIndexOf('\r\n\r\n')
    const streamBody = new ReadableStream({
      start(controller) {
        // Split between the two CRLF line terminators of the blank separator.
        controller.enqueue(new TextEncoder().encode(frame.slice(0, separator + 2)))
        controller.enqueue(new TextEncoder().encode(frame.slice(separator + 2)))
        controller.close()
      },
    })
    vi.spyOn(api, 'stream').mockResolvedValue(new Response(streamBody, {
      status: 200,
      headers: { 'Content-Type': 'text/event-stream' },
    }))
    const { stream, handlers } = setup()

    stream.start('s-crlf')
    await new Promise(resolve => setTimeout(resolve, 20))

    expect(handlers.onDelta).toHaveBeenCalledWith({ text: 'CRLF 增量', turnId: 't-crlf' })
    expect(stream.progress.status).toBe('正在回答…')
    stream.stop()
  })

  it('parses CR-only SSE line endings', async () => {
    configureApiHost({
      schemaVersion: 1,
      host: 'cloud',
      apiBase: '/bff/v1',
      auth: { mode: 'bearer', login: '/bff/v1/auth/login' },
      sse: { events: '/bff/v1/sessions/{id}/events', auth: 'bearer' },
      capabilities: ['chat'],
      limits: { maxDiagnosisCodes: 5 },
      server: { version: '0.2.0' },
    } as any)
    const frame = 'event: agent\r' + 'data: ' + JSON.stringify({
      v: 1, seq: 9, type: 'model_delta', at: Date.now(),
      data: { text: 'CR-only 增量', turnId: 't-cr' },
    }) + '\r\r'
    const streamBody = new ReadableStream({
      start(controller) {
        controller.enqueue(new TextEncoder().encode(frame))
        controller.close()
      },
    })
    vi.spyOn(api, 'stream').mockResolvedValue(new Response(streamBody, {
      status: 200,
      headers: { 'Content-Type': 'text/event-stream' },
    }))
    const { stream, handlers } = setup()

    stream.start('s-cr')
    await new Promise(resolve => setTimeout(resolve, 20))

    expect(handlers.onDelta).toHaveBeenCalledWith({ text: 'CR-only 增量', turnId: 't-cr' })
    stream.stop()
  })

  it('dispatches the final SSE frame when the stream ends without a blank separator', async () => {
    configureApiHost({
      schemaVersion: 1,
      host: 'cloud',
      apiBase: '/bff/v1',
      auth: { mode: 'bearer', login: '/bff/v1/auth/login' },
      sse: { events: '/bff/v1/sessions/{id}/events', auth: 'bearer' },
      capabilities: ['chat'],
      limits: { maxDiagnosisCodes: 5 },
      server: { version: '0.2.0' },
    } as any)
    const finalFrame = 'event: agent\r\ndata: ' + JSON.stringify({
      v: 1, seq: 10, type: 'turn_state', at: Date.now(),
      data: { state: 'IDLE', turnId: 't-eof' },
    })
    const streamBody = new ReadableStream({
      start(controller) {
        controller.enqueue(new TextEncoder().encode(finalFrame))
        controller.close()
      },
    })
    vi.spyOn(api, 'stream').mockResolvedValue(new Response(streamBody, {
      status: 200,
      headers: { 'Content-Type': 'text/event-stream' },
    }))
    const { stream, handlers } = setup()

    stream.start('s-eof')
    await new Promise(resolve => setTimeout(resolve, 20))

    expect(handlers.onTurnState).toHaveBeenCalledWith({ state: 'IDLE', turnId: 't-eof' })
    expect(stream.progress.active).toBe(false)
    expect(stream.progress.status).toBe('完成')
  })

  it('uses fetch stream and parses named agent frames', async () => {
    configureApiHost({
      schemaVersion: 1,
      host: 'cloud',
      apiBase: '/bff/v1',
      auth: { mode: 'bearer', login: '/bff/v1/auth/login' },
      sse: { events: '/bff/v1/sessions/{id}/events', auth: 'bearer' },
      capabilities: ['chat'],
      limits: { maxDiagnosisCodes: 5 },
      server: { version: '0.2.0' },
    } as any)
    const frame = 'event: agent\n' + 'data: ' + JSON.stringify({
      v: 1, seq: 7, type: 'model_delta', at: Date.now(),
      data: { text: '云端增量', turnId: 't-cloud' },
    }) + '\n\n'
    const streamBody = new ReadableStream({
      start(controller) {
        controller.enqueue(new TextEncoder().encode(frame))
        controller.close()
      },
    })
    vi.spyOn(api, 'stream').mockResolvedValue(new Response(streamBody, {
      status: 200,
      headers: { 'Content-Type': 'text/event-stream' },
    }))
    const { stream, handlers } = setup()

    stream.start('s-cloud')
    await new Promise(resolve => setTimeout(resolve, 20))

    expect(api.stream).toHaveBeenCalledWith(
      '/bff/v1/sessions/s-cloud/events?after=0',
      expect.objectContaining({ signal: expect.any(AbortSignal) }))
    expect(handlers.onDelta).toHaveBeenCalledWith({ text: '云端增量', turnId: 't-cloud' })
    stream.stop()
  })
})
