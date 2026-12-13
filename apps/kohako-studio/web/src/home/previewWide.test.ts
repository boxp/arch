import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { positionAfterResize, wideLabel } from './previewWide'

describe('プレビューの横幅（BOXP-1236）', () => {
  it('各欄の操作は Obsidian の直前にある', () => {
    const html = readFileSync('home.html', 'utf8')
    for (const [wide, obsidian] of [
      ['note-preview-wide', 'note-preview-obsidian'],
      ['board-ticket-wide', 'board-ticket-obsidian'],
      ['incident-wide', 'incident-obsidian'],
    ]) {
      expect(html).toMatch(new RegExp(`<button id="${wide}"[^>]*>[^<]+</button><a id="${obsidian}"`))
    }
  })
  it('独立した幅を切り替える操作名', () => {
    expect(wideLabel(false)).toBe('広げる')
    expect(wideLabel(true)).toBe('元に戻す')
  })
  it('段落や PDF ページ内の相対位置を保ち、末尾では範囲内に収める', () => {
    expect(positionAfterResize(100, 400, 0.5, 80, 1000)).toBe(220)
    expect(positionAfterResize(100, 400, 0.9, 80, 200)).toBe(200)
    expect(positionAfterResize(10, 100, 0, 80, 200)).toBe(0)
  })
})
