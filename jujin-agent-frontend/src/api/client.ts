/**
 * 统一 API client —— 前端所有请求的唯一出口。
 *
 * 背景（P2-2）：页面里曾有 53 处裸 fetch，各自处理 base URL、JSON 头与错误体，
 * 结果是同一类错误在不同页面显示成三种文案（HTTP 500 / 整段 HTML / undefined）。
 * 这里只做四件事，其余交给调用方：
 * - 拼 URL（/api 前缀 + query）；
 * - 统一 JSON 头与 body 序列化；
 * - 非 2xx 一律抛 ApiError（带 status/code/details），错误体按后端 envelope 解析；
 * - 204 / 空 body 返回 undefined，调用方不必为"没有内容"单独判空。
 *
 * 不做：重试、缓存、鉴权（同源 cookie 由浏览器带）、SSE（EventSource 不能自定义头，走 url()）。
 */

export class ApiError extends Error {
  readonly status: number
  readonly code: string
  readonly details?: unknown
  /** 后端给的可操作指引（例如 LLM 未配置时的 /setup 提示）。 */
  readonly help?: string

  constructor(status: number, code: string, message: string, details?: unknown, help?: string) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
    this.details = details
    this.help = help
  }
}

export interface RequestOptions {
  signal?: AbortSignal
  headers?: Record<string, string>
}

/** 查询串：跳过 null/undefined/空串，其余按 String 编码。 */
export function toQuery(params: Record<string, unknown>): string {
  const parts: string[] = []
  for (const [k, v] of Object.entries(params)) {
    if (v === null || v === undefined || v === '') continue
    parts.push(encodeURIComponent(k) + '=' + encodeURIComponent(String(v)))
  }
  return parts.length ? '?' + parts.join('&') : ''
}

/** 相对路径补 /api 前缀；已带 / 开头的按原样使用（便于 EventSource 与绝对路径）。 */
export function apiUrl(path: string): string {
  if (path.startsWith('/')) return path
  return '/api/' + path
}

async function toApiError(res: Response): Promise<ApiError> {
  const raw = await res.text().catch(() => '')
  let code = 'http_' + res.status
  let message = ''
  let details: unknown
  let help: string | undefined
  try {
    const data = JSON.parse(raw)
    // 后端 envelope：{ status, code, message, details }（旧端点也可能是 { error }）
    if (data && typeof data === 'object') {
      code = String(data.code || data.error || code)
      // 框架 ErrorResponse.body() 先给 error，再兼容手写端点的 message
      message = String(data.error || data.message || '')
      details = data.details
      help = typeof data.help === 'string' ? data.help : undefined
    }
  } catch {
    message = raw.trim().slice(0, 200)
  }
  return new ApiError(res.status, code, message || 'HTTP ' + res.status, details, help)
}

async function send<T>(method: string, path: string, body: unknown, opts?: RequestOptions): Promise<T> {
  const headers: Record<string, string> = { ...(opts?.headers || {}) }
  let payload: BodyInit | undefined
  if (body !== undefined && body !== null) {
    if (typeof body === 'string' || body instanceof Blob || body instanceof FormData) {
      payload = body as BodyInit
    } else {
      headers['Content-Type'] = headers['Content-Type'] || 'application/json'
      payload = JSON.stringify(body)
    }
  }
  const res = await fetch(apiUrl(path), {
    method,
    headers,
    body: payload,
    signal: opts?.signal,
  })
  if (!res.ok) throw await toApiError(res)
  if (res.status === 204) return undefined as T
  const text = await res.text()
  if (!text) return undefined as T
  try {
    return JSON.parse(text) as T
  } catch {
    // 成功但不是 JSON（例如报告正文）：按调用方期望原样返回
    return text as unknown as T
  }
}

export const api = {
  /** GET，返回解析后的 JSON（空 body → undefined）。 */
  get<T>(path: string, opts?: RequestOptions): Promise<T> {
    return send<T>('GET', path, undefined, opts)
  },
  post<T>(path: string, body?: unknown, opts?: RequestOptions): Promise<T> {
    return send<T>('POST', path, body, opts)
  },
  put<T>(path: string, body?: unknown, opts?: RequestOptions): Promise<T> {
    return send<T>('PUT', path, body, opts)
  },
  del<T>(path: string, body?: unknown, opts?: RequestOptions): Promise<T> {
    return send<T>('DELETE', path, body, opts)
  },
  /** 纯文本（报告 HTML / Markdown）；非 2xx 同样抛 ApiError。 */
  async text(path: string, opts?: RequestOptions): Promise<string> {
    const res = await fetch(apiUrl(path), { method: 'GET', headers: opts?.headers, signal: opts?.signal })
    if (!res.ok) throw await toApiError(res)
    return res.text()
  },
  /** EventSource 用：SSE 不能自定义头，这里只负责拼 URL。 */
  url(path: string): string {
    return apiUrl(path)
  },
}
