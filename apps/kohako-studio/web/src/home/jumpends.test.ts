import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { EndFollow, FOLLOW_MS, jumpLabel, jumpTarget, jumpView } from './jumpends'

// BOXP-1207: 長いプレビューの先頭・末尾へ移るボタン。
// 期待値は vault Projects/kohako-home/note-preview-spec.md「先頭・末尾へ移るボタン（BOXP-1207）」の
// J1〜J4 と例の表（h = 600）から書く（実装から写さない）。面へ付ける部分は実ブラウザーで確かめる。

describe('J1・J2・J3: 出す条件・向き・押した後の位置（例の表 h = 600）', () => {
  const rows: [scrollHeight: number, top: number, view: 'end' | 'start' | null, after: number | null][] = [
    [600, 0, null, null],
    [1199, 0, null, null],
    [1200, 0, 'end', 600],
    [1200, 299, 'end', 600],
    [1200, 300, 'start', 0],
    [1200, 600, 'start', 0],
    [3000, 1199.5, 'end', 2400],
    [3000, 1200, 'start', 0],
  ]
  for (const [sh, top, view, after] of rows)
    it(`scrollHeight ${sh}・top ${top} → ${view ?? '出さない'}`, () => {
      expect(jumpView(top, sh, 600)).toBe(view)
      if (view) expect(jumpTarget(view, sh, 600)).toBe(after)
    })
  it('読み込み中・失敗の表示（本文が短い）・閉じた面（高さ 0）では出さない', () => {
    expect(jumpView(0, 40, 600)).toBe(null)
    expect(jumpView(0, 0, 0)).toBe(null)
  })
  it('押した後は J2 で反対向きになる（末尾へ → 先頭へ → 末尾へ）', () => {
    const sh = 3000,
      h = 600
    const t1 = jumpTarget('end', sh, h)
    expect(jumpView(t1, sh, h)).toBe('start')
    const t2 = jumpTarget('start', sh, h)
    expect(jumpView(t2, sh, h)).toBe('end')
  })
})

describe('見え方の文字（第 4 章）', () => {
  it('PC は 1 行・スマホは矢印と 2 字・読み上げ名は「〜へ移動」', () => {
    expect(jumpLabel('end')).toEqual({ text: '↓ 末尾へ', short: ['↓', '末尾'], aria: '末尾へ移動' })
    expect(jumpLabel('start')).toEqual({ text: '↑ 先頭へ', short: ['↑', '先頭'], aria: '先頭へ移動' })
  })
})

describe('J4: 末尾の合わせ直し', () => {
  it('合わせ直すのは押してから 2 秒まで', () => {
    expect(FOLLOW_MS).toBe(2000)
  })
  it('末尾へを押して 1 秒後に伸びた → 合わせ直す（例の表 3000 → 3400）', () => {
    const f = new EndFollow()
    f.press('end', 10_000)
    expect(f.shouldRealign(11_000)).toBe(true)
  })
  it('押した直後に本人が触った後で伸びた → 合わせ直さない', () => {
    const f = new EndFollow()
    f.press('end', 10_000)
    f.stop()
    expect(f.shouldRealign(10_300)).toBe(false)
  })
  it('2 秒たった後（ちょうど 2 秒を含む）に伸びた → 合わせ直さない', () => {
    const f = new EndFollow()
    f.press('end', 10_000)
    expect(f.shouldRealign(11_999)).toBe(true)
    expect(f.shouldRealign(12_000)).toBe(false)
  })
  it('先頭へには要らない。先頭へを押したら前の合わせ直しもやめる', () => {
    const f = new EndFollow()
    f.press('start', 10_000)
    expect(f.shouldRealign(10_500)).toBe(false)
    f.press('end', 20_000)
    f.press('start', 20_500)
    expect(f.shouldRealign(21_000)).toBe(false)
  })
  it('もう一度末尾へを押したら、その時から 2 秒を数え直す', () => {
    const f = new EndFollow()
    f.press('end', 10_000)
    f.press('end', 11_500)
    expect(f.shouldRealign(13_000)).toBe(true)
    expect(f.shouldRealign(13_500)).toBe(false)
  })
  it('押す前は合わせ直さない（本文が伸びても送り位置を動かさない）', () => {
    expect(new EndFollow().shouldRealign(0)).toBe(false)
  })
})

describe('置き場所（第 4 章。実寸は実ブラウザーで確かめる）', () => {
  const html = readFileSync('home.html', 'utf8')
  it('ボタンは送る所の中ではなく兄弟として置く（本文の描き直しで消えない）', () => {
    for (const [body, btn] of [
      ['note-preview-body', 'note-preview-jump'],
      ['board-ticket-body', 'board-ticket-jump'],
    ]) {
      const m = new RegExp(`<div id="${body}"[^>]*></div>(<button id="${btn}" type="button"[^>]*hidden)`).exec(html)
      expect(m, `${btn} は ${body} の直後`).not.toBe(null)
    }
  })
  it('障害の詳細には足さない', () => {
    expect(html).not.toMatch(/incident-detail-jump/)
  })
})
