import { afterEach, describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import {
  githubNoteUrl,
  noteLinkElement,
  obsidianNotePath,
  obsidianNoteUrl,
  refreshNoteLinks,
  renderMarkdown,
  setNoteOpen,
} from './markdown'
import { parsePrefs } from './prefs'
import { must } from '../must'
// BOXP-879: ノートリンクを端末ごとの既定で Obsidian / GitHub のどちらで開くか選べるようにする（note-link-spec の例から）。
type El = {
  tag: string
  children: El[]
  className: string
  href: string
  title: string
  textContent: string
  target?: string
  rel?: string
  referrerPolicy?: string
  append: (...c: El[]) => void
  replaceChildren: (...c: El[]) => void
  getAttribute: (k: string) => string | null
  querySelectorAll: (sel: string) => El[]
}
const make = (tag: string): El => ({
  tag,
  children: [],
  className: '',
  href: '',
  title: '',
  textContent: '',
  append(...c) {
    this.children.push(...c)
  },
  replaceChildren(...c) {
    this.children = c
  },
  getAttribute(k) {
    return k === 'href' ? this.href : null
  },
  querySelectorAll(sel) {
    const cls = sel.replace(/^\./, ''),
      out: El[] = []
    const walk = (e: El) => {
      for (const c of e.children) {
        if (c.className.split(' ').includes(cls)) out.push(c)
        walk(c)
      }
    }
    walk(this)
    return out
  },
})
const doc = { createDocumentFragment: () => make('fragment'), createElement: make } as unknown as Document
const GH = 'https://github.com/boxp/obsidian-vault/blob/main/'
const render = (src: string) => renderMarkdown(src, doc) as unknown as El
afterEach(() => setNoteOpen('obsidian'))

describe('GitHub で見る先', () => {
  it('boxp/obsidian-vault の main にある同じ vault 相対パスだけを、区切りごとにエンコードして指す', () => {
    expect(githubNoteUrl('Tickets/BOXP-768.md')).toBe(`${GH}Tickets/BOXP-768.md`)
    expect(githubNoteUrl('Projects/kohako-home/調査 (案) メモ&1+2.md')).toBe(
      `${GH}Projects/kohako-home/%E8%AA%BF%E6%9F%BB%20%28%E6%A1%88%29%20%E3%83%A1%E3%83%A2%261%2B2.md`,
    )
    expect(githubNoteUrl('Projects/a/b#c?.md')).toBe(`${GH}Projects/a/b%23c%3F.md`)
  })
  it('検査を通らないパス（vault 外・.. ・ . で始まる部分・空）は作らない', () => {
    for (const bad of ['../x.md', '/etc/passwd', '.obsidian/app.json', 'a//b.md', '', 'a\\b.md'])
      expect(githubNoteUrl(bad)).toBeUndefined()
  })
})

describe('GitHub 側のファイル名（TD-02: obsidian:// の .md 省略）', () => {
  const linkOf = (src: string) => render(src).children[0].children.find((c) => c.className === 'note-link')
  it('通知本文の .md 省略リンクは GitHub だけ .md を付け、Obsidian は書かれたまま', () => {
    const wrap = linkOf(
      '[Obsidian の操作手順](obsidian://open?vault=BOXP&file=Projects%2Fvrchat-avatar-on-lolice%2Fupload-prep-spec) に沿って',
    )
    const [main, alt] = must(wrap).children
    expect(main.href).toBe('obsidian://open?vault=BOXP&file=Projects%2Fvrchat-avatar-on-lolice%2Fupload-prep-spec')
    expect(alt.href).toBe(`${GH}Projects/vrchat-avatar-on-lolice/upload-prep-spec.md`)
  })
  it('裸の obsidian:// URL と既定 github でも同じ', () => {
    setNoteOpen('github')
    const [main] = must(
      linkOf('見て obsidian://open?vault=BOXP&file=Projects%2Fa%2F%E8%AA%BF%E6%9F%BB%20v2 です'),
    ).children
    expect(main.href).toBe(`${GH}Projects/a/%E8%AA%BF%E6%9F%BB%20v2.md`)
  })
  it('拡張子付きはそのまま（他の拡張子は推測しない）', () => {
    expect(githubNoteUrl('Projects/a/board.canvas')).toBe(`${GH}Projects/a/board.canvas`)
    expect(githubNoteUrl('Projects/a/archive.7z')).toBe(`${GH}Projects/a/archive.7z`)
    expect(githubNoteUrl('Projects/a/調査 v1.2')).toBe(`${GH}Projects/a/%E8%AA%BF%E6%9F%BB%20v1.2`)
    expect(githubNoteUrl('Projects/a/diagram.excalidraw')).toBe(`${GH}Projects/a/diagram.excalidraw`)
    expect(githubNoteUrl('Tickets/BOXP-768.md')).toBe(`${GH}Tickets/BOXP-768.md`)
    expect(githubNoteUrl('Projects/vrchat-avatar-on-lolice/upload-prep-spec')).toBe(
      `${GH}Projects/vrchat-avatar-on-lolice/upload-prep-spec.md`,
    )
  })
  it('設定変更で描き直しても GitHub 側は .md 付き', () => {
    const p = render('[x](obsidian://open?vault=BOXP&file=Projects%2Fb%2Fc)')
    refreshNoteLinks(p as unknown as ParentNode, 'github', doc)
    const [main, alt] = p.querySelectorAll('.note-link')[0].children
    expect(main.href).toBe(`${GH}Projects/b/c.md`)
    expect(alt.href).toBe('obsidian://open?vault=BOXP&file=Projects%2Fb%2Fc')
  })
})

describe('端末ごとの既定', () => {
  it('未設定・壊れた値・知らない値は obsidian、github だけを github として読む', () => {
    expect(parsePrefs(null).noteOpen).toBe('obsidian')
    expect(parsePrefs('{"noteOpen":"evil"}').noteOpen).toBe('obsidian')
    expect(parsePrefs('{"noteOpen":1}').noteOpen).toBe('obsidian')
    expect(parsePrefs('not json').noteOpen).toBe('obsidian')
    expect(parsePrefs('{"noteOpen":"github"}').noteOpen).toBe('github')
    expect(parsePrefs('{"noteOpen":"obsidian"}').noteOpen).toBe('obsidian')
  })
})

describe('ノートリンクの表示', () => {
  const ticket = 'Tickets/BOXP-768.md'
  it('既定（未設定）では主リンクが Obsidian、横に GitHub で見る副リンク（新しいタブ・リファラー無し）', () => {
    const wrap = render('BOXP-768').children[0].children[0]
    expect(wrap).toMatchObject({ tag: 'span', className: 'note-link' })
    const [main, alt] = wrap.children
    expect(main).toMatchObject({
      tag: 'a',
      className: 'obsidian-note',
      href: obsidianNoteUrl(ticket),
      referrerPolicy: 'no-referrer',
    })
    expect(main).not.toHaveProperty('target')
    expect(main.children.map((c) => c.textContent)).toEqual(['BOXP-768', 'Obsidianで開く'])
    expect(alt).toMatchObject({
      tag: 'a',
      className: 'note-alt',
      href: `${GH}${ticket}`,
      target: '_blank',
      rel: 'noopener noreferrer',
      referrerPolicy: 'no-referrer',
      textContent: 'GitHubで見る',
    })
    // 同期前・未ログインでは見られないことを示す
    expect(alt.title).toContain('ログイン')
    expect(alt.title).toContain('同期')
    expect(alt.title).toContain(ticket)
  })
  it('既定が github なら主リンクが GitHub（新しいタブ）、副リンクが Obsidian（同じタブ）', () => {
    setNoteOpen('github')
    const [main, alt] = render('[[Projects/kohako-home/調査 (案) メモ&1+2|メモ]]').children[0].children[0].children
    const path = 'Projects/kohako-home/調査 (案) メモ&1+2.md'
    expect(main).toMatchObject({
      tag: 'a',
      href: githubNoteUrl(path),
      target: '_blank',
      rel: 'noopener noreferrer',
      referrerPolicy: 'no-referrer',
    })
    expect(main.children.map((c) => c.textContent)).toEqual(['メモ', 'GitHubで見る'])
    expect(main.title).toContain('ログイン')
    expect(alt).toMatchObject({
      tag: 'a',
      className: 'note-alt',
      href: obsidianNoteUrl(path),
      textContent: 'Obsidianで開く',
    })
    expect(alt).not.toHaveProperty('target')
  })
  it('リンクにしない参照（vault 外・他スキーム）は既定に関わらず文字のまま', () => {
    setNoteOpen('github')
    const p = render('[[/etc/passwd|x]] [y](https://github.com/boxp/other/blob/main/a.md)').children[0]
    expect(p.children.some((c) => c.className === 'note-link')).toBe(false)
    expect(p.children[0]).toMatchObject({ tag: 'span', textContent: '' })
  })
  it('設定を変えたら表示済みのリンクもその場で主・副を入れ替える', () => {
    const root = render('BOXP-768 と [[Projects/a/b|案]]')
    refreshNoteLinks(root as unknown as ParentNode, 'github', doc)
    const links = root.querySelectorAll('.note-link')
    expect(links).toHaveLength(2)
    expect(links[0].children[0]).toMatchObject({ href: `${GH}Tickets/BOXP-768.md`, target: '_blank' })
    expect(links[0].children[0].children[0].textContent).toBe('BOXP-768')
    expect(links[1].children[0].children.map((c) => c.textContent)).toEqual(['案', 'GitHubで見る'])
    expect(links[1].children[1].href).toBe(obsidianNoteUrl('Projects/a/b.md'))
    refreshNoteLinks(root as unknown as ParentNode, 'obsidian', doc)
    expect(links[0].children[0].href).toBe(obsidianNoteUrl('Tickets/BOXP-768.md'))
    expect(links[1].children[1].href).toBe(`${GH}Projects/a/b.md`)
  })
  it('人形カードの票リンクなど、検査済みパスから直接作る部品も同じ形', () => {
    const wrap = noteLinkElement(doc, 'Tickets/BOXP-1.md', 'BOXP-1', 'obsidian') as unknown as El
    expect(wrap.children.map((c) => c.href)).toEqual([obsidianNoteUrl('Tickets/BOXP-1.md'), `${GH}Tickets/BOXP-1.md`])
    expect(noteLinkElement(doc, '../x.md', 'x', 'github')).toBeUndefined()
    expect(obsidianNotePath(wrap.children[0].href)).toBe('Tickets/BOXP-1.md')
  })
})

// BOXP-879 改訂（本人の実画面の指摘）: 主リンクの印と副リンクは同じ枠付きの押しボタン。既定の区別は印の塗りと太字だけ。
describe('BOXP-879 印と副リンクの見た目', () => {
  const css = readFileSync('src/home/style.css', 'utf8').replace(/\/\*[\s\S]*?\*\//g, '')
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
  const badge = decls('.obsidian-note-badge'),
    alt = decls('.note-alt')
  it('文字サイズ・余白・枠線・角丸・高さ・改行しないことが揃っている', () => {
    for (const p of ['font-size', 'padding', 'border', 'border-radius', 'min-height', 'line-height', 'white-space']) {
      expect(badge[p], p).toBeDefined()
      expect(alt[p], p).toBe(badge[p])
    }
    expect(alt.border).toMatch(/1px solid/)
    expect(alt['white-space']).toBe('nowrap')
  })
  it('押せる高さは 28px 以上で、副リンクは下線だけの文字にしない', () => {
    expect(Number.parseFloat(alt['min-height'])).toBeGreaterThanOrEqual(28)
    expect(alt['min-height']).toMatch(/px$/)
    expect(alt['text-decoration']).toBe('none')
  })
  it('既定の区別: 主リンクの印だけ塗りと太字、副リンクは枠だけ', () => {
    expect(badge.background).toBeDefined()
    expect(badge['font-weight']).toMatch(/^(600|700|bold)$/)
    expect(alt.background ?? 'none').toMatch(/^(none|transparent)$/)
    expect(alt['font-weight'] ?? 'normal').not.toMatch(/^(600|700|bold)$/)
  })
  it('枠ごと折り返し、枠どうしの間を空ける', () => {
    const wrap = decls('.note-link')
    expect(wrap['flex-wrap']).toBe('wrap')
    expect(wrap.gap).toBeDefined()
  })
})
