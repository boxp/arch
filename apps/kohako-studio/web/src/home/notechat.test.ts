import { describe, expect, it } from 'vitest'
import {
  type ConsultEvent,
  type ConsultState,
  consultFailure,
  consultScopeLine,
  consultStep,
  initialConsult,
  afterSendResponse,
  headingNth,
  resendAfterReload,
} from './notechat'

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
  it('送る前の渡すもの（全文・一部）と、渡し済み', () => {
    expect(consultScopeLine({ bytes: 4096, delivered: null, quote: true })).toBe(
      '送信すると コハコへ渡るもの: このノートの本文（全文・4 KB）／選んだ所／質問。送信するまで、何も渡しません。',
    )
    expect(consultScopeLine({ bytes: 98_304, delivered: null, quote: false })).toBe(
      '長いノートです（96 KB）。渡すのは、見出しの一覧と、いま見ている節だけです。ほかの節について聞く時は、その節を開いてから送ってください。',
    )
    expect(consultScopeLine({ bytes: 4096, delivered: { full: true, sections: [] }, quote: false })).toBe(
      'ノートの本文は渡し済みです。次からは質問と選んだ所だけを渡します。',
    )
    expect(
      consultScopeLine({ bytes: 98_304, delivered: { full: false, sections: ['決めること'] }, quote: false }),
    ).toBe('見出しの一覧と『決めること』の節は渡し済みです。ほかの節を見て送ると、その節を新しく渡します。')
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

describe('読み直して送る: 押した時のノート・質問・引用だけ送る（仕様「条件と例外」）', () => {
  const snap = { path: 'A.md', nav: 3, text: '質問1', quote: { text: '選んだ所' }, section: '見出し 2' }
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
  it('押した時と同じノートが読めている時は、押した時の質問・引用・節と新しい版で送る', () => {
    expect(resendAfterReload(snap, now())).toEqual({
      ok: true,
      path: 'A.md',
      version: 'v2',
      text: '質問1',
      selection: { text: '選んだ所' },
      section: '見出し 2',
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

describe('同じ名前の見出しの何番目か（一部だけ渡すノートで別の節を渡さない）', () => {
  it('前にある同じ名前の見出しの数を数える（空白の違いは同じとみなす）', () => {
    const hs = ['T', 'メモ', '間', ' メモ ', 'メモ']
    expect(headingNth(hs, 0)).toBe(0)
    expect(headingNth(hs, 1)).toBe(0)
    expect(headingNth(hs, 2)).toBe(0)
    expect(headingNth(hs, 3)).toBe(1)
    expect(headingNth(hs, 4)).toBe(2)
  })
})
