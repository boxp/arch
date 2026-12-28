import { createHash } from 'node:crypto'
import { describe, expect, it } from 'vitest'
import { createNotes, notePathOk, syntheticNote } from './notes.js'

// 期待値は Projects/kohako-home/note-preview-spec.md（BOXP-1017 段 2）の例から作る。実装から写さない。
const sha = (s: string) => createHash('sha256').update(s, 'utf8').digest('hex')
const upstream = (status: number, body: unknown) => async (url: string | URL | Request) => {
  seen.push(String(url))
  return new Response(typeof body === 'string' ? body : JSON.stringify(body), { status })
}
let seen: string[] = []

describe('パスの検査（読み取り口と同じ決まり）', () => {
  it.each([
    'Projects/a/design.md',
    'Projects/a/DESIGN.MD',
    'Tickets/BOXP-1.md',
    'メモ/日本語 の名前.md',
    `${'d'.repeat(1497)}.md`,
  ])('通す: %s', (p) => expect(notePathOk(p)).toBe(true))
  it.each([
    '',
    '../secret.md',
    'Projects/../../secret.md',
    '/etc/passwd.md',
    'a\\b.md',
    'a//b.md',
    '.obsidian/workspace.md',
    'Projects/.hidden/a.md',
    'Projects/./a.md',
    'Infrastructure/x/a.env',
    'Projects/a/board.canvas',
    'Projects/a',
    'Projects/a/',
    'a\nb.md',
    'a\u0000.md',
    'a\u007f.md',
    `${'d'.repeat(1498)}.md`,
  ])('通さない: %j', (p) => expect(notePathOk(p)).toBe(false))
})

describe('createNotes（家の BFF から読み取り口へ）', () => {
  const now = () => Date.parse('2026-12-04T09:00:00Z')
  it('200: 題名は .md を除いた最後の部分、version は本文の sha256、パスは URL エンコードして渡す', async () => {
    seen = []
    const notes = createNotes({
      base: 'http://kanban:8091/',
      fetch: upstream(200, { path: 'Projects/a/design.md', text: '# 設計\n' }) as typeof fetch,
      now,
    })
    expect(await notes?.note('Projects/a/design.md')).toEqual({
      state: 'ok',
      fetchedAt: '2026-12-04T09:00:00.000Z',
      note: { path: 'Projects/a/design.md', title: 'design', text: '# 設計\n', version: sha('# 設計\n') },
    })
    expect(seen).toEqual(['http://kanban:8091/notes?path=Projects%2Fa%2Fdesign.md'])
    const upper = createNotes({
      base: 'http://k',
      fetch: upstream(200, { path: 'Projects/a/DESIGN.MD', text: 'x' }) as typeof fetch,
      now,
    })
    expect(await upper?.note('Projects/a/DESIGN.MD')).toMatchObject({ note: { title: 'DESIGN' } })
  })
  it('検査を通らないパスは読み取り口へ行かずに invalid', async () => {
    seen = []
    const notes = createNotes({ base: 'http://k', fetch: upstream(200, { text: 'x' }) as typeof fetch, now })
    for (const p of ['../secret.md', 'Projects/a/board.canvas', 'a\\b.md', ''])
      expect(await notes?.note(p)).toEqual({ state: 'invalid' })
    expect(seen).toEqual([])
  })
  it('未設定は disabled、404 は not_found、413 は too_large、500・形違い・失敗は unavailable', async () => {
    const at = (status: number, body: unknown) =>
      createNotes({ base: 'http://k', fetch: upstream(status, body) as typeof fetch, now })?.note('a.md')
    // 未設定（空・空白だけ）は口そのものを作らない。状態 API が「使える」と誤って返さないため（note-preview-spec の notes/status）。
    for (const base of ['', '   '])
      expect(createNotes({ base, fetch: upstream(200, {}) as typeof fetch, now })).toBeUndefined()
    expect(await at(404, { error: 'not found' })).toEqual({ state: 'not_found' })
    expect(await at(413, { error: 'too large' })).toEqual({ state: 'too_large' })
    expect(await at(500, { error: 'read failed' })).toEqual({ state: 'unavailable' })
    expect(await at(200, { path: 'a.md' })).toEqual({ state: 'unavailable' })
    expect(await at(200, 'not json')).toEqual({ state: 'unavailable' })
    const failing = createNotes({
      base: 'http://k',
      fetch: (async () => {
        throw Error('down')
      }) as typeof fetch,
      now,
    })
    expect(await failing?.note('a.md')).toEqual({ state: 'unavailable' })
  })
  it('本文が 2 MiB を超えたら too_large（ちょうどなら読める）', async () => {
    const at = (text: string) =>
      createNotes({ base: 'http://k', fetch: upstream(200, { path: 'a.md', text }) as typeof fetch, now })?.note('a.md')
    expect((await at('a'.repeat(2 * 1024 * 1024))).state).toBe('ok')
    expect(await at('a'.repeat(2 * 1024 * 1024 + 1))).toEqual({ state: 'too_large' })
  })
})

describe('検証用の合成のノート', () => {
  it('決めた 3 つのパスだけ返し、ほかは undefined', () => {
    for (const [p, title] of [
      ['Projects/kohako-home/verify/note-preview-a.md', 'note-preview-a'],
      ['Projects/kohako-home/verify/note-preview-b.md', 'note-preview-b'],
      ['Projects/kohako-home/verify/note-preview-long.md', 'note-preview-long'],
    ]) {
      const n = syntheticNote(p)
      expect(n).toMatchObject({ path: p, title })
      expect(n?.version).toBe(sha(n?.text ?? ''))
    }
    expect(syntheticNote('Projects/kohako-home/verify/note-preview-a.md')?.text).toContain('BOXP-90001')
    expect(syntheticNote('Projects/kohako-home/verify/note-preview-a.md')?.text).toContain('|')
    expect(syntheticNote('Projects/kohako-home/verify/note-preview-b.md')?.text.startsWith('---\n')).toBe(true)
    expect(
      (syntheticNote('Projects/kohako-home/verify/note-preview-long.md')?.text.match(/^#{1,6} /gm) ?? []).length,
    ).toBe(12)
    expect(syntheticNote('Projects/a/design.md')).toBeUndefined()
  })
})

it('保存用の原本が必要な時だけ付け、表示本文と版は変えない', async () => {
  const read = (bytes: number[]) =>
    createNotes({
      base: 'http://k',
      fetch: (async (_url, init) => {
        expect(new Headers(init?.headers).get('accept')).toBe('application/octet-stream')
        return new Response(new Uint8Array(bytes), { headers: { 'content-type': 'application/octet-stream' } })
      }) as typeof fetch,
      now: Date.now,
    })?.note('a.md')
  expect(await read([97, 255, 10])).toMatchObject({
    state: 'ok',
    note: { text: 'a�\n', version: sha('a�\n'), originalBase64: 'Yf8K' },
  })
  const valid = await read([239, 187, 191, 13, 10])
  expect(valid).toMatchObject({ state: 'ok', note: { text: '\ufeff\r\n' } })
  expect(valid).not.toHaveProperty('note.originalBase64')
})
