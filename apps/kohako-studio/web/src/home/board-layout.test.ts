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

// BOXP-1025: 票の欄の読みやすさ。期待値は kanban-board-spec.md「票の欄の読みやすさ（BOXP-1025）」の表から書く。
/** media の外（最上位）の規則から、セレクターの宣言を集める（後に書いた規則が勝つ）。 */
function topDecls(selector: string): Record<string, string> {
  const out: Record<string, string> = {}
  let depth = 0,
    flat = ''
  for (let i = 0; i < css.length; i++) {
    const c = css[i]
    if (c === '@' && depth === 0 && css.startsWith('@media', i)) {
      let j = css.indexOf('{', i)
      let d = 0
      for (; j < css.length; j++) {
        if (css[j] === '{') d++
        else if (css[j] === '}' && --d === 0) break
      }
      i = j
      continue
    }
    if (c === '{') depth++
    if (c === '}') depth--
    flat += c
  }
  for (const m of flat.matchAll(/([^{}]+)\{([^{}]*)\}/g)) {
    if (!m[1].split(',').some((s) => s.trim() === selector)) continue
    for (const d of m[2].split(';')) {
      const k = d.indexOf(':')
      if (k > 0) out[d.slice(0, k).trim()] = d.slice(k + 1).trim()
    }
  }
  return out
}
const html = readFileSync('home.html', 'utf8')

describe('票の欄の読みやすさ（BOXP-1025）', () => {
  it('PC の欄は盤の中身の半分、468px 以上 760px まで', () => {
    expect(topDecls('.board-ticket').flex).toBe('0 0 clamp(468px,50%,760px)')
  })
  it('広げると列を隠し、欄が盤の中身いっぱい', () => {
    expect(topDecls('.board.with-ticket.ticket-wide .board-columns').display).toBe('none')
    expect(topDecls('.board.with-ticket.ticket-wide .board-ticket').flex).toBe('1 1 auto')
  })
  it('本文の行は 700px まで、余りは左右に等しく', () => {
    expect(topDecls('.board-ticket-body')['padding-inline']).toBe('max(20px,calc((100% - 700px) / 2))')
  })
  it('本文の字 15px・行間 1.8、題名 20.8px（スマホ 18.6px）', () => {
    const md = topDecls('.bt-section .md')
    expect(md['font-size']).toBe('15px')
    expect(md['line-height']).toBe('1.8')
    expect(topDecls('.bt-title')['font-size']).toBe('20.8px')
    expect(mediaDecls('(max-width:720px)', '.bt-title')['font-size']).toBe('18.6px')
  })
  it('列・優先度・担当・repo は 1 行に並ぶ札（折り返す）', () => {
    const f = topDecls('.bt-fields')
    expect(f.display).toBe('flex')
    expect(f['flex-wrap']).toBe('wrap')
    expect(topDecls('.bt-field').display).toBe('inline-flex')
  })
  it('Notes は 1 件ずつ囲む', () => {
    const li = topDecls('.bt-section[data-section="Notes"] .md>ul>li')
    expect(li.border).toBeTruthy()
    expect(li['border-radius']).toBeTruthy()
  })
  it('スマホで票を開いている間は盤の頭を隠し、シートを上の帯のすぐ下（盤の上端）から出す', () => {
    expect(mediaDecls('(max-width:720px)', '.board.with-ticket .board-head').display).toBe('none')
    expect(mediaDecls('(max-width:720px)', '.board.with-ticket .board-ticket').inset).toBe('0')
  })
  it('広げる はスマホでも使え、全幅で本文余白を縮める', () => {
    expect(mediaDecls('(max-width:720px)', '.bt-wide').display).not.toBe('none')
    expect(mediaDecls('(max-width:720px)', '.board.ticket-wide .board-ticket-body')['padding-inline']).toContain(
      'safe-area-inset',
    )
  })
  it('頭の 広げる は Obsidianで開く の左、押していない状態で始まる', () => {
    const head = /<div class="board-ticket-head">(.*?)<\/div>/.exec(html)?.[1] ?? ''
    const wide = head.indexOf('id="board-ticket-wide"'),
      ob = head.indexOf('id="board-ticket-obsidian"')
    expect(wide).toBeGreaterThan(0)
    expect(wide).toBeLessThan(ob)
    expect(head).toMatch(/<button id="board-ticket-wide" type="button" class="[^"]*bt-wide[^"]*"[^>]*>広げる<\/button>/)
    // 押した状態は aria-pressed で示さず、名前（広げる／元の幅へ）で次の操作を示す。
    expect(/<button id="board-ticket-wide"[^>]*aria-pressed/.test(head)).toBe(false)
  })
})
