import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'

// 段 2b-1 の見た目の手直し: スマホでは結果の帯を票の全面シートより上・画面の下に出す。
// 期待値は vault Projects/kohako-home/kanban-board-spec.md「見た目の手直し」から書く。実寸は実ブラウザで確かめる。
const css = readFileSync('src/home/board.css', 'utf8').replace(/\/\*[\s\S]*?\*\//g, '')

/** 指定の media 条件の塊（入れ子 1 段）の中の規則から、セレクターの宣言を集める。 */
function mediaDecls(media: string, selector: string): Record<string, string> {
  const out: Record<string, string> = {}
  let i = 0
  for (;;) {
    const at = css.indexOf(`@media ${media}{`, i)
    if (at < 0) break
    let depth = 0
    let j = css.indexOf('{', at)
    const start = j + 1
    for (; j < css.length; j++) {
      if (css[j] === '{') depth++
      else if (css[j] === '}' && --depth === 0) break
    }
    const body = css.slice(start, j)
    for (const m of body.matchAll(/([^{}]+)\{([^{}]*)\}/g)) {
      if (!m[1].split(',').some((s) => s.trim() === selector)) continue
      for (const d of m[2].split(';')) {
        const k = d.indexOf(':')
        if (k > 0) out[d.slice(0, k).trim()] = d.slice(k + 1).trim()
      }
    }
    i = j
  }
  return out
}

describe('盤の帯（スマホ）', () => {
  it('幅 720px 以下では帯を画面の下に浮かべ、票のシート（33）より上に重ねる', () => {
    const d = mediaDecls('(max-width:720px)', '.board-band')
    expect(d.position).toBe('fixed')
    expect(Number(d['z-index'])).toBe(34)
    const sheet = mediaDecls('(max-width:720px)', '.board-ticket')
    expect(Number(d['z-index'])).toBeGreaterThan(Number(sheet['z-index']))
    expect(d.left).toBe('12px')
    expect(d.right).toBe('12px')
    expect(d.bottom).toBe('calc(12px + env(safe-area-inset-bottom))')
    expect(d.top).toBe('auto')
  })
})
