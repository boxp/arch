import { createHash } from 'node:crypto'
import { describe, expect, it } from 'vitest'
import { chunkAt, consultScope, lastHeadingAbove, noteChunks, resendAfterReload } from './notechat'
import { createNoteChat, type NoteChatHermes } from '../../../bff/src/note-chat'
import type { NoteResult } from '../../../bff/src/notes'

/*
 * 停滞レビュー BOXP-1048 の決まり（vault Projects/kohako-home/note-consult-spec.md「節の選び方」「検証の手段と範囲」）:
 *   Hermes へ渡る節の文は、本人が送信（読み直して送る）を押した時に画面が名前を出していた節の文（の先頭 24,000 バイト）と同じ。
 *   確かめられなければ節の文を渡さない。画面が全文と出していなければ全文を渡さない。
 * 判定は実装と別に書く: ノートは「部品」の並びとしてこの試験が組み立て、どの部品を見ていた・引用したかから期待する文を作る
 * （実装の noteChunks では作らない）。画面は web の純関数（chunkAt・lastHeadingAbove・consultScope・resendAfterReload）、
 * BFF は本物の createNoteChat を通す。1 操作ずつの並びで、ブラウザーの描画の遅れ・スクロールの途中は入らない。
 */

type Part = { id: string; head?: string; body: string }
const PAD = 'あ'.repeat(6000) // 18KB
// 導入・題・同名の「メモ」2 つ（両方に定型文）・間。全体で 48,000 バイトを超える（一部だけ渡すノート）。
const INTRO: Part = { id: 'intro', body: `導入の文 定型文 ${PAD}` }
const TITLE: Part = { id: 'title', head: '# 題', body: '題の下' }
const MEMO_A: Part = { id: 'memoA', head: '## メモ', body: `Aの本文 定型文 ${PAD}` }
const MID: Part = { id: 'mid', head: '## 間', body: `間の本文 ${'い'.repeat(2000)}` }
const MEMO_B: Part = { id: 'memoB', head: '## メモ', body: `Bの本文 定型文 ${PAD}` }
const MEMO_N: Part = { id: 'memoN', head: '## メモ', body: `新しいメモ 定型文 ${PAD}` }
const MEMO_B2: Part = { id: 'memoB2', head: '## メモ', body: `Bを書き換えた 定型文 ${PAD}` }

const V0 = [INTRO, TITLE, MEMO_A, MID, MEMO_B]
const EDITS: Record<string, Part[]> = {
  swap: [INTRO, TITLE, MEMO_B, MID, MEMO_A],
  add: [INTRO, TITLE, MEMO_N, MEMO_A, MID, MEMO_B],
  remove: [INTRO, TITLE, MEMO_A, MEMO_B],
  rewrite: [INTRO, TITLE, MEMO_A, MID, MEMO_B2],
  noIntro: [TITLE, MEMO_A, MID, MEMO_B],
}
const render = (parts: Part[]) => parts.map((p) => (p.head ? `${p.head}\n\n${p.body}\n\n` : `${p.body}\n\n`)).join('')
/** 部品の元の文（判定用。題の節は下の見出しの節を含むので、題の位置から次の # の前まで = 末尾まで）。 */
function partText(parts: Part[], id: string): string {
  const i = parts.findIndex((p) => p.id === id)
  if (id === 'title') return render(parts.slice(i)).trimEnd()
  return render([parts[i]]).trimEnd()
}
const heads = (parts: Part[]) => parts.filter((p) => p.head).map((p) => (p.head ?? '').replace(/^#+\s+/, ''))
const sha = (s: string) => createHash('sha256').update(s, 'utf8').digest('hex')
const P = 'Projects/kohako-home/verify/rule.md'

type Screen = {
  server: Part[]
  shown: Part[]
  view: number // 見ている見出しの番号（-1 は冒頭）
  quote?: { text: string; part: string; sectionHash?: string }
  changed: boolean // 409 note_changed を受けて「読み直して送る」が出ている
  snapPart?: string | null // 読み直して送るを押した時に出していた範囲の部品（null は節なし）
}
type Op =
  | { t: 'scroll'; to: number }
  | { t: 'quote'; at: number }
  | { t: 'unquote' }
  | { t: 'edit'; e: keyof typeof EDITS }
  | { t: 'reload' }
  | { t: 'send' }
  | { t: 'reloadSend' }
const OPS: Op[] = [
  { t: 'scroll', to: -1 },
  { t: 'scroll', to: 1 },
  { t: 'scroll', to: 3 },
  { t: 'quote', at: -1 },
  { t: 'quote', at: 1 },
  { t: 'quote', at: 3 },
  { t: 'unquote' },
  { t: 'edit', e: 'swap' },
  { t: 'edit', e: 'add' },
  { t: 'edit', e: 'remove' },
  { t: 'edit', e: 'rewrite' },
  { t: 'edit', e: 'noIntro' },
  { t: 'reload' },
  { t: 'send' },
  { t: 'reloadSend' },
]

/** 画面の見出しの位置（見ている番号より上は上端より上、残りは下）。 */
const tops = (n: number, view: number) => Array.from({ length: n }, (_, i) => (i <= view ? -100 + i : 500 + i))
/** 見出しの番号 → その節の部品（-1 は冒頭）。判定用に部品の並びから直接引く。 */
function partAt(parts: Part[], at: number): string | undefined {
  if (at < 0) return parts[0].head ? undefined : parts[0].id
  // 見ていた位置が見出しの数より後ろ（節が減った版）なら、最後の見出しの下を見ている。
  const hs = parts.filter((p) => p.head)
  return hs[Math.min(at, hs.length - 1)]?.id
}

// 相談の口は 1 つを使い回し、並びごとに新しい相談にする（タイマーを並びの数だけ作らない）。
let inputs: string[] = []
let s: Screen = { server: V0, shown: V0, view: 1, changed: false }
const chunkMemo = new Map<string, ReturnType<typeof noteChunks>>()
const chunksOf = (text: string) => {
  const hit = chunkMemo.get(text)
  if (hit) return hit
  const c = noteChunks(text)
  chunkMemo.set(text, c)
  return c
}
const chat = (() => {
  const hermes: NoteChatHermes = {
    run: (async (_id: string, input: string) => {
      inputs.push(input)
      return { status: 'done', text: 'ok' }
    }) as unknown as NoteChatHermes['run'],
    stop: (async () => 'ok') as unknown as NoteChatHermes['stop'],
    approve: (async () => 'ok') as unknown as NoteChatHermes['approve'],
  }
  const read = async (): Promise<NoteResult> => {
    const text = render(s.server)
    return {
      state: 'ok',
      fetchedAt: '2026-12-05T00:00:00.000Z',
      note: { path: P, title: 'r', text, version: sha(text) },
    }
  }
  return createNoteChat({ hermes, readNote: read, now: () => 0, prefix: 'kohako-verify-note', log: () => {} })
})()
let n = 0

async function run(ops: Op[]): Promise<string | null> {
  inputs = []
  s = { server: V0, shown: V0, view: 1, changed: false }
  expect(chat.reset(P)).toBe('ok')
  const settle = () => new Promise((r) => setTimeout(r, 0))
  /** 画面が今出している範囲と、判定用にその範囲の部品。 */
  const scopeNow = () => {
    const text = render(s.shown)
    const chunks = chunksOf(text)
    const hs = heads(s.shown)
    const chunk = s.quote
      ? s.quote.sectionHash
        ? chunks.find((c) => c.hash === s.quote?.sectionHash)
        : undefined
      : chunkAt(chunks, hs, lastHeadingAbove(tops(hs.length, s.view), 0))
    const thread = chat.thread(P)
    const sc = consultScope({
      bytes: Buffer.byteLength(text),
      delivered: thread.delivered,
      quote: !!s.quote,
      version: sha(text),
      chunk,
    })
    // 判定用: 名前を出していた節の部品（実装の chunk ではなく、見ていた・引用した部品から）。
    const part = sc.expect === 'section' ? (s.quote ? s.quote.part : partAt(s.shown, s.view)) : null
    return { sc, part, text }
  }
  const judge = (input: string | undefined, shownPart: string | null | undefined, parts: Part[], expect: string) => {
    if (input === undefined) return null
    const m = /【節『[^』]*』】\n([\s\S]*?)\n<<<NOTE_END>>>/.exec(input)
    if (expect !== 'full' && input.includes('（全文')) return '全文と出していないのに全文が渡った'
    if (!m) return null
    if (!shownPart) return '節を出していないのに節が渡った'
    const want = partText(parts, shownPart)
    if (!want.startsWith(m[1]) || m[1].length === 0) return `出していた節（${shownPart}）と違う文が渡った`
    return null
  }
  const submit = async (body: Record<string, unknown>) => {
    const before = inputs.length
    const r = await chat.submit({ requestId: `rule-${String(++n).padStart(6, '0')}`, path: P, ...body })
    await settle()
    return { r, input: inputs.length > before ? inputs[inputs.length - 1] : undefined }
  }
  for (const op of ops) {
    if (op.t === 'scroll') s.view = op.to
    else if (op.t === 'quote') {
      const part = partAt(s.shown, op.at)
      if (!part) continue
      const text = render(s.shown)
      const hs = heads(s.shown)
      const c = chunkAt(chunksOf(text), hs, op.at)
      s.quote = { text: '定型文', part, ...(c ? { sectionHash: c.hash } : {}) }
    } else if (op.t === 'unquote') s.quote = undefined
    else if (op.t === 'edit') s.server = EDITS[op.e]
    else if (op.t === 'reload') {
      s.shown = s.server
      s.changed = false
    } else if (op.t === 'send') {
      if (s.changed) continue
      const { sc, part, text } = scopeNow()
      const shownParts = s.shown
      const { r, input } = await submit({
        version: sha(text),
        text: '質問',
        ...(s.quote ? { selection: { text: s.quote.text } } : {}),
        expect: sc.expect,
        ...(sc.sectionHash ? { sectionHash: sc.sectionHash } : {}),
        ...(chat.thread(P).delivered?.version === sha(text) ? { known: chat.thread(P).delivered } : {}),
      })
      if (r.body.error === 'note_changed') {
        s.changed = true
        s.snapPart = part
      }
      const bad = judge(input, part, shownParts, sc.expect)
      if (bad) return bad
    } else if (op.t === 'reloadSend') {
      if (!s.changed) continue
      // 押した時に出していた範囲（版が変わる前の画面）。
      const { sc, part } = scopeNow()
      const shownParts = s.shown
      s.shown = s.server
      s.changed = false
      const text = render(s.shown)
      const rr = resendAfterReload(
        {
          path: P,
          nav: 0,
          text: '質問',
          ...(s.quote ? { quote: s.quote } : {}),
          expect: sc.expect,
          ...(sc.sectionHash ? { sectionHash: sc.sectionHash } : {}),
        },
        { path: P, nav: 0, current: { path: P, version: sha(text) }, bodyText: text },
      )
      if (!rr.ok) continue
      const { ok: _ok, ...rest } = rr
      const { input } = await submit({ ...rest })
      const bad = judge(input, part, shownParts, sc.expect)
      if (bad) return bad
    }
  }
  return null
}

function* sequences(len: number): Generator<Op[]> {
  if (len === 0) {
    yield []
    return
  }
  for (const head of sequences(len - 1)) for (const op of OPS) yield [...head, op]
}

describe('決まり: 渡った節の文 = 押した時に画面が名前を出していた節の文（停滞レビュー BOXP-1048）', () => {
  it('固定の例: 入れ替わった版で読み直して送る・導入を見て送る・導入から引用・同名の後ろ', async () => {
    const cases: Op[][] = [
      [{ t: 'quote', at: 3 }, { t: 'edit', e: 'swap' }, { t: 'send' }, { t: 'reloadSend' }],
      [{ t: 'scroll', to: 3 }, { t: 'edit', e: 'swap' }, { t: 'send' }, { t: 'reloadSend' }],
      [{ t: 'scroll', to: -1 }, { t: 'send' }],
      [{ t: 'quote', at: -1 }, { t: 'send' }],
      [{ t: 'scroll', to: 3 }, { t: 'send' }],
      [{ t: 'quote', at: 1 }, { t: 'edit', e: 'add' }, { t: 'send' }, { t: 'reloadSend' }],
      [{ t: 'scroll', to: -1 }, { t: 'edit', e: 'noIntro' }, { t: 'send' }, { t: 'reloadSend' }],
    ]
    for (const c of cases) expect([JSON.stringify(c), await run(c)]).toEqual([JSON.stringify(c), null])
  })
  it('操作の並び（長さ 4 まで）を全部試し、どれでも決まりを守る', async () => {
    let count = 0
    for (let len = 1; len <= 4; len++)
      for (const ops of sequences(len)) {
        count++
        const bad = await run(ops)
        if (bad) expect([JSON.stringify(ops), bad]).toEqual([JSON.stringify(ops), null])
      }
    expect(count).toBe(15 + 15 ** 2 + 15 ** 3 + 15 ** 4)
  }, 600_000)
})
