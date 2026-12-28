import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import {
  attachmentProblem,
  attachmentSubmitAction,
  attachmentValidation,
  FILE_MAX_BYTES,
  formatFileSize,
  PASTE_UNAVAILABLE_NOTE,
  pastedAttachment,
  PDF_MAX_BYTES,
  composeAttachmentNote,
  remainingAttachmentNotice,
  uploadContentType,
  uploadedState,
} from './attachments'
it('validates attachment count, size and supported formats', () => {
  const file = { name: 'a.txt', type: 'text/plain', size: 10 }
  expect(attachmentValidation(file, [])).toBeNull()
  expect(attachmentValidation(file, Array(29).fill(file))).toBeNull()
  expect(attachmentValidation(file, Array(30).fill(file))).toContain('30件まで')
  // BOXP-1289: テキストも 30 MiB まで。
  expect(attachmentValidation({ ...file, size: 5 * 1024 * 1024 + 1 }, [])).toBeNull()
  expect(attachmentValidation({ ...file, size: FILE_MAX_BYTES }, [])).toBeNull()
  expect(attachmentValidation({ ...file, size: FILE_MAX_BYTES + 1 }, [])).toContain('大きすぎます')
  expect(attachmentValidation({ ...file, name: 'a.exe', type: 'application/octet-stream' }, [])).toContain(
    '対応していない',
  )
  expect(attachmentValidation({ ...file, name: 'a.json', type: '' }, [])).toBeNull()
})
it('allows PDFs up to 30 MiB and shows the limit in the same unit (BOXP-677)', () => {
  const pdf = { name: 'a.pdf', type: 'application/pdf', size: PDF_MAX_BYTES }
  expect(attachmentValidation(pdf, [])).toBeNull()
  const over = attachmentValidation({ ...pdf, size: PDF_MAX_BYTES + 1 }, [])
  expect(over).toContain('30 MiB（31,457,280 バイト）')
  expect(over).toContain('30.0 MiB = 31,457,281 バイト')
  // スマホで型が空でも拡張子で PDF と分かれば PDF の上限と Content-Type を使う
  expect(attachmentValidation({ name: 'b.PDF', type: '', size: 20 * 1024 * 1024 }, [])).toBeNull()
  expect(uploadContentType({ name: 'b.PDF', type: '' })).toBe('application/pdf')
  expect(uploadContentType({ name: 'b.bin', type: '' })).toBe('application/octet-stream')
  // BOXP-1289: 画像も 30 MiB まで（送る前に縮小する）。
  expect(attachmentValidation({ name: 'a.png', type: 'image/png', size: FILE_MAX_BYTES }, [])).toBeNull()
  expect(attachmentValidation({ name: 'a.png', type: 'image/png', size: FILE_MAX_BYTES + 1 }, [])).toContain(
    '1件 30 MiB（31,457,280 バイト）',
  )
  expect(formatFileSize(PDF_MAX_BYTES)).toBe('30.0 MiB')
  expect(formatFileSize(PDF_MAX_BYTES + 1)).toBe('30.0 MiB')
  expect(formatFileSize(1536)).toBe('1.5 KiB')
})
it('agrees with the Lean model on which sizes the screen refuses before upload', () => {
  const cases = readFileSync(new URL('./attachment-cases.jsonl', import.meta.url), 'utf8')
    .trim()
    .split('\n')
    .map((l) => JSON.parse(l) as { case?: string; kind: string; size: number; clientRejects: boolean })
    // BOXP-1289: 本文の配分の照合例（case=allot）は BFF だけが照合する。
    .filter((c) => c.case === undefined)
  expect(cases.length).toBeGreaterThan(800)
  const file = (kind: string, size: number) =>
    kind === 'pdf'
      ? { name: 'a.pdf', type: 'application/pdf', size }
      : kind === 'image'
        ? { name: 'a.png', type: 'image/png', size }
        : kind === 'text'
          ? { name: 'a.txt', type: 'text/plain', size }
          : { name: 'a.exe', type: 'application/octet-stream', size }
  for (const c of cases) {
    const msg = attachmentValidation(file(c.kind, c.size), [])
    if (c.kind === 'unsupported') expect(msg).toContain('対応していない')
    else if (c.clientRejects) expect(msg, JSON.stringify(c)).toContain('大きすぎます')
    else expect(msg, JSON.stringify(c)).toBeNull()
  }
})
it('separates uploaded from fully read and explains partial reads', () => {
  expect(uploadedState('a.png', { kind: 'image', read: 'none' })).toEqual({ chip: '✓ 添付済み', notice: null })
  expect(uploadedState('a.png', { kind: 'image', read: 'none' }, true)).toEqual({
    chip: '✓ 添付済み（縮小）',
    notice: null,
  })
  expect(uploadedState('a.pdf', { kind: 'pdf', read: 'full', pages: 12 })).toEqual({
    chip: '✓ 本文読取済（12ページ）',
    notice: null,
  })
  const pages = uploadedState('b.pdf', {
    kind: 'pdf',
    read: 'partial',
    partialReason: 'pages',
    pages: 2400,
    pagesRead: 2000,
  })
  expect(pages.chip).toBe('⚠ 一部のみ読取')
  expect(pages.notice).toContain('全2400ページのうち先頭2000ページだけ')
  expect(pages.notice).not.toContain('48KB')
  expect(pages.notice).toContain('ファイルを分けて')
  const text = uploadedState('c.pdf', { kind: 'pdf', read: 'partial', partialReason: 'text', pages: 10, pagesRead: 9 })
  expect(text.notice).toContain('9ページ目の途中まで')
  // 旧 BFF の応答（read なし）でも一部省略を成功扱いにしない
  expect(uploadedState('d.txt', { kind: 'text', truncated: true }).chip).toBe('⚠ 一部のみ読取')
})
it('tells what went wrong and what to do next for every upload failure', () => {
  const cases: [number, string | null, string][] = [
    [0, null, '通信状態を確認'],
    [401, null, 'ログインし直して'],
    [413, 'too_large', '30 MiB'],
    [413, null, '30 MiB'],
    [415, 'unsupported_type', '保存し直して'],
    [422, 'pdf_encrypted', 'パスワード'],
    [422, 'pdf_timeout', '時間がかかりすぎた'],
    [422, 'pdf_no_text', 'スキャン'],
    [422, 'pdf_unreadable', '書き出し直して'],
    [429, 'attachment_busy', '少し待ってから'],
    [503, 'bff_unavailable', '再起動中'],
    [502, null, '再起動中'],
    [500, 'internal', '（500）'],
  ]
  for (const [status, error, expected] of cases) {
    const msg = attachmentProblem(status, error ? { error } : null, 'x.pdf')
    expect(msg, `${status} ${error}`).toContain(expected)
    expect(msg).toContain('「x.pdf」')
  }
})
it('BOXP-1289: never refuses by the total size of the attachments, only by count', () => {
  const img = (mb: number) => ({ name: 'a.png', type: 'image/png', size: mb * 1024 * 1024 })
  const doc = (mb: number) => ({ name: 'a.txt', type: 'text/plain', size: mb * 1024 * 1024 })
  expect(attachmentValidation(img(5), [img(2.5)])).toBeNull()
  expect(attachmentValidation(img(30), Array(29).fill(img(30)))).toBeNull()
  expect(attachmentValidation(doc(30), Array(29).fill(doc(30)))).toBeNull()
  expect(attachmentValidation(img(1), Array(30).fill(img(1)))).toContain('30件まで')
})
it('confirms an unconfirmed request before sending attachments instead of rejecting', () => {
  expect(attachmentSubmitAction(true, false, true)).toBe('confirm-pending')
  // 受理未確認の控えが送信待ち由来でも、同じ受付番号で確認を優先する（チップは取り消さなくてよい）。
  expect(attachmentSubmitAction(true, true, true)).toBe('confirm-pending')
  expect(attachmentSubmitAction(true, true, false)).toBe('reject-queue')
  expect(attachmentSubmitAction(true, false, false)).toBe('send')
  expect(attachmentSubmitAction(false, true, true)).toBe('send')
})

it('BOXP-677: 別の添付を取り消しても、残る一部読取の添付の注意は出し続ける', () => {
  const partial = uploadedState('big.pdf', {
    kind: 'pdf',
    read: 'partial',
    partialReason: 'pages',
    pages: 120,
    pagesRead: 30,
  })
  expect(partial.notice).toBeTruthy()
  const chips = [{ notice: partial.notice }, {}]
  expect(remainingAttachmentNotice(chips)).toBe(partial.notice)
  expect(remainingAttachmentNotice([{}])).toBe('')
  expect(remainingAttachmentNotice([])).toBe('')
})

it('BOXP-677: 一部読取の添付を続けて追加したり別の添付が失敗しても、先の PDF の注意は消えない', () => {
  const a = uploadedState('a.pdf', { kind: 'pdf', read: 'partial', partialReason: 'pages', pages: 120, pagesRead: 30 })
  const b = uploadedState('b.pdf', { kind: 'pdf', read: 'partial', partialReason: 'pages', pages: 80, pagesRead: 30 })
  const chips = [{ notice: a.notice }, { notice: b.notice }]
  const both = composeAttachmentNote(b.notice ?? '', chips)
  expect(both).toContain(a.notice)
  expect(both).toContain(b.notice)
  expect(both.split('\n')).toHaveLength(2)
  const withError = composeAttachmentNote('c.pdf を送れませんでした', [...chips, {}])
  expect(withError.split('\n')).toEqual(['c.pdf を送れませんでした', a.notice, b.notice])
  expect(composeAttachmentNote('', [])).toBe('')
})

// BOXP-773: 入力欄への貼り付け。期待値は Projects/kohako-home/attachment-paste-spec.md の決まり 1〜4 と例の表から。
describe('pastedAttachment (BOXP-773)', () => {
  const png = { name: 'image.png', type: 'image/png', size: 10 }
  const pdfFile = { name: 'a.pdf', type: 'application/pdf', size: 10 }
  const clip = (o: {
    types?: string[]
    text?: string
    files?: object[]
    items?: { kind: string; file: object | null }[]
  }) => ({
    types: o.types ?? [],
    files: o.files ?? [],
    items: (o.items ?? []).map((x) => ({ kind: x.kind, getAsFile: () => x.file })),
    getData: (t: string) => (t === 'text/plain' ? (o.text ?? '') : ''),
  })
  it('attaches a screenshot from files', () => {
    expect(pastedAttachment(clip({ types: ['Files'], files: [png] }))).toEqual({ kind: 'files', files: [png] })
  })
  it('falls back to items when files is empty', () => {
    expect(pastedAttachment(clip({ types: ['Files'], items: [{ kind: 'file', file: pdfFile }] }))).toEqual({
      kind: 'files',
      files: [pdfFile],
    })
  })
  it('does not duplicate files listed in both files and items', () => {
    const r = pastedAttachment(clip({ types: ['Files'], files: [png], items: [{ kind: 'file', file: png }] }))
    expect(r).toEqual({ kind: 'files', files: [png] })
  })
  it('keeps plain text paste as text', () => {
    expect(pastedAttachment(clip({ types: ['text/plain'], text: 'こんにちは' }))).toEqual({ kind: 'text' })
  })
  it('prefers text when text and a rendered image come together (Excel/Word)', () => {
    expect(
      pastedAttachment(clip({ types: ['text/plain', 'text/html', 'Files'], text: 'A1\tB1', files: [png] })),
    ).toEqual({ kind: 'text' })
  })
  it('attaches a browser-copied image that has html but no text', () => {
    expect(pastedAttachment(clip({ types: ['text/html', 'Files'], files: [png] }))).toEqual({
      kind: 'files',
      files: [png],
    })
  })
  it('reports unavailable when a file is announced but its body cannot be read', () => {
    expect(pastedAttachment(clip({ types: ['Files'], items: [{ kind: 'file', file: null }] }))).toEqual({
      kind: 'unavailable',
    })
    expect(pastedAttachment(clip({ types: ['Files'] }))).toEqual({ kind: 'unavailable' })
  })
  it('does not treat a file name or path text as a file', () => {
    expect(pastedAttachment(clip({ types: ['text/plain', 'text/uri-list'], text: 'file:///Users/a/b.pdf' }))).toEqual({
      kind: 'text',
    })
  })
  it('whitespace-only text with a file attaches the file', () => {
    expect(pastedAttachment(clip({ types: ['text/plain', 'Files'], text: '  \n', files: [png] }))).toEqual({
      kind: 'files',
      files: [png],
    })
  })
  it('does nothing for empty or html-only clipboards', () => {
    expect(pastedAttachment(clip({}))).toEqual({ kind: 'none' })
    expect(pastedAttachment(clip({ types: ['text/html'] }))).toEqual({ kind: 'none' })
    expect(pastedAttachment(null)).toEqual({ kind: 'none' })
  })
  it('has a guidance message pointing to the file picker', () => {
    expect(PASTE_UNAVAILABLE_NOTE).toContain('📎')
  })
})

it('replays Lean add and cancel traces against the reservation function', async () => {
  const { reserveAttachment, cancelAttachment } = await import('./attachments')
  const traces = readFileSync(new URL('../../contract/attachment-queue/traces.txt', import.meta.url), 'utf8')
    .trim()
    .split('\n')
  expect(traces).toHaveLength(1296)
  for (const trace of traces) {
    const items: number[] = []
    for (const entry of trace.split(';')) {
      const [raw, expected] = entry.split(':')
      const op = Number(raw)
      if (op < 3) {
        reserveAttachment(items, op)
      } else {
        cancelAttachment(items, op - 3)
      }
      expect(items.join(',')).toBe(expected)
    }
  }
  const items: number[] = []
  for (let i = 0; i < 30; i++) expect(reserveAttachment(items, i)).toBe(true)
  expect(reserveAttachment(items, 30)).toBe(false)
  cancelAttachment(items, 10)
  expect(reserveAttachment(items, 30)).toBe(true)
  expect(items).toEqual([...Array.from({ length: 30 }, (_, i) => i).filter((i) => i !== 10), 30])
})

it('serializes across entry points, skips cancelled waiting work and ignores late results', async () => {
  const { reserveAttachment, serialAttachmentUploads } = await import('./attachments')
  const items: { name: string; id?: string }[] = []
  const enqueue = serialAttachmentUploads<(typeof items)[number]>((item) => items.includes(item))
  let resolveFirst!: () => void
  const gate = new Promise<void>((resolve) => {
    resolveFirst = resolve
  })
  const started: string[] = []
  const add = (name: string) => {
    const item: (typeof items)[number] = { name }
    reserveAttachment(items, item)
    const done = enqueue(item, async () => {
      started.push(name)
      if (name === 'selection') await gate
      if (items.includes(item)) item.id = name
    })
    return { item, done }
  }
  const first = add('selection')
  const cancelled = add('drop')
  await Promise.resolve()
  await Promise.resolve()
  items.splice(items.indexOf(first.item), 1)
  items.splice(items.indexOf(cancelled.item), 1)
  const replacement = add('paste')
  expect(items.map((x) => x.name)).toEqual(['paste'])
  resolveFirst()
  await Promise.all([first.done, cancelled.done, replacement.done])
  expect(started).toEqual(['selection', 'paste'])
  expect(first.item.id).toBeUndefined()
  expect(items).toEqual([{ name: 'paste', id: 'paste' }])
})

it('preserves attachments added while the message is in flight', async () => {
  const { removeSentAttachments } = await import('./attachments')
  const chips: { id?: string; name: string }[] = [{ id: 'old', name: 'old' }]
  const sent = chips.map((x) => x.id as string)
  chips.splice(0, 1)
  chips.push({ id: 'new', name: 'old' }, { name: 'still uploading' })
  removeSentAttachments(chips, sent)
  expect(chips).toEqual([{ id: 'new', name: 'old' }, { name: 'still uploading' }])
})
