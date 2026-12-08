import { createHash } from 'node:crypto'
import { describe, expect, it } from 'vitest'
import {
  type ConsultEvent,
  type ConsultState,
  approvalHeading,
  consultFailure,
  toolsLabel,
  type Chunk,
  chunkAt,
  chunkName,
  consultScope,
  consultStep,
  initialConsult,
  afterSendResponse,
  lastHeadingAbove,
  noteChunks,
  type ResendSnap,
  sha256Hex,
  knownFor,
  mayResend,
  resendAfterReload,
  selectionFor,
} from './notechat'
import { type Inline, parseMarkdown } from './markdown'
import { splitFrontmatter } from './notepreview'

// 期待値は現行仕様 vault Projects/kohako-home/note-consult-spec.md「状態遷移」「条件と例外」「画面」から作る。実装から写さない。
const phases: ConsultState['phase'][] = ['idle', 'sending', 'changed']
const states: ConsultState[] = []
for (const open of [false, true])
  for (const phase of phases) for (const epoch of [0, 1]) states.push({ open, phase, epoch })
const events: ConsultEvent[] = [
  { type: 'open' },
  { type: 'quote' },
  { type: 'close' },
  { type: 'unquote' },
  { type: 'type' },
  { type: 'suggest' },
  { type: 'select' },
  { type: 'navigate' },
  { type: 'reload' },
  { type: 'tick' },
  { type: 'reset' },
  { type: 'abandon' },
  { type: 'reply', epoch: 0 },
  { type: 'reply', epoch: 1 },
  { type: 'failed', epoch: 0 },
  { type: 'failed', epoch: 1 },
  { type: 'changed', epoch: 0 },
  { type: 'changed', epoch: 1 },
  { type: 'send', hasText: true, busy: false },
  { type: 'send', hasText: false, busy: false },
  { type: 'send', hasText: true, busy: true },
  { type: 'resend', busy: false },
  { type: 'resend', busy: true },
]

describe('状態遷移: 本人の操作以外では送らない（全状態 × 全出来事）', () => {
  for (const s of states)
    for (const e of events)
      it(`${JSON.stringify(s)} + ${JSON.stringify(e)}`, () => {
        const r = consultStep(s, e)
        const allowed =
          s.open &&
          ((e.type === 'send' && e.hasText && !e.busy && s.phase === 'idle') ||
            (e.type === 'resend' && !e.busy && s.phase === 'changed'))
        expect(r.send).toBe(allowed)
        if (allowed) expect(r.state.phase).toBe('sending')
        // sending へ入るのは send・resend だけ
        if (r.state.phase === 'sending' && s.phase !== 'sending') expect(['send', 'resend']).toContain(e.type)
      })
})

describe('状態遷移: 個別の決まり', () => {
  const open: ConsultState = { open: true, phase: 'idle', epoch: 0 }
  it('コハコに相談・選んだ所を聞くは欄を開くだけ', () => {
    expect(consultStep(initialConsult(), { type: 'open' })).toEqual({ state: open, send: false })
    expect(consultStep(initialConsult(), { type: 'quote' })).toEqual({ state: open, send: false })
  })
  it('返事・失敗で sending から idle へ戻る。番号の違う応答は捨てる', () => {
    const sending: ConsultState = { open: true, phase: 'sending', epoch: 1 }
    expect(consultStep(sending, { type: 'reply', epoch: 1 }).state.phase).toBe('idle')
    expect(consultStep(sending, { type: 'failed', epoch: 1 }).state.phase).toBe('idle')
    expect(consultStep(sending, { type: 'reply', epoch: 0 }).state).toEqual(sending)
    expect(consultStep(sending, { type: 'changed', epoch: 0 }).state).toEqual(sending)
    expect(consultStep(sending, { type: 'changed', epoch: 1 }).state.phase).toBe('changed')
  })
  it('閉じても返事待ちは続き、閉じたまま返事が届く', () => {
    const r = consultStep({ open: true, phase: 'sending', epoch: 0 }, { type: 'close' })
    expect(r.state).toEqual({ open: false, phase: 'sending', epoch: 0 })
    expect(consultStep(r.state, { type: 'reply', epoch: 0 }).state).toEqual({ open: false, phase: 'idle', epoch: 0 })
  })
  it('新しい相談は idle の時だけで、番号を進める（前の返事を出さない）', () => {
    expect(consultStep(open, { type: 'reset' }).state).toEqual({ open: true, phase: 'idle', epoch: 1 })
    const sending: ConsultState = { open: true, phase: 'sending', epoch: 0 }
    expect(consultStep(sending, { type: 'reset' }).state).toEqual(sending)
    const after = consultStep(open, { type: 'reset' }).state
    expect(consultStep({ ...after, phase: 'sending' }, { type: 'reply', epoch: 0 }).state.phase).toBe('sending')
  })
  it('やめる は changed から idle へ', () => {
    expect(consultStep({ open: true, phase: 'changed', epoch: 0 }, { type: 'abandon' }).state.phase).toBe('idle')
  })
})

describe('画面の文言', () => {
  // 長いノートの節: 名前と大きさを出す（仕様「節の選び方」）。
  const memo: Chunk = { kind: 'section', title: '決めること', label: '決めること', hash: 'h1', bytes: 3072 }
  it('送る前の渡すもの（全文・一部）と、渡し済み', () => {
    expect(consultScope({ bytes: 4096, delivered: null, quote: true, version: 'v1', chunk: undefined })).toEqual({
      line: '送信すると コハコへ渡るもの: このノートの本文（全文・4 KB）／選んだ所／質問。送信するまで、何も渡しません。',
      expect: 'full',
    })
    expect(consultScope({ bytes: 98_304, delivered: null, quote: false, version: 'v1', chunk: memo })).toEqual({
      line: '長いノートです（96 KB）。渡すのは、見出しの一覧と、見ている節の『決めること』の節（3 KB）だけです。ほかの節について聞く時は、その節を開いてから送ってください。',
      expect: 'section',
      sectionHash: 'h1',
    })
    expect(
      consultScope({
        bytes: 4096,
        delivered: { version: 'v1', full: true, sections: [] },
        quote: false,
        version: 'v1',
        chunk: undefined,
      }),
    ).toEqual({ line: 'ノートの本文は渡し済みです。次からは質問と選んだ所だけを渡します。', expect: 'full' })
    expect(
      consultScope({
        bytes: 98_304,
        delivered: { version: 'v1', full: false, sections: ['h1'], titles: ['決めること'] },
        quote: false,
        version: 'v1',
        chunk: memo,
      }),
    ).toEqual({
      line: '見出しの一覧と『決めること』の節（3 KB）は渡し済みです。次からは質問と選んだ所だけを渡します。',
      expect: 'section',
      sectionHash: 'h1',
    })
  })
  it('例 6b: 冒頭・見出しの無い長いノート・24 KB を超える節は、渡る分を名前で出す', () => {
    expect(chunkName({ kind: 'intro', title: '冒頭', label: '冒頭', hash: 'x', bytes: 2048 })).toBe('冒頭（2 KB）')
    expect(chunkName({ kind: 'intro', title: '冒頭', label: '冒頭', hash: 'x', bytes: 60_000 })).toBe(
      '冒頭の先頭 24 KB',
    )
    expect(chunkName({ ...memo, label: 'Notes', bytes: 30_000 })).toBe('『Notes』の節の先頭 24 KB')
    expect(chunkName({ ...memo, label: 'メモ（2つ目）' })).toBe('『メモ（2つ目）』の節（3 KB）')
  })
  it('節を決められない時は、見出しの一覧だけと出して outline で送る（先頭の節に置き換えない）', () => {
    expect(consultScope({ bytes: 98_304, delivered: null, quote: false, version: 'v1', chunk: undefined })).toEqual({
      line: '長いノートです（96 KB）。見ている節を確かめられないため、節の本文は渡さず、見出しの一覧だけを渡します。',
      expect: 'outline',
    })
    expect(consultScope({ bytes: 98_304, delivered: null, quote: true, version: 'v1', chunk: undefined }).line).toBe(
      '長いノートです（96 KB）。選んだ所の節を確かめられないため、節の本文は渡さず、見出しの一覧と選んだ所だけを渡します。',
    )
  })
  it('失敗の表示', () => {
    expect(consultFailure(409, 'note_changed')).toEqual({
      text: 'ノートが書き換わっています。この質問は送っていません。読み直すと、新しい内容で相談を続けられます。',
      action: 'reload',
    })
    expect(consultFailure(429, 'busy')).toEqual({ text: '前の相談の返事を待っています', action: 'none' })
    expect(consultFailure(401, '')).toEqual({ text: 'Cloudflare Access でログインし直してください。', action: 'none' })
    expect(consultFailure(503, 'note_unavailable')).toEqual({
      text: 'ノートを確認できないため、送っていません',
      action: 'resend',
    })
    expect(consultFailure(404, 'not_found')).toEqual({ text: 'ノートが見つかりません', action: 'none' })
    expect(consultFailure(200, 'hermes_unavailable')).toEqual({ text: '送れませんでした', action: 'resend' })
    expect(consultFailure(200, 'delivery_unconfirmed')).toEqual({
      text: '届いたか確認できませんでした',
      action: 'none',
    })
    expect(consultFailure(200, 'cancelled')).toEqual({ text: '止めました', action: 'none' })
    expect(consultFailure(200, 'tool_blocked')).toEqual({
      text: 'この相談では道具を使えないため、止めました。頼み事はいつもの会話でお願いします。',
      action: 'none',
    })
  })
})

describe('読み直して送る: 押した時のノート・質問・引用・出していた範囲だけ送る（仕様「条件と例外」）', () => {
  const snap: ResendSnap = {
    path: 'A.md',
    nav: 3,
    text: '質問1',
    quote: { text: '選んだ所', sectionHash: 'h-quote' },
    expect: 'section',
    sectionHash: 'h-quote',
  }
  const now = (
    o: Partial<{
      path: string | undefined
      nav: number
      current: { path: string; version: string } | null
      bodyText: string
    }> = {},
  ) => ({
    path: 'A.md',
    nav: 3,
    current: { path: 'A.md', version: 'v2' },
    bodyText: '本文 選んだ所 本文',
    ...o,
  })
  it('押した時と同じノートが読めている時は、押した時の質問・引用・出していた節（中身のハッシュ）と新しい版で送る', () => {
    expect(resendAfterReload(snap, now())).toEqual({
      ok: true,
      path: 'A.md',
      version: 'v2',
      text: '質問1',
      selection: { text: '選んだ所' },
      expect: 'section',
      sectionHash: 'h-quote',
    })
    expect(resendAfterReload({ path: 'A.md', nav: 3, text: '質問1', expect: 'outline' }, now())).toEqual({
      ok: true,
      path: 'A.md',
      version: 'v2',
      text: '質問1',
      expect: 'outline',
    })
  })
  it('押した後に入力欄へ書いた文は送らない（入力欄は判定に使わない）', () => {
    const r = resendAfterReload(snap, now())
    expect(r.ok && r.text).toBe('質問1')
  })
  it('読み直しの間に B を開いた・閉じた（B の下書き・版・本文は送らない）', () => {
    expect(resendAfterReload(snap, now({ path: 'B.md', nav: 4, current: { path: 'B.md', version: 'b1' } }))).toEqual({
      ok: false,
      reason: 'moved',
    })
    expect(resendAfterReload(snap, now({ path: undefined, nav: 4, current: null }))).toEqual({
      ok: false,
      reason: 'moved',
    })
  })
  it('A→B→A と戻ってきても送らない（途中で移った）', () => {
    expect(resendAfterReload(snap, now({ nav: 5 }))).toEqual({ ok: false, reason: 'moved' })
  })
  it('まだ読めていない・押した時にノートが無い', () => {
    expect(resendAfterReload(snap, now({ current: null }))).toEqual({ ok: false, reason: 'moved' })
    expect(resendAfterReload(null, now())).toEqual({ ok: false, reason: 'moved' })
  })
  it('選んだ所が新しい本文に無い時は送らない', () => {
    expect(resendAfterReload(snap, now({ bodyText: '別の本文' }))).toEqual({ ok: false, reason: 'quote' })
  })
  it('押した時の質問が空なら送らない', () => {
    expect(resendAfterReload({ ...snap, text: '' }, now())).toEqual({ ok: false, reason: 'empty' })
  })
})

describe('送った後に別のノートへ移った時の応答（仕様「条件と例外」）', () => {
  it('送ったノート・移動の回数が今と同じ時だけ、書き換わりの警告（読み直して送る）を出す', () => {
    expect(afterSendResponse({ path: 'A.md', nav: 3 }, { path: 'A.md', nav: 3 })).toBe('show')
  })
  it('A の返事待ちの間に B へ移った・閉じた・A→B→A と戻った時は、遅れて届いた A の応答で警告を出さない', () => {
    expect(afterSendResponse({ path: 'A.md', nav: 3 }, { path: 'B.md', nav: 4 })).toBe('drop')
    expect(afterSendResponse({ path: 'A.md', nav: 3 }, { path: undefined, nav: 4 })).toBe('drop')
    expect(afterSendResponse({ path: 'A.md', nav: 3 }, { path: 'A.md', nav: 5 })).toBe('drop')
  })
  it('書き換わりの警告が出ている時にノートを移ると、警告をやめて送れる状態に戻る', () => {
    expect(consultStep({ open: true, phase: 'changed', epoch: 0 }, { type: 'navigate' })).toEqual({
      state: { open: true, phase: 'idle', epoch: 0 },
      send: false,
    })
    expect(consultStep({ open: true, phase: 'sending', epoch: 0 }, { type: 'navigate' }).state.phase).toBe('sending')
  })
})

describe('渡し済みの表示は版が同じ時だけ（仕様「画面」）', () => {
  const a: Chunk = { kind: 'section', title: 'A', label: 'A', hash: 'hA', bytes: 1024 }
  it('例: 全文を渡した後にノートが書き換わったら、渡し済みと言わず新しい本文を渡すと出す', () => {
    expect(
      consultScope({
        bytes: 4096,
        delivered: { version: 'v1', full: true, sections: [] },
        quote: false,
        version: 'v2',
        chunk: undefined,
      }),
    ).toEqual({
      line: '送信すると コハコへ渡るもの: このノートの本文（全文・4 KB）／質問。送信するまで、何も渡しません。',
      expect: 'full',
    })
    expect(
      consultScope({
        bytes: 98_304,
        delivered: { version: 'v1', full: false, sections: ['hA'], titles: ['A'] },
        quote: false,
        version: 'v2',
        chunk: a,
      }).line,
    ).toBe(
      '長いノートです（96 KB）。渡すのは、見出しの一覧と、見ている節の『A』の節（1 KB）だけです。ほかの節について聞く時は、その節を開いてから送ってください。',
    )
    // 版が分からない渡し済みも、渡し済みとは言わない。
    expect(
      consultScope({
        bytes: 4096,
        delivered: { full: true, sections: [] },
        quote: false,
        version: 'v1',
        chunk: undefined,
      }).line,
    ).toContain('このノートの本文（全文')
  })
  it('見出しの一覧だけ・別の節を渡した後', () => {
    expect(
      consultScope({
        bytes: 98_304,
        delivered: { version: 'v1', full: false, sections: ['hB'], titles: ['B'] },
        quote: false,
        version: 'v1',
        chunk: a,
      }),
    ).toEqual({
      line: '見出しの一覧は渡し済みです。送ると、見ている節の『A』の節（1 KB）を新しく渡します。ほかの節について聞く時は、その節を開いてから送ってください。',
      expect: 'section',
      sectionHash: 'hA',
    })
  })
  it('入力全体が大きすぎる時は送っていないと出す', () => {
    expect(consultFailure(413, 'input_too_large')).toEqual({
      text: '質問と選んだ所が長いため、送っていません。選ぶ所を短くしてください。',
      action: 'none',
    })
  })
})

describe('もう一度送る: 失敗を出したノートで、移っていない時だけ（仕様「条件と例外」）', () => {
  const pa = { requestId: 'r1', path: 'A.md', version: 'v', text: 'q' }
  it('A で失敗を出し、A のままなら A の依頼を送り直す', () => {
    expect(mayResend({ path: 'A.md', nav: 3 }, pa, { path: 'A.md', nav: 3 })).toBe(pa)
  })
  it('例: A の返事待ちの間に B へ移った・閉じた・戻ってきた後は、A の依頼を送らない', () => {
    expect(mayResend({ path: 'A.md', nav: 3 }, pa, { path: 'B.md', nav: 4 })).toBeNull()
    expect(mayResend({ path: 'A.md', nav: 3 }, pa, { path: undefined, nav: 4 })).toBeNull()
    expect(mayResend({ path: 'A.md', nav: 3 }, pa, { path: 'A.md', nav: 5 })).toBeNull()
  })
  it('失敗を出していない・失敗したノートと依頼のノートが違う時は送らない', () => {
    expect(mayResend(null, pa, { path: 'A.md', nav: 3 })).toBeNull()
    expect(mayResend({ path: 'B.md', nav: 3 }, pa, { path: 'B.md', nav: 3 })).toBeNull()
    expect(mayResend({ path: 'A.md', nav: 3 }, null, { path: 'A.md', nav: 3 })).toBeNull()
  })
})

describe('節の中身のハッシュ（BFF と同じ計算。節は中身で選ぶ）', () => {
  it('SHA-256 は node:crypto と同じ値（日本語・空・64 バイト境界）', () => {
    for (const s of ['', 'abc', 'あいう\n', 'x'.repeat(55), 'x'.repeat(56), 'x'.repeat(64), 'い'.repeat(5000)])
      expect(sha256Hex(s)).toBe(createHash('sha256').update(s, 'utf8').digest('hex'))
  })
  it('見ている節: 上端（＋24px）より上の最後の見出し。1 つも無ければ -1（冒頭）で、最初の見出しに置き換えない', () => {
    expect(lastHeadingAbove([0, 500, 900], 0)).toBe(0)
    expect(lastHeadingAbove([-800, -100, 300], 0)).toBe(1)
    expect(lastHeadingAbove([24, 400], 0)).toBe(0)
    expect(lastHeadingAbove([25, 400], 0)).toBe(-1)
    expect(lastHeadingAbove([], 0)).toBe(-1)
  })
  it('描いた見出しと本文の節が数・名前とも合う時だけ節を決める', () => {
    const t = '前置き\n\n# 題\n\nx\n\n## Team_A\n\ny\n'
    const c = noteChunks(t)
    expect(chunkAt(c, ['題', 'Team_A'], -1)?.kind).toBe('intro')
    expect(chunkAt(c, ['題', 'Team_A'], 1)?.hash).toBe(sha256Hex('## Team_A\n\ny'))
    expect(chunkAt(c, ['題'], 0)).toBeUndefined()
    expect(chunkAt(c, ['題', '別'], 1)).toBeUndefined()
    // 冒頭が無いノートで最初の見出しより前を見ている → 決めない（先頭の節にしない）。
    expect(chunkAt(noteChunks('# 題\n\nx\n'), ['題'], -1)).toBeUndefined()
  })
})

describe('画面と BFF で冒頭・節の切り方が同じ（合成ノート）', () => {
  // BFF の note-chat.test.ts と同じ合成ノート。frontmatter・``` の囲み・引用の中の # は見出しにしない。
  const FX =
    '---\ntags: [a]\n# yaml\n---\n# 合成ノート\n\n本文\n\n## Team_A の **決めること**\n\n```\n# 囲みの中\n```\n\n## TeamA と [[Projects/x/設計.md|設計]] と [[Projects/y/メモ]]\n\n- 項目\n\n### `code` と [リンク](https://example.com) ##\n\n> # 引用の中\n\n## Team_A の **決めること**\n'
  const textOf = (nodes: Inline[]): string => nodes.map((n) => (n.children ? textOf(n.children) : n.text)).join('')
  it('冒頭と節のハッシュが BFF と同じ固定値になり、プレビューが描く見出しと突き合わせられる', () => {
    const chunks = noteChunks(FX)
    const digest = sha256Hex(chunks.map((c) => `${c.kind}:${c.label}:${c.hash}:${c.bytes}`).join('\n'))
    // BFF の note-chat.test.ts CHUNKS_SAMPLE と同じ値。
    expect(digest).toBe('96e4ad8fa7674d917445a84feda0b18f6225616ff8928a5809e225fde5b1c657')
    const heads = parseMarkdown(splitFrontmatter(FX).body, { preview: true })
      .filter((b) => b.type === 'heading')
      .map((b) => textOf(b.inline ?? []))
    expect(heads).toHaveLength(5)
    expect(chunkAt(chunks, heads, 4)?.label).toBe('TeamA の 決めること（2つ目）')
    expect(chunkAt(chunks, heads, -1)?.label).toBe('冒頭')
  })
})

describe('選んだ所は、選んだノートで移っていない時だけ使う（仕様「条件と例外」）', () => {
  const cap = { quote: { text: 'A の文' }, path: 'A.md', nav: 2 }
  it('同じノート・同じ移動の回数なら使う', () => {
    expect(selectionFor(cap, { path: 'A.md', nav: 2 })).toEqual({ text: 'A の文' })
  })
  it('A で選んだ後に B を開いた（読み込み中も含む）・A→B→A と戻った時は使わない', () => {
    expect(selectionFor(cap, { path: 'B.md', nav: 3 })).toBeNull()
    expect(selectionFor(cap, { path: 'A.md', nav: 4 })).toBeNull()
    expect(selectionFor(cap, { path: undefined, nav: 3 })).toBeNull()
    expect(selectionFor(null, { path: 'A.md', nav: 2 })).toBeNull()
  })
})
describe('画面が表示した渡し済みの範囲を BFF へ伝える（仕様「BFF の口」known）', () => {
  const d = { version: 'v1', full: true, sections: [] }
  it('今の版の渡し済みだけを伝える。版が違えば伝えない（「新しく渡す」と表示している）', () => {
    expect(knownFor(d, 'v1')).toEqual(d)
    expect(knownFor(d, 'v2')).toBeUndefined()
    expect(knownFor(null, 'v1')).toBeUndefined()
  })
})
describe('送らなかった時の表示（scope_changed・quote_mismatch）', () => {
  it('渡し済みの範囲が変わった・選んだ所がノートに無い時は、送っていないと伝え、自動では送り直さない', () => {
    const a = consultFailure(409, 'scope_changed')
    expect(a.action).toBe('none')
    expect(a.text).toContain('送っていません')
    const b = consultFailure(409, 'quote_mismatch')
    expect(b.action).toBe('none')
    expect(b.text).toContain('送っていません')
  })
})
describe('見ていた節が書き換わった時の表示（section_changed）', () => {
  it('例 6d: 送っていないと伝え、自動では送り直さない', () => {
    expect(consultFailure(409, 'section_changed')).toEqual({
      text: '見ていた節が書き換わりました。この質問は送っていません。上の「渡るもの」を確かめて、もう一度送ってください。',
      action: 'none',
    })
  })
})

// 段 3（BOXP-1144）: vault note-consult-spec.md「段 3: 調べる・書く」の仕組み・例 S1〜S6 から。
describe('段 3: 使った道具の表示と書き込みの確認', () => {
  it('使った道具は種類の名前を日本語で並べる（知らない道具は名前のまま）', () => {
    expect(toolsLabel(['search_files', 'read_file', 'web_search'])).toBe(
      '使った道具: ノートの検索・ノートの読み取り・Web 検索',
    )
    expect(toolsLabel(['write_file', 'patch'])).toBe('使った道具: ノートの作成・ノートの書き換え')
    expect(toolsLabel(['mcp_x'])).toBe('使った道具: mcp_x')
    expect(toolsLabel([])).toBe('')
    expect(toolsLabel(undefined)).toBe('')
  })
  it('確認のカードの見出しは、作成と書き換えで分ける', () => {
    expect(approvalHeading('write_file')).toBe('新しいノートを作ります。パスと中身を確かめてください')
    expect(approvalHeading('patch')).toBe('ノートを書き換えます。前と後を確かめてください')
  })
})

describe('段 3: 読み込み直した後の返事待ち（確認のカードを出し直す）', () => {
  it('adopt: 返事待ちの依頼を BFF から見つけたら、送らずに返事待ちへ（止める・確認のカードを出せる）', () => {
    const idle = { open: true, phase: 'idle' as const, epoch: 2 }
    expect(consultStep(idle, { type: 'adopt' })).toEqual({ state: { ...idle, phase: 'sending' }, send: false })
    const sending = { ...idle, phase: 'sending' as const }
    expect(consultStep(sending, { type: 'adopt' })).toEqual({ state: sending, send: false })
    const changed = { ...idle, phase: 'changed' as const }
    expect(consultStep(changed, { type: 'adopt' })).toEqual({ state: changed, send: false })
  })
})
