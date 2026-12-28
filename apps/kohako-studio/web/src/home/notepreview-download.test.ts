// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { initNotePreview } from './notepreview'

vi.mock('./review', () => ({ reviews: () => ({ destroy() {}, discard: () => true, focusComment() {} }) }))
vi.mock('./jumpends', () => ({ attachJumpEnds: () => ({ reset() {} }) }))
vi.mock('./previewWide', () => ({ attachPreviewWide() {} }))
vi.mock('./previewDownload', async (importOriginal) => ({
  ...(await importOriginal<typeof import('./previewDownload')>()),
  downloadPreview: vi.fn(),
}))
import { downloadPreview } from './previewDownload'

const deferred = <T>() => {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((r) => {
    resolve = r
  })
  return { promise, resolve }
}
const result = (path: string, text: string) => ({
  status: 200,
  data: { state: 'ok', note: { path, title: path, text, version: text } },
})
const button = () => document.getElementById('note-preview-download') as HTMLButtonElement

describe('表示中の原本と切替（BOXP-1263）', () => {
  beforeEach(() => {
    document.body.innerHTML = readFileSync('home.html', 'utf8').replace(/<script\b[^>]*>[\s\S]*?<\/script>/gi, '')
    history.replaceState(null, '', '/')
    vi.clearAllMocks()
  })
  it('遅い旧応答で別の資料の原本を上書きしない', async () => {
    const a = deferred<ReturnType<typeof result>>()
    const b = deferred<ReturnType<typeof result>>()
    const call = vi.fn((route: string, init?: RequestInit) => {
      if (route === 'notes/status') return Promise.resolve({ status: 200, data: {} })
      return JSON.parse(String(init?.body)).path === 'a.md' ? a.promise : b.promise
    })
    const preview = initNotePreview({ call })
    history.replaceState(null, '', '#note/a.md')
    preview.sync()
    expect(button().hidden).toBe(true)
    history.replaceState(null, '', '#note/b.md')
    preview.sync()
    b.resolve(result('b.md', 'B'))
    await vi.waitFor(() => expect(button().hidden).toBe(false))
    a.resolve(result('a.md', 'A'))
    await Promise.resolve()
    button().click()
    const file = vi.mocked(downloadPreview).mock.calls[0][0]
    expect(file.name).toBe('b.md')
    expect(await file.blob.text()).toBe('B')
    history.replaceState(null, '', '/')
    preview.sync()
    expect(button().hidden).toBe(true)
  })
  it('読み直し失敗では残った表示の原本を保存する', async () => {
    let count = 0
    const call = vi.fn(async (route: string) => {
      if (route === 'notes/status') return { status: 200, data: {} }
      return count++ === 0 ? result('a.md', 'original\r\n') : { status: 503, data: null }
    })
    const preview = initNotePreview({ call })
    history.replaceState(null, '', '#note/a.md')
    preview.sync()
    await vi.waitFor(() => expect(button().hidden).toBe(false))
    await preview.reload()
    button().click()
    expect(await vi.mocked(downloadPreview).mock.calls[0][0].blob.text()).toBe('original\r\n')
    history.replaceState(null, '', '/')
    preview.sync()
  })
})
