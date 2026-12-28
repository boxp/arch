import { beforeEach, afterEach, describe, expect, it } from 'vitest'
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

describe('通常ノートの本文（BOXP-1261）', () => {
  beforeEach(() => {
    setNoteHome(true)
  })
  afterEach(() => {
    setNoteHome(false)
  })
  const opts = { preview: true, notePreview: true, base: 'Projects/sample/本文.md' }
  it('単一改行と空行を区別し、コードと表を保つ', () => {
    const root = renderMarkdown(
      '窓を開けた。\n風が入った。\n\n歩き出した。\n\n```\n[[そのまま]]\n```\n\n| 題 | 値 |\n|---|---|\n| a | b |',
      doc,
      opts,
    ) as unknown as El
    expect(find(root, 'p').map(text)).toEqual(['窓を開けた。風が入った。', '歩き出した。'])
    expect(find(root, 'br')).toHaveLength(1)
    expect(find(root, 'code').map(text)).toEqual(['[[そのまま]]'])
    expect(find(root, 'table')).toHaveLength(1)
  })
  it('短名は推測せず表示し、明示パスだけ家の経路にする', () => {
    const root = renderMarkdown('[[ノート]] [[Projects/sample/続き#章|別名]]', doc, opts) as unknown as El
    expect(text(root)).toBe('ノート 別名')
    expect(find(root, 'a')).toHaveLength(1)
    expect((find(root, 'a')[0] as El & { href: string }).href).toBe('#note/Projects%2Fsample%2F%E7%B6%9A%E3%81%8D.md')
  })
  it('他 vault や範囲外の obsidian URL はリンクにしない', () => {
    const root = renderMarkdown(
      '[別](obsidian://open?vault=OTHER&file=Projects%2Fa.md) obsidian://open?vault=BOXP&file=..%2Fsecret.md',
      doc,
      opts,
    ) as unknown as El
    expect(find(root, 'a')).toHaveLength(0)
  })
  it('Obsidian URL と選択コメントは家の経路へ送り、装飾の中でも短名を推測しない', () => {
    const root = renderMarkdown(
      'obsidian://open?vault=BOXP&file=Projects%2Fsample%2Fstory [物語](obsidian://open?vault=BOXP&file=Projects%2Fsample%2Fstory.md) [[Projects/sample/story#C-2|コメント]] **[[短名]]**',
      doc,
      opts,
    ) as unknown as El
    const links = find(root, 'a') as (El & { href: string })[]
    expect(links.map((a) => a.href)).toEqual([
      '#note/Projects%2Fsample%2Fstory.md',
      '#note/Projects%2Fsample%2Fstory.md',
      '#note/Projects%2Fsample%2Fstory.md?comment=C-2',
    ])
    expect(text(root)).toContain('短名')
  })
})

describe('プレビュー内の見出しと表と URI（BOXP-1261）', () => {
  beforeEach(() => {
    setNoteHome(true)
  })
  afterEach(() => {
    setNoteHome(false)
  })
  const render = (s: string) =>
    renderMarkdown(s, doc, { preview: true, notePreview: true, base: 'Projects/本.md' }) as unknown as El
  it('見出しを読み分け、曖昧なリンクは装飾内でも文字だけにする', () => {
    const root = render('[[#朝]] [[短名#朝]] [[Projects/旅#朝]] **[[短名]]**')
    expect(text(root)).toBe('朝 短名 › 朝 旅 › 朝 短名')
    expect(find(root, 'a').map(text)).toEqual(['旅 › 朝'])
  })
  it('表中のエスケープした区切りは別名として一セルに保つ', () => {
    const root = render('| 題 | 値 |\n|---|---|\n| [[Projects/旅\\|案内]] | b |')
    expect(find(root, 'td').map(text)).toEqual(['案内', 'b'])
    expect(find(root, 'a').map(text)).toEqual(['案内'])
  })
  it('不正な URI や範囲外を生表示せず、部分一致で遷移しない', () => {
    const root = render(
      'obsidian://open?vault=OTHER&file=Projects%2Fa [[../outside|別]] obsidian://open?vault=BOXP&file=Projects%2Fa&vault=別',
    )
    expect(find(root, 'a')).toHaveLength(0)
    expect(text(root)).toBe('ノート 別 ノート')
  })
  it('URI 中の見出しはファイル名に含めず、閲覧無効時は文字だけにする', () => {
    const uri = 'obsidian://open?vault=BOXP&file=Projects%2FMap.md%23朝'
    const root = render(uri)
    expect(find(root, 'a').map(text)).toEqual(['Map › 朝'])
    expect((find(root, 'a')[0] as El & { href: string }).href).toBe('#note/Projects%2FMap.md')
    setNoteHome(false)
    expect(find(render(uri), 'a')).toHaveLength(0)
  })
})
