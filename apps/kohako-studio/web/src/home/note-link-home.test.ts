import { afterEach, describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import {
  homeTarget,
  parseInline,
  noteHash,
  noteLinkElement,
  obsidianNotePath,
  obsidianNoteUrl,
  refreshNoteLinks,
  renderMarkdown,
  setBoardHome,
  setNoteHome,
  setNoteOpen,
} from './markdown'
import { parsePrefs } from './prefs'
import { must } from '../must'
// BOXP-1017 段 2: 票もノートも名前を押すと家の中で開く。設定は 家の中で見る／Obsidianで開く、GitHub は家の機能が使える間は出さない
// （note-link-spec「ノートのリンクも家の中で開く・設定を…・GitHub を無くす（BOXP-1017 段 2）」の表から）。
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
const render = (src: string) => renderMarkdown(src, doc) as unknown as El
const links = (src: string) => render(src).querySelectorAll('.note-link')
const both = () => {
  setBoardHome(true)
  setNoteHome(true)
}
afterEach(() => {
  setBoardHome(false)
  setNoteHome(false)
  setNoteOpen('home')
})

describe('家の中の行き先', () => {
  it('票と盤', () => {
    expect(homeTarget('Tickets/BOXP-768.md')).toBe('#board/BOXP-768')
    expect(homeTarget('Tickets/BOXP-12')).toBe('#board/BOXP-12')
    expect(homeTarget('Boards/Task Board.md')).toBe('#board')
    expect(homeTarget('Boards/Task Board')).toBe('#board')
  })
  it('.md のノートと . の無いパス（.md を足す）はプレビュー', () => {
    expect(homeTarget('Projects/kohako-vrchat-companion/design.md')).toBe(
      '#note/Projects%2Fkohako-vrchat-companion%2Fdesign.md',
    )
    expect(homeTarget('Projects/a/upload-prep-spec')).toBe('#note/Projects%2Fa%2Fupload-prep-spec.md')
    expect(homeTarget('Projects/a/DESIGN.MD')).toBe('#note/Projects%2Fa%2FDESIGN.MD')
    expect(homeTarget('Projects/kohako-home/調査 (案) メモ.md')).toBe(
      '#note/Projects%2Fkohako-home%2F%E8%AA%BF%E6%9F%BB%20%28%E6%A1%88%29%20%E3%83%A1%E3%83%A2.md',
    )
    expect(homeTarget('Tickets/BOXP-1234567.md')).toBe('#note/Tickets%2FBOXP-1234567.md')
    expect(homeTarget('Tickets/README.md')).toBe('#note/Tickets%2FREADME.md')
  })
  it('ほかの拡張子・. を含む名前は無し', () => {
    for (const p of ['Projects/a/board.canvas', 'Projects/a/v1.2', 'Projects/a/file.txt'])
      expect(homeTarget(p)).toBeUndefined()
  })
})

describe('#note/ の読み方', () => {
  it('検査を通った .md だけ', () => {
    expect(noteHash('#note/Projects%2Fa%2Fb.md')).toBe('Projects/a/b.md')
    expect(noteHash('#note/Projects%2Fa%2FB.MD')).toBe('Projects/a/B.MD')
    expect(noteHash(must(homeTarget('Projects/kohako-home/調査 (案) メモ.md')))).toBe(
      'Projects/kohako-home/調査 (案) メモ.md',
    )
  })
  it('それ以外は開かない', () => {
    for (const h of [
      '#note/',
      '#note',
      '#note/%E0%A4%A',
      '#note/..%2Fsecret.md',
      '#note/Projects%2Fa%2Fboard.canvas',
      '#note/%2Fetc%2Fpasswd.md',
      '#note/.obsidian%2Fx.md',
      '#board/BOXP-1',
      '',
    ])
      expect(noteHash(h)).toBeUndefined()
  })
})

const homeForm = (wrap: El, name: string, href: string, obsidian: string, kind: 'ticket' | 'note') => {
  expect(wrap.children).toHaveLength(2)
  const [main, button] = wrap.children
  expect(main).toMatchObject({ tag: 'a', className: `home-link home-${kind}`, href })
  expect(main).not.toHaveProperty('target')
  expect(main.children.map((c) => c.textContent)).toEqual([name])
  const path = must(obsidianNotePath(obsidian))
  expect(main.title).toBe(`家の中で開く: ${path}`)
  expect(button).toMatchObject({ tag: 'a', className: 'note-alt', href: obsidian, textContent: 'Obsidianで開く' })
  expect(button.title).toBe(`Obsidianで開く: ${path}`)
  expect(button).not.toHaveProperty('target')
}
const obsidianOnly = (wrap: El, name: string, obsidian: string) => {
  expect(wrap.children).toHaveLength(1)
  const [main] = wrap.children
  expect(main).toMatchObject({ tag: 'a', className: 'obsidian-note', href: obsidian })
  expect(main.children.map((c) => c.textContent)).toEqual([name])
  expect(main).not.toHaveProperty('target')
}

const GH = 'https://github.com/boxp/obsidian-vault/blob/main/'
// その種類の家の機能が使えない間は、段 2 以前の今の形（Obsidian ＋ GitHubで見る）を残す。
const githubForm = (wrap: El, name: string, obsidian: string, github: string) => {
  expect(wrap.children).toHaveLength(2)
  const [main, button] = wrap.children
  expect(main).toMatchObject({ tag: 'a', className: 'obsidian-note', href: obsidian })
  expect(main.children.map((c) => c.textContent)).toEqual([name])
  expect(main).not.toHaveProperty('target')
  expect(button).toMatchObject({
    tag: 'a',
    className: 'note-alt',
    href: github,
    textContent: 'GitHubで見る',
    target: '_blank',
    rel: 'noopener noreferrer',
  })
  expect(button.title).toMatch(/^GitHubで見る: .*同期済みのノートだけ/)
}

describe('リンクの形（盤もノートも使える・設定 home）', () => {
  it('BOXP-768', () => {
    both()
    homeForm(links('BOXP-768')[0], 'BOXP-768', '#board/BOXP-768', obsidianNoteUrl('Tickets/BOXP-768.md'), 'ticket')
  })
  it('[[…/design|設計ノート]]', () => {
    both()
    homeForm(
      links('[[Projects/kohako-vrchat-companion/design|設計ノート]]')[0],
      '設計ノート',
      '#note/Projects%2Fkohako-vrchat-companion%2Fdesign.md',
      obsidianNoteUrl('Projects/kohako-vrchat-companion/design.md'),
      'note',
    )
  })
  it('obsidian:// の .md 省略は家の行き先だけ .md を足し、Obsidian は書かれたまま', () => {
    both()
    homeForm(
      links('[x](obsidian://open?vault=BOXP&file=Projects%2Fa%2Fupload-prep-spec)')[0],
      'x',
      '#note/Projects%2Fa%2Fupload-prep-spec.md',
      'obsidian://open?vault=BOXP&file=Projects%2Fa%2Fupload-prep-spec',
      'note',
    )
  })
  it('[[Boards/Task Board]]', () => {
    both()
    homeForm(
      links('[[Boards/Task Board]]')[0],
      'Task Board',
      '#board',
      obsidianNoteUrl('Boards/Task Board.md'),
      'ticket',
    )
  })
  it('.canvas と v1.2 は Obsidian だけ（ボタンなし）', () => {
    both()
    obsidianOnly(links('[[Projects/a/board.canvas]]')[0], 'board.canvas', obsidianNoteUrl('Projects/a/board.canvas'))
    obsidianOnly(
      links('[x](obsidian://open?vault=BOXP&file=Projects%2Fa%2Fv1.2)')[0],
      'x',
      'obsidian://open?vault=BOXP&file=Projects%2Fa%2Fv1.2',
    )
  })
  it('リンクにしない参照は文字のまま', () => {
    both()
    expect(links('[[/etc/passwd|x]]')).toHaveLength(0)
  })
  it('盤もノートも使える間は GitHub はどこにも無い', () => {
    both()
    const root = render('BOXP-768 [[Projects/a/b]] [[Projects/a/board.canvas]]')
    for (const w of root.querySelectorAll('.note-link'))
      for (const a of w.children) {
        expect(a.href).not.toMatch(/github/)
        expect(a.textContent).not.toMatch(/GitHub/)
      }
  })
  it('人形カードなど検査済みパスから作る部品も同じ形', () => {
    both()
    homeForm(
      noteLinkElement(doc, 'Tickets/BOXP-1.md', 'BOXP-1') as unknown as El,
      'BOXP-1',
      '#board/BOXP-1',
      obsidianNoteUrl('Tickets/BOXP-1.md'),
      'ticket',
    )
  })
})

describe('設定 obsidian', () => {
  it('名前は Obsidian、横は 家で見る（家の中の行き先）', () => {
    both()
    setNoteOpen('obsidian')
    for (const [src, path, target] of [
      ['BOXP-768', 'Tickets/BOXP-768.md', '#board/BOXP-768'],
      ['[[Projects/a/b|案]]', 'Projects/a/b.md', '#note/Projects%2Fa%2Fb.md'],
    ]) {
      const wrap = links(src)[0]
      expect(wrap.children).toHaveLength(2)
      const [main, button] = wrap.children
      expect(main).toMatchObject({
        className: 'obsidian-note',
        href: obsidianNoteUrl(path),
        title: `Obsidianで開く: ${path}`,
      })
      expect(button).toMatchObject({ className: 'note-alt home-alt', href: target, textContent: '家で見る' })
      expect(button.title).toBe(`家の中で開く: ${path}`)
      expect(button).not.toHaveProperty('target')
    }
  })
  it('家の中の行き先が無いものは Obsidian だけ', () => {
    both()
    setNoteOpen('obsidian')
    obsidianOnly(links('[[Projects/a/board.canvas]]')[0], 'board.canvas', obsidianNoteUrl('Projects/a/board.canvas'))
  })
})

describe('使えない時', () => {
  it('ノートが使えない: ノートは今の形（Obsidian＋GitHubで見る）、票は家の中（GitHub なし）', () => {
    setBoardHome(true)
    githubForm(links('[[Projects/a/b|案]]')[0], '案', obsidianNoteUrl('Projects/a/b.md'), `${GH}Projects/a/b.md`)
    githubForm(
      links('[[Projects/a/board.canvas]]')[0],
      'board.canvas',
      obsidianNoteUrl('Projects/a/board.canvas'),
      `${GH}Projects/a/board.canvas`,
    )
    homeForm(links('BOXP-768')[0], 'BOXP-768', '#board/BOXP-768', obsidianNoteUrl('Tickets/BOXP-768.md'), 'ticket')
  })
  it('盤が使えない: 票は今の形（Obsidian＋GitHubで見る）、ノートは家の中', () => {
    setNoteHome(true)
    githubForm(links('BOXP-768')[0], 'BOXP-768', obsidianNoteUrl('Tickets/BOXP-768.md'), `${GH}Tickets/BOXP-768.md`)
    homeForm(
      links('[[Projects/a/b|案]]')[0],
      '案',
      '#note/Projects%2Fa%2Fb.md',
      obsidianNoteUrl('Projects/a/b.md'),
      'note',
    )
  })
  it('使える・使えない・設定が変わったら表示済みのリンクをその場で描き直す', () => {
    const root = render('BOXP-768 と [[Projects/a/b|案]]')
    const hrefs = () => root.querySelectorAll('.note-link').map((w) => w.children.map((c) => c.href))
    const unusable = [
      [obsidianNoteUrl('Tickets/BOXP-768.md'), `${GH}Tickets/BOXP-768.md`],
      [obsidianNoteUrl('Projects/a/b.md'), `${GH}Projects/a/b.md`],
    ]
    expect(hrefs()).toEqual(unusable)
    both()
    refreshNoteLinks(root as unknown as ParentNode, undefined, doc)
    expect(hrefs()).toEqual([
      ['#board/BOXP-768', obsidianNoteUrl('Tickets/BOXP-768.md')],
      ['#note/Projects%2Fa%2Fb.md', obsidianNoteUrl('Projects/a/b.md')],
    ])
    refreshNoteLinks(root as unknown as ParentNode, 'obsidian', doc)
    expect(hrefs()).toEqual([
      [obsidianNoteUrl('Tickets/BOXP-768.md'), '#board/BOXP-768'],
      [obsidianNoteUrl('Projects/a/b.md'), '#note/Projects%2Fa%2Fb.md'],
    ])
    // 名前は描き直しても同じ
    expect(root.querySelectorAll('.note-link').map((w) => w.children[0].children[0].textContent)).toEqual([
      'BOXP-768',
      '案',
    ])
    setNoteHome(false)
    setBoardHome(false)
    refreshNoteLinks(root as unknown as ParentNode, 'home', doc)
    expect(hrefs()).toEqual(unusable)
  })
  it('setNoteHome・setBoardHome は変わった時だけ true', () => {
    expect(setNoteHome(false)).toBe(false)
    expect(setNoteHome(true)).toBe(true)
    expect(setNoteHome(true)).toBe(false)
    expect(setBoardHome(true)).toBe(true)
  })
})

describe('設定の保存値', () => {
  it('noteTarget が obsidian の時だけ obsidian、ほかは home。前の鍵 noteOpen は読まない', () => {
    expect(parsePrefs(null).noteTarget).toBe('home')
    expect(parsePrefs('{"noteTarget":"obsidian"}').noteTarget).toBe('obsidian')
    expect(parsePrefs('{"noteTarget":"home"}').noteTarget).toBe('home')
    expect(parsePrefs('{"noteTarget":"github"}').noteTarget).toBe('home')
    expect(parsePrefs('{"noteTarget":"evil"}').noteTarget).toBe('home')
    expect(parsePrefs('{"noteTarget":1}').noteTarget).toBe('home')
    expect(parsePrefs('{"noteOpen":"obsidian"}').noteTarget).toBe('home')
    expect(parsePrefs('{"noteOpen":"github"}').noteTarget).toBe('home')
    expect(parsePrefs('not json').noteTarget).toBe('home')
    expect(parsePrefs('{}')).not.toHaveProperty('noteOpen')
  })
  it('setNoteOpen は obsidian 以外を home にする', () => {
    both()
    setNoteOpen('github' as never)
    expect(links('BOXP-1')[0].children[0].href).toBe('#board/BOXP-1')
  })
})

describe('設定の画面と見た目', () => {
  const html = readFileSync('home.html', 'utf8')
  it('選択肢は 家の中で見る／Obsidianで開く、GitHub の文言は無い', () => {
    const sel = must(/<select id="pref-note-open">([\s\S]*?)<\/select>/.exec(html))[1]
    expect([...sel.matchAll(/<option value="([^"]+)">([^<]+)</g)].map((m) => [m[1], m[2]])).toEqual([
      ['home', '家の中で見る'],
      ['obsidian', 'Obsidianで開く'],
    ])
    expect(html).not.toMatch(/GitHub/)
    expect(html).toContain(
      '通知・会話・盤の、票とノートの名前を押したときの開き方です。もう一方は名前の横のボタンから開けます。この端末にだけ保存します。',
    )
  })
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
  it('ボタンは枠付き・28px 以上・改行しない、部品は枠ごと折り返す', () => {
    const alt = decls('.note-alt')
    expect(alt.border).toMatch(/1px solid/)
    expect(Number.parseFloat(alt['min-height'])).toBeGreaterThanOrEqual(28)
    expect(alt['white-space']).toBe('nowrap')
    expect(alt['text-decoration']).toBe('none')
    const wrap = decls('.note-link')
    expect(wrap['flex-wrap']).toBe('wrap')
    expect(wrap.gap).toBeDefined()
  })
})

it('BOXP-1233: 通知・票・ノートの PDF を家で開く', () => {
  const path = 'Projects/sample/slides.PDF'
  expect(homeTarget(path)).toBe('#note/Projects%2Fsample%2Fslides.PDF')
  expect(noteHash(must(homeTarget(path)))).toBe(path)
  for (const s of [path, `[[${path}|資料]]`, `[資料](${path})`, `\`${path}\``])
    expect(parseInline(s)[0]).toMatchObject({ type: 'note', path })
  for (const s of ['[資料](../x.pdf)', '[外](https://example.org/x.pdf)'])
    expect(parseInline(s)[0].type).not.toBe('note')
})

describe('コメントを指定した資料リンク', () => {
  it('Markdown と PDF の C 番号を家のプレビューへ引き継ぐ', () => {
    expect(homeTarget('Projects/a.md#C-3')).toBe('#note/Projects%2Fa.md?comment=C-3')
    expect(parseInline('[[Projects/a.md#C-3|C-3を見る]]')[0]).toMatchObject({ type: 'note', path: 'Projects/a.md#C-3' })
    expect(homeTarget('Projects/a.pdf#C-2')).toBe('#note/Projects%2Fa.pdf?comment=C-2')
    expect(noteHash('#note/Projects%2Fa.pdf?comment=C-2')).toBe('Projects/a.pdf')
    expect(noteHash('#note/Projects%2Fa.pdf?comment=C-0')).toBeUndefined()
  })
})
