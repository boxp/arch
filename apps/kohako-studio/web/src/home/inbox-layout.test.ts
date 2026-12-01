import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'

// BOXP-893: 受信箱の詳細は長いコマンド（コードブロック）・ID・URL を含んでもドロワーの幅を超えない。
// 仕様: vault Projects/kohako-home/inbox-layout-spec.md（kohako-home-inbox-layout）。実寸の確認は実ブラウザの検証スクリプトで行う。
const strip = (s: string) => s.replace(/\/\*[\s\S]*?\*\//g, '')
const css = strip(readFileSync('src/home/menus.css', 'utf8')) + strip(readFileSync('src/home/style.css', 'utf8'))
function decls(selector: string): Record<string, string> {
  const out: Record<string, string> = {}
  for (const m of css.matchAll(/([^{}]+)\{([^{}]*)\}/g)) {
    if (!m[1].split(',').some((s) => s.trim() === selector)) continue
    for (const d of m[2].split(';')) {
      const i = d.indexOf(':')
      if (i > 0) out[d.slice(0, i).trim()] = d.slice(i + 1).trim()
    }
  }
  return out
}

describe('BOXP-893 受信箱の詳細の幅', () => {
  it('詳細欄の子（本文・題名・返信欄）は中身の最小幅まで広がらず、詳細欄の幅に収まる', () => {
    for (const sel of ['#inbox-detail>p', '#inbox-detail>div', '#inbox-detail>textarea']) {
      const d = decls(sel)
      expect(d['min-width'], sel).toBe('0')
      expect(d['max-width'], sel).toBe('100%')
      expect(d['box-sizing'], sel).toBe('border-box')
    }
  })
  it('コードブロックは折り返さず本文幅の中で横スクロールする（コマンドの中身は変えない）', () => {
    const pre = decls('.md pre')
    expect(pre['white-space']).toBe('pre')
    expect(pre['overflow-x']).toBe('auto')
    expect(pre['max-width']).toBe('100%')
  })
  it('本文の文・リンクは区切りのない英数字でも折り返す', () => {
    expect(decls('.md')['overflow-wrap']).toBe('anywhere')
    expect(decls('.md a')['overflow-wrap']).toBe('anywhere')
  })
})
