import { describe, expect, it, vi } from 'vitest'
import { downloadPreview, markdownFile, previewFile } from './previewDownload'

describe('表示中の原本の保存（BOXP-1263）', () => {
  it('Markdown の frontmatter・改行・拡張子をそのまま保存する', async () => {
    const raw = '\ufeff---\r\ntitle: 本\r\n---\r\n# 本文\r\n'
    const file = markdownFile('資料/物語.MD', raw)
    if (!file) throw new Error('原本なし')
    expect(file.name).toBe('物語.MD')
    expect(new Uint8Array(await file.blob.arrayBuffer())).toEqual(new TextEncoder().encode(raw))
  })
  it('PDF の移譲前に作った Blob は元のバイトを保持する', async () => {
    const bytes = new Uint8Array([37, 80, 68, 70, 0, 255])
    const file = previewFile('資料/図.pdf', new Blob([bytes], { type: 'application/pdf' }))
    structuredClone(bytes.buffer, { transfer: [bytes.buffer] })
    expect(Array.from(new Uint8Array(await file.blob.arrayBuffer()))).toEqual([37, 80, 68, 70, 0, 255])
  })
  it('画像の名前で Blob URL を使い、操作後に解放する', () => {
    const blob = new Blob([new Uint8Array([0, 255, 7])], { type: 'image/png' })
    const file = previewFile('資料/写真.png', blob)
    const click = vi.fn()
    const anchor = { href: '', download: '', click }
    const create = vi.fn(() => 'blob:local')
    const revoke = vi.fn()
    const later = vi.fn((fn: () => void) => fn())
    downloadPreview(file, { create, revoke, anchor: () => anchor, later })
    expect(create).toHaveBeenCalledWith(blob)
    expect(anchor.href).toBe('blob:local')
    expect(anchor.download).toBe('写真.png')
    expect(click).toHaveBeenCalledOnce()
    expect(revoke).toHaveBeenCalledWith('blob:local')
  })
})

it('置換文字を含む表示は原本を確認できる場合だけ保存する', async () => {
  expect(markdownFile('a.md', 'a�\n')).toBeUndefined()
  const file = markdownFile('a.md', 'a�\n', 'Yf8K')
  if (!file) throw new Error('原本なし')
  expect(Array.from(new Uint8Array(await file.blob.arrayBuffer()))).toEqual([97, 255, 10])
})
