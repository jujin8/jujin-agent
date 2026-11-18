/** 对话页的格式化函数（纯字符串/时间处理，可单测）。 */

/** 工具参数预览：超过 100 字符截断 —— 审批卡一行放不下完整 JSON。 */
export function formatArgs(args: unknown): string {
  try {
    const text = JSON.stringify(args || {})
    return text.length > 100 ? text.slice(0, 100) + '…' : text
  } catch {
    return ''
  }
}

/** 归档箱里的时间：解析失败时原样返回，不显示 Invalid Date。 */
export function formatDate(value: string): string {
  if (!value) return ''
  const t = Date.parse(value)
  return Number.isNaN(t) ? value : new Date(t).toLocaleString('zh-CN')
}

/** 消息内的时间戳（只到分钟）。 */
export function formatTime(ts: number): string {
  return new Date(ts).toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })
}
