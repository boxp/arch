import { describe, expect, it } from 'vitest'
import { embedCandidates, parseInline, renderMarkdown } from './markdown'

// BOXP-1045: 票の欄とノートのプレビューの埋め込み画像。期待値は vault
// Projects/kohako-home/note-preview-spec.md「埋め込み画像（BOXP-1045）」の表から写す（実装からは写さない）。
const N = 'Projects/kohako-home/a.md'
const img = (path: string) => `/kohako/api/v1/vault-image?path=${encodeURIComponent(path)}`

describe('候補のパス（仕様の例の表）', () => {
  it.each([
    [
      '![[図.png]]',
      'wiki',
      '図.png',
      ['Projects/kohako-home/図.png', 'Projects/kohako-home/attachments/図.png', 'attachments/図.png', '図.png'],
    ],
    [
      '![[Projects/kohako-home/x/links.jpg]]',
      'wiki',
      'Projects/kohako-home/x/links.jpg',
      ['Projects/kohako-home/x/links.jpg', 'Projects/kohako-home/Projects/kohako-home/x/links.jpg'],
    ],
    [
      '![](attachments/Pasted%20image%201.png)',
      'md',
      'attachments/Pasted image 1.png',
      ['Projects/kohako-home/attachments/Pasted image 1.png', 'attachments/Pasted image 1.png'],
    ],
    ['![](../attachments/k.webp)', 'md', '../attachments/k.webp', ['Projects/attachments/k.webp']],
    ['![[./x/k.GIF]]', 'wiki', './x/k.GIF', ['Projects/kohako-home/x/k.GIF']],
    ['![](../../../x.png)', 'md', '../../../x.png', []],
    ['![[.obsidian/x.png]]', 'wiki', '.obsidian/x.png', []],
    ['![](a/.hidden/x.png)', 'md', 'a/.hidden/x.png', []],
    ['![](a//x.png)', 'md', 'a//x.png', []],
    ['![](/home/boxp/x.png)', 'md', '/home/boxp/x.png', []],
  ] as const)('%s', (_src, kind, target, expected) => {
    expect(embedCandidates(target, N, kind)).toEqual(expected)
  })

  it('票の欄（N = Tickets/BOXP-7.md）で名前だけの埋め込み', () => {
    expect(embedCandidates('Pasted image 1.png', 'Tickets/BOXP-7.md', 'wiki')).toEqual([
      'Tickets/Pasted image 1.png',
      'Tickets/attachments/Pasted image 1.png',
      'attachments/Pasted image 1.png',
      'Pasted image 1.png',
    ])
  })

  it('vault 直下のノート（F が空）では重複を除く', () => {
    expect(embedCandidates('図.png', 'a.md', 'wiki')).toEqual(['図.png', 'attachments/図.png'])
    expect(embedCandidates('attachments/x.png', 'a.md', 'md')).toEqual(['attachments/x.png'])
  })

  it('\\・制御文字・1500 文字超えの候補は捨てる', () => {
    expect(embedCandidates('a\\b.png', N, 'md')).toEqual([])
    expect(embedCandidates('a\u0001.png', N, 'md')).toEqual([])
    const long = `${'x'.repeat(1500)}.png`
    expect(embedCandidates(long, 'a.md', 'md')).toEqual([])
  })
})

describe('書き方ごとの解釈（基準のノートがある時だけ）', () => {
  it('![[画像]] は候補つきの画像、|数字 は幅、ほかの | の後は代替', () => {
    expect(parseInline('前![[図.png]]後', { base: N })).toEqual([
      { type: 'text', text: '前' },
      {
        type: 'image',
        text: '図.png',
        url: img('Projects/kohako-home/図.png'),
        urls: [
          img('Projects/kohako-home/図.png'),
          img('Projects/kohako-home/attachments/図.png'),
          img('attachments/図.png'),
          img('図.png'),
        ],
      },
      { type: 'text', text: '後' },
    ])
    expect(parseInline('![[a/図.png|300]]', { base: N })[0]).toMatchObject({
      type: 'image',
      text: '図.png',
      width: 300,
    })
    expect(parseInline('![[a/図.png|300x200]]', { base: N })[0]).toMatchObject({ type: 'image', width: 300 })
    expect(parseInline('![[a/図.png#x|配線図]]', { base: N })[0]).toMatchObject({
      type: 'image',
      text: '配線図',
      urls: [img('a/図.png'), img('Projects/kohako-home/a/図.png')],
    })
    expect(parseInline('![[a/図.png|配線図]]', { base: N })[0]).not.toHaveProperty('width')
  })

  it('![代替](vault 内) は画像、代替が無ければ最後の部分', () => {
    expect(parseInline('![猫](attachments/c.JPEG)', { base: N })).toEqual([
      {
        type: 'image',
        text: '猫',
        url: img('Projects/kohako-home/attachments/c.JPEG'),
        urls: [img('Projects/kohako-home/attachments/c.JPEG'), img('attachments/c.JPEG')],
      },
    ])
    expect(parseInline('![](attachments/c.png)', { base: N })[0]).toMatchObject({ type: 'image', text: 'c.png' })
  })

  it('外部の画像は取りに行かず今のまま「画像: 代替」のリンク', () => {
    expect(parseInline('![猫](https://example.com/c.png)', { base: N })).toEqual([
      { type: 'link', text: '画像: 猫', url: 'https://example.com/c.png' },
    ])
  })

  it('kohako-vault: は今のまま 1 つ', () => {
    expect(parseInline('![和装](kohako-vault:a.png)', { base: N })).toEqual([
      { type: 'image', text: '和装', url: img('a.png') },
    ])
  })

  it('候補が残らなければ書かれた文字のまま', () => {
    expect(parseInline('![](../../../x.png)', { base: N })).toEqual([{ type: 'text', text: '画像: ' }])
    expect(parseInline('![[.obsidian/x.png]]', { base: N })).toEqual([{ type: 'text', text: '![[.obsidian/x.png]]' }])
  })

  it('![[ノート]] は展開せずノートのリンク（! は出さない）', () => {
    expect(parseInline('![[設計]]', { base: N })).toEqual([
      { type: 'note', text: '設計', url: 'obsidian://open?vault=BOXP&file=%E8%A8%AD%E8%A8%88.md', path: '設計.md' },
    ])
    expect(parseInline('![[Projects/b.md|B]]', { base: N })[0]).toMatchObject({
      type: 'note',
      text: 'B',
      path: 'Projects/b.md',
    })
  })

  it('出さない形式は取りに行かず「添付: 名前（家では表示できない形式）」', () => {
    for (const src of ['![[図.svg]]', '![](x/動画.mp4)'])
      expect(parseInline(src, { base: N })).toEqual([
        { type: 'text', text: `添付: ${src.match(/([^/[\]()]+)[\])]+$/)?.[1]}（家では表示できない形式）` },
      ])
  })

  it('基準のノートが無い所（会話・受信箱）は今のまま', () => {
    expect(parseInline('![](attachments/c.png)')).toEqual([{ type: 'text', text: '画像: ' }])
    expect(parseInline('![[図.png]]').map((n) => n.type)).toEqual(['text', 'note'])
    expect(parseInline('![[図.png]]')[0]).toEqual({ type: 'text', text: '!' })
  })
})

type Node = {
  tag: string
  children: Node[]
  listeners: Record<string, () => void>
  [key: string]: unknown
}
const fakeDocument = () => {
  const make = (tag: string): Node => ({
    tag,
    children: [],
    listeners: {},
    style: {},
    append(...children: Node[]) {
      this.children.push(...children)
    },
    addEventListener(type: string, listener: () => void) {
      this.listeners[type] = listener
    },
  })
  return { createDocumentFragment: () => make('fragment'), createElement: make } as unknown as Document
}

describe('表示（候補を順に試す）', () => {
  it('出せなければ次の候補へ、全部だめなら理由を出し、本文の続きは残る', () => {
    const frag = renderMarkdown('前 ![[図.png|240]] 後', fakeDocument(), { base: N }) as unknown as Node
    const p = frag.children[0],
      wrap = p.children[1],
      link = wrap.children[0],
      image = link.children[0]
    expect(wrap.className).toBe('vault-image')
    expect(image).toMatchObject({ tag: 'img', src: img('Projects/kohako-home/図.png'), alt: '図.png', loading: 'lazy' })
    expect(image.width).toBe(240)
    expect(link.href).toBe(img('Projects/kohako-home/図.png'))
    image.listeners.error()
    expect([image.src, link.href, image.hidden]).toEqual([
      img('Projects/kohako-home/attachments/図.png'),
      img('Projects/kohako-home/attachments/図.png'),
      undefined,
    ])
    image.listeners.error()
    expect(image.src).toBe(img('attachments/図.png'))
    image.listeners.error()
    expect(image.src).toBe(img('図.png'))
    expect(wrap.children).toHaveLength(1)
    image.listeners.error()
    expect(image.hidden).toBe(true)
    expect(wrap.children[1].textContent).toBe(
      '画像を表示できません（図.png）。ファイルの移動・削除、対応形式、認証を確認してください。',
    )
    expect(p.children.map((c) => c.tag)).toEqual(['span', 'span', 'span'])
    expect(p.children[2].children[0].textContent).toBe(' 後')
  })
})

it('BOXP-1233: PDF の埋め込みはリンクだけ、同じフォルダーの資料名も解決する', () => {
  for (const src of [
    '![[Projects/kohako-home/slides.pdf]]',
    '![資料](Projects/kohako-home/slides.pdf)',
    '[資料](slides.pdf)',
  ]) {
    expect(parseInline(src, { base: N })).toMatchObject([{ type: 'note', path: 'Projects/kohako-home/slides.pdf' }])
  }
})
