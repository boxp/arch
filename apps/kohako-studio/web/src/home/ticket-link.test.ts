import { afterEach, describe, expect, it } from 'vitest'
import {
  homeTarget,
  noteLinkElement,
  obsidianNoteUrl,
  refreshNoteLinks,
  renderMarkdown,
  setBoardHome,
  setNoteOpen,
} from './markdown'
import { must } from '../must'
// BOXP-1017 段 1: 票と盤のリンクを家の中で開く（note-link-spec「票と盤のリンクを家の中で開く」の例から）。
type El = {
  tag: string
  children: El[]
  className: string
  href: string
  title: string
  textContent: string
  target?: string
  rel?: string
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
const links = (src: string) => render(src).querySelectorAll('.note-link')
afterEach(() => {
  setBoardHome(false)
  setNoteOpen('obsidian')
})

describe('家の中の行き先', () => {
  it('票と盤のパスだけが家の中の行き先を持つ', () => {
    expect(homeTarget('Tickets/BOXP-768.md')).toBe('#board/BOXP-768')
    expect(homeTarget('Tickets/BOXP-12')).toBe('#board/BOXP-12')
    expect(homeTarget('Tickets/BOXP-999999.md')).toBe('#board/BOXP-999999')
    expect(homeTarget('Boards/Task Board.md')).toBe('#board')
    expect(homeTarget('Boards/Task Board')).toBe('#board')
  })
  it('それ以外は持たない', () => {
    for (const p of [
      'Tickets/BOXP-1234567.md',
      'Tickets/BOXP-1/x.md',
      'Tickets/README.md',
      'Tickets/boxp-1.md',
      'Projects/a/b.md',
      'Boards/Task Board Archive/2026-12.md',
      'Tickets/BOXP-1.canvas',
    ])
      expect(homeTarget(p)).toBeUndefined()
  })
})

describe('盤が使える時の票リンク', () => {
  const ticketForm = (wrap: El, name: string, href: string, obsidian: string) => {
    expect(wrap.children).toHaveLength(2)
    const [main, button] = wrap.children
    expect(main).toMatchObject({ tag: 'a', className: 'home-link', href })
    expect(main).not.toHaveProperty('target')
    expect(main.children.map((c) => c.textContent)).toEqual([name])
    expect(main.title).toBe(`家の中で開く: ${decodeURIComponent(must(/file=(.*)$/.exec(obsidian))[1])}`)
    expect(button).toMatchObject({ tag: 'a', className: 'note-alt', href: obsidian, textContent: 'Obsidianで開く' })
    expect(button).not.toHaveProperty('target')
    expect(button.title).toContain('Obsidianで開く: ')
    // GitHub は出さない
    expect(wrap.children.some((c) => c.href.startsWith(GH))).toBe(false)
  }
  it('BOXP-768 → 名前は #board/BOXP-768、横は Obsidianで開く', () => {
    setBoardHome(true)
    ticketForm(links('BOXP-768')[0], 'BOXP-768', '#board/BOXP-768', obsidianNoteUrl('Tickets/BOXP-768.md'))
  })
  it('[[BOXP-768|前の票]] → 名前は別名', () => {
    setBoardHome(true)
    ticketForm(links('[[BOXP-768|前の票]]')[0], '前の票', '#board/BOXP-768', obsidianNoteUrl('Tickets/BOXP-768.md'))
  })
  it('obsidian:// の .md 省略は Obsidian 側を書かれたまま', () => {
    setBoardHome(true)
    ticketForm(
      links('[x](obsidian://open?vault=BOXP&file=Tickets%2FBOXP-12)')[0],
      'x',
      '#board/BOXP-12',
      'obsidian://open?vault=BOXP&file=Tickets%2FBOXP-12',
    )
  })
  it('[[Boards/Task Board]] → #board', () => {
    setBoardHome(true)
    ticketForm(links('[[Boards/Task Board]]')[0], 'Task Board', '#board', obsidianNoteUrl('Boards/Task Board.md'))
  })
  it('設定が github でも票は同じ形（段 1 の設定はノートだけに効く）', () => {
    setBoardHome(true)
    setNoteOpen('github')
    ticketForm(links('BOXP-768')[0], 'BOXP-768', '#board/BOXP-768', obsidianNoteUrl('Tickets/BOXP-768.md'))
  })
  it('人形カードなど検査済みパスから作る部品も同じ形', () => {
    setBoardHome(true)
    ticketForm(
      noteLinkElement(doc, 'Tickets/BOXP-1.md', 'BOXP-1') as unknown as El,
      'BOXP-1',
      '#board/BOXP-1',
      obsidianNoteUrl('Tickets/BOXP-1.md'),
    )
  })
  it('ノートのリンクは段 2 まで今の形（Obsidian＋GitHub）', () => {
    setBoardHome(true)
    const [main, alt] = links('[[Projects/a/b|案]]')[0].children
    expect(main.className).toBe('obsidian-note')
    expect(main.href).toBe(obsidianNoteUrl('Projects/a/b.md'))
    expect(alt.href).toBe(`${GH}Projects/a/b.md`)
  })
  it('番号が 7 桁のパスは今の形のノートリンク（家の中の行き先は 6 桁まで）', () => {
    setBoardHome(true)
    const [main, alt] = links('Tickets/BOXP-1234567.md')[0].children
    expect(main.className).toBe('obsidian-note')
    expect(alt.href).toBe(`${GH}Tickets/BOXP-1234567.md`)
  })
})

describe('盤が使えない時', () => {
  it('票リンクも今の形（Obsidian＋GitHub）', () => {
    const [main, alt] = links('BOXP-768')[0].children
    expect(main).toMatchObject({ className: 'obsidian-note', href: obsidianNoteUrl('Tickets/BOXP-768.md') })
    expect(alt.href).toBe(`${GH}Tickets/BOXP-768.md`)
  })
  it('使える・使えないが変わったら表示済みのリンクをその場で描き直す', () => {
    const root = render('BOXP-768 と [[Projects/a/b|案]]')
    setBoardHome(true)
    refreshNoteLinks(root as unknown as ParentNode, undefined, doc)
    let ls = root.querySelectorAll('.note-link')
    expect(ls[0].children.map((c) => c.href)).toEqual(['#board/BOXP-768', obsidianNoteUrl('Tickets/BOXP-768.md')])
    expect(ls[0].children[0].children[0].textContent).toBe('BOXP-768')
    expect(ls[1].children[0].href).toBe(obsidianNoteUrl('Projects/a/b.md'))
    setBoardHome(false)
    refreshNoteLinks(root as unknown as ParentNode, undefined, doc)
    ls = root.querySelectorAll('.note-link')
    expect(ls[0].children.map((c) => c.href)).toEqual([
      obsidianNoteUrl('Tickets/BOXP-768.md'),
      `${GH}Tickets/BOXP-768.md`,
    ])
    expect(ls[0].children[0].children[0].textContent).toBe('BOXP-768')
  })
  it('setBoardHome は変わった時だけ true を返す', () => {
    expect(setBoardHome(false)).toBe(false)
    expect(setBoardHome(true)).toBe(true)
    expect(setBoardHome(true)).toBe(false)
  })
})
