import { afterEach, describe, expect, it, vi } from 'vitest'
import { downloadBlob } from '../download'

afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

describe('downloadBlob', () => {
  it('keeps the object URL alive until after the browser click has started', () => {
    vi.useFakeTimers()
    const create = vi.fn().mockReturnValue('blob:test-download')
    const revoke = vi.fn()
    const click = vi.fn()
    const remove = vi.fn()
    const appendChild = vi.fn()
    const anchor = { href: '', download: '', style: {}, click, remove }

    vi.stubGlobal('URL', { createObjectURL: create, revokeObjectURL: revoke })
    vi.stubGlobal('document', {
      createElement: vi.fn().mockReturnValue(anchor),
      body: { appendChild },
    })
    vi.stubGlobal('window', {
      setTimeout: (callback: () => void, delayMs: number) => setTimeout(callback, delayMs),
    })

    downloadBlob(new Blob(['hello']), 'chat.txt', 1000)

    expect(create).toHaveBeenCalledOnce()
    expect(appendChild).toHaveBeenCalledWith(anchor)
    expect(anchor.download).toBe('chat.txt')
    expect(click).toHaveBeenCalledOnce()
    expect(remove).toHaveBeenCalledOnce()
    expect(revoke).not.toHaveBeenCalled()
    vi.advanceTimersByTime(999)
    expect(revoke).not.toHaveBeenCalled()
    vi.advanceTimersByTime(1)
    expect(revoke).toHaveBeenCalledWith('blob:test-download')
  })
})
