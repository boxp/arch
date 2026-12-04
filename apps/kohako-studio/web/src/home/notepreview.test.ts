import { describe, expect, it } from 'vitest'
import { noteFresh, previewView, splitFrontmatter, tocEntries } from './notepreview'
import { renderMarkdown, setBoardHome, setNoteHome } from './markdown'
// BOXP-1017 段 2: プレビューの本文と失敗時の表示（note-preview-spec「家の画面（プレビュー）」の例から）。
type El = {
  tag: string
  children: El[]
  className: string
  textContent: string
  append: (...c: El[]) => void
  replaceChildren: (...c: El[]) => void
}
const make = (tag: string): El => ({
  tag,
  children: [],
  className: '',
  textContent: '',
  append(...c) {
    this.children.push(...c)
  },
  replaceChildren(...c) {
    this.children = c
  },
})
const doc = { createDocumentFragment: () => make('fragment'), createElement: make } as unknown as Document
const text = (e: El): string => e.textContent + e.children.map(text).join('')
const find = (e: El, tag: string): El[] => e.children.flatMap((c) => [...(c.tag === tag ? [c] : []), ...find(c, tag)])

describe('frontmatter', () => {
  it('先頭の --- から次の --- までをプロパティにして本文から外す', () => {
    expect(splitFrontmatter('---\nid: BOXP-1\ntags:\n  - ticket\n  - x\n---\n# 本文\n')).toEqual({
      props: [
        ['id', 'BOXP-1'],
        ['tags', 'ticket, x'],
      ],
      body: '# 本文\n',
    })
  })
  it('閉じる --- が無い・1 行目でない時は frontmatter ではない', () => {
    expect(splitFrontmatter('---\nid: 1\n# x')).toEqual({ props: [], body: '---\nid: 1\n# x' })
    expect(splitFrontmatter('# x\n---\nid: 1\n---\n')).toEqual({ props: [], body: '# x\n---\nid: 1\n---\n' })
  })
  it('CRLF も読む', () => {
    expect(splitFrontmatter('---\r\na: b\r\n---\r\nz')).toEqual({ props: [['a', 'b']], body: 'z' })
  })
})

describe('目次', () => {
  it('見出しが 2 つ以上ある時だけ', () => {
    expect(tocEntries('# A\n本文\n## B\n```\n# コードの中\n```\n')).toEqual([
      { level: 1, text: 'A' },
      { level: 2, text: 'B' },
    ])
    expect(tocEntries('# A\n本文')).toEqual([])
    expect(tocEntries('本文だけ')).toEqual([])
  })
})

describe('表とチェックボックス（プレビューだけ）', () => {
  const src = '| 名前 | 値 |\n|---|:--:|\n| a | **b** |\n| c | BOXP-90001 |\n\n- [ ] まだ\n- [x] 済み'
  it('2 行目が区切り行の時だけ表にする', () => {
    // プレビューが出ている＝ノートが使える。盤も使える時の形（GitHub の横ボタンなし）。
    setBoardHome(true)
    setNoteHome(true)
    const root = renderMarkdown(src, doc, { preview: true }) as unknown as El
    setBoardHome(false)
    setNoteHome(false)
    const table = find(root, 'table')
    expect(table).toHaveLength(1)
    expect(find(table[0], 'th').map(text)).toEqual(['名前', '値'])
    expect(find(table[0], 'tr')).toHaveLength(3)
    expect(find(table[0], 'td').map(text)).toEqual(['a', 'b', 'c', 'BOXP-90001Obsidianで開く'])
    expect(find(root, 'strong').map(text)).toEqual(['b'])
    expect(find(root, 'li').map(text)).toEqual(['☐ まだ', '☑ 済み'])
  })
  it('区切り行が無ければ表にしない', () => {
    const root = renderMarkdown('| a | b |\n| c | d |', doc, { preview: true }) as unknown as El
    expect(find(root, 'table')).toHaveLength(0)
  })
  it('プレビューでなければ今の表示のまま（表もチェックボックスも作らない）', () => {
    const root = renderMarkdown(src, doc) as unknown as El
    expect(find(root, 'table')).toHaveLength(0)
    expect(find(root, 'li').map(text)).toEqual(['[ ] まだ', '[x] 済み'])
  })
})

describe('確認の表示', () => {
  it('秒・分・時間', () => {
    expect(noteFresh(0)).toBe('たった今確認')
    expect(noteFresh(4999)).toBe('たった今確認')
    expect(noteFresh(5000)).toBe('確認 5 秒前')
    expect(noteFresh(59999)).toBe('確認 59 秒前')
    expect(noteFresh(60000)).toBe('確認 1 分前')
    expect(noteFresh(3599999)).toBe('確認 59 分前')
    expect(noteFresh(3600000)).toBe('確認 1 時間前')
  })
})

describe('応答から表示', () => {
  const note = { path: 'Projects/a/b.md', title: 'b', text: '# b', version: 'v1' }
  it('200 の形が正しければ本文', () => {
    expect(
      previewView(200, { schema: 'kohako-note/v1', state: 'ok', fetchedAt: '2026-12-04T00:00:00.000Z', note }),
    ).toEqual({ kind: 'ok', note, fetchedAt: Date.parse('2026-12-04T00:00:00.000Z') })
  })
  it('失敗の表示', () => {
    expect(previewView(404, { error: 'not_found' })).toEqual({
      kind: 'error',
      message: 'ノートが見つかりませんでした',
      hint: '名前だけで書かれたリンクは、Obsidian が vault の中から探して開ける場合があります',
      retry: false,
    })
    expect(previewView(413, null)).toEqual({
      kind: 'error',
      message: '大きいノートのため家では表示できません',
      retry: false,
    })
    expect(previewView(400, null)).toEqual({ kind: 'error', message: 'このノートは家では開けません', retry: false })
    for (const s of [401, 403])
      expect(previewView(s, null)).toEqual({
        kind: 'error',
        message: 'Cloudflare Access でログインし直してください。',
        retry: false,
      })
    for (const [s, d] of [
      [503, { error: 'note_unavailable' }],
      [0, null],
      [500, null],
      [200, { state: 'ok' }],
      [200, { state: 'ok', note: { ...note, text: 1 } }],
    ] as const)
      expect(previewView(s, d as never)).toEqual({
        kind: 'error',
        message: 'ノートを取得できませんでした',
        retry: true,
      })
  })
})
