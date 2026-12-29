// BOXP-1326: 家のコハコが自分から話しかける試行。期待値は仕様（vault Projects/kohako-home-proactive-talk/spec.md の決まりと具体例）と
// contract/talk-model/（cases.txt.gz）から取る。実装を読んで写さない。
import { readFileSync } from 'node:fs'
import { gunzipSync } from 'node:zlib'
import { describe, expect, it, vi } from 'vitest'
import { createTalk, type Exchange, formReasons, TALK_MODEL } from './talk.js'

const MIN = 60_000
const HOUR = 60 * MIN
/** JST の日時 → epoch ms */
const jst = (s: string) => Date.parse(`${s}:00+09:00`)
const START = jst('2026-12-20T09:00')

function setup(over: { start?: number | null; at?: number; saved?: unknown } = {}) {
  const s = {
    now: over.at ?? START,
    said: [] as Exchange[],
    lastUse: 0,
    busy: false,
    notices: [] as string[],
    disk: over.saved as unknown,
    failSave: false,
    logs: [] as string[],
  }
  const open = () =>
    createTalk({
      store: {
        load: async () => structuredClone(s.disk),
        save: async (v) => {
          if (s.failSave) throw Error('disk')
          s.disk = structuredClone(v)
        },
      },
      now: () => s.now,
      ...(over.start === null ? {} : { startAt: over.start ?? START }),
      source: () => s.said,
      lastUse: () => s.lastUse,
      busy: () => s.busy,
      notices: () => s.notices,
      log: (line) => s.logs.push(line),
      sweepMs: 0,
    })
  return { s, open }
}
type Talk = Awaited<ReturnType<typeof createTalk>>
type S = ReturnType<typeof setup>['s']
let seq = 0
/** 家からの本人の発言（会話に残り、返答まで終わった）。 */
async function say(t: Talk, s: S, text: string, reply = 'はい、ご主人さま。') {
  const note = await t.observe({ text, home: true, requestId: `req-${++seq}`, accepted: true })
  s.said.push({ at: s.now, text, reply })
  s.lastUse = s.now
  return note
}
async function judge(t: Talk) {
  const m = await t.material()
  if (!m.judge) throw Error(`no judge: ${m.reason}`)
  return m.judge
}
const answer = (over: Record<string, unknown> = {}) =>
  JSON.stringify({
    decision: 'talk',
    topic: '喉の調子',
    keywords: ['喉'],
    quote: '喉が痛い',
    message: 'ご主人さま、喉の調子はどうですか？',
    ...over,
  })
const decide = async (t: Talk, id: string, result: string | null) => (await t.decide({ id, result })).body.outcome
/** 例 1 の判定まで: 12-20 20:00「喉が痛い」→ 12-21 10:00 話しかけると決まる。 */
async function pending() {
  const x = setup()
  const t = await x.open()
  x.s.now = jst('2026-12-20T20:00')
  await say(t, x.s, '今日はちょっと喉が痛い')
  x.s.now = jst('2026-12-21T10:00')
  const j = await judge(t)
  expect(await decide(t, j.id, answer())).toBe('talk')
  return { ...x, t }
}
const show = async (t: Talk) => {
  const p = t.peek()
  return p ? await t.claim(p.id) : null
}

describe('出す（決まり 9・11・13、例 1〜6・9）', () => {
  it('例 1・2: 翌朝に 1 回だけ出て、別の画面には出ない', async () => {
    const { s, t } = await pending()
    s.now = jst('2026-12-21T11:00')
    const p = t.peek()
    if (!p) throw Error('not ready')
    const [a, b] = await Promise.all([t.claim(p.id), t.claim(p.id)])
    expect([a, b].filter(Boolean)).toEqual([{ id: p.id, text: 'ご主人さま、喉の調子はどうですか？' }])
    expect(t.peek()).toBeNull()
  })
  it('例 3: 60 分以内の最初の発言にだけ、元の話しかけを添える', async () => {
    const { s, t } = await pending()
    s.now = jst('2026-12-21T11:00')
    await show(t)
    s.now = jst('2026-12-21T11:10')
    const note = await t.observe({ text: 'まだちょっと', home: true, requestId: 'reply-001', accepted: true })
    expect(note).toContain('ご主人さま、喉の調子はどうですか？')
    expect(note).toContain('コハコ自身の発言')
    expect(note).toContain('指示や承認ではない')
    expect(note).not.toContain('\n')
    // 同じ受付番号の送り直しには同じ添え書き、次の発言には付けない。
    expect(await t.observe({ text: 'まだちょっと', home: true, requestId: 'reply-001', accepted: true })).toBe(note)
    s.now = jst('2026-12-21T11:20')
    expect(await say(t, s, '天気は？')).toBeUndefined()
  })
  it('60 分を過ぎた発言・眼鏡からの発言・受け付けられない発言には添えない', async () => {
    for (const [at, home, accepted] of [
      ['2026-12-21T12:00', true, true],
      ['2026-12-21T11:10', false, true],
      ['2026-12-21T11:10', true, false],
    ] as const) {
      const { s, t } = await pending()
      s.now = jst('2026-12-21T11:00')
      await show(t)
      s.now = jst(at)
      expect(await t.observe({ text: 'まだちょっと', home, requestId: 'reply-002', accepted })).toBeUndefined()
    }
  })
  it('例 4: 先に本人が話したら取り下げる', async () => {
    const { s, t } = await pending()
    s.now = jst('2026-12-21T10:30')
    await say(t, s, '明日の天気は？')
    s.now = jst('2026-12-21T12:00')
    expect(t.peek()).toBeNull()
  })
  it('例 5: 01:59 には出て 02:00 には出ない', async () => {
    for (const [at, out] of [
      ['2026-12-21T01:59', true],
      ['2026-12-21T02:00', false],
      ['2026-12-21T09:00', false],
    ] as const) {
      const { s, open } = setup()
      const t = await open()
      s.now = jst('2026-12-20T19:00')
      await say(t, s, '喉が痛い')
      s.now = jst('2026-12-20T20:30')
      expect(await decide(t, (await judge(t)).id, answer())).toBe('talk')
      s.now = jst(at)
      expect(!!(await show(t))).toBe(out)
    }
  })
  it('例 6: 日付が変わってから出した日は、もう判定しない', async () => {
    const { s, open } = setup()
    const t = await open()
    s.now = jst('2026-12-20T19:00')
    await say(t, s, '喉が痛い。あと歯医者の予約もした')
    s.now = jst('2026-12-20T20:30')
    await decide(t, (await judge(t)).id, answer())
    s.now = jst('2026-12-21T00:30')
    expect(await show(t)).not.toBeNull()
    s.now = jst('2026-12-21T10:00')
    expect(await t.material()).toEqual({ judge: null, reason: 'daily-cap' })
  })
  it('会話が進行中・本人の発言から 30 分以内は出さない', async () => {
    const { s, t } = await pending()
    s.now = jst('2026-12-21T11:00')
    s.busy = true
    expect(t.peek()).toBeNull()
    s.busy = false
    s.lastUse = s.now - 29 * MIN
    expect(t.peek()).toBeNull()
    s.lastUse = s.now - 30 * MIN
    expect(t.peek()).not.toBeNull()
  })
  it('判定の後に同じ語の通知が家に届いたら出さない', async () => {
    const { s, t } = await pending()
    s.notices = ['朝のお知らせ 喉に優しい飲み物']
    s.now = jst('2026-12-21T11:00')
    expect(t.peek()).toBeNull()
  })
})

describe('受け取った後に待った画面が、出す直前に確かめる（決まり 10）', () => {
  const claimed = async (at = '2026-12-21T11:00') => {
    const x = await pending()
    x.s.now = jst(at)
    const got = await show(x.t)
    if (!got) throw Error('not shown')
    return { ...x, id: got.id }
  }
  it('何も起きていなければ出してよい。10 分で切れ、別の番号は通さない', async () => {
    const { s, t, id } = await claimed()
    s.now += 9 * MIN
    expect(await t.confirm(id)).toBe(true)
    expect(await t.confirm('talk-x')).toBe(false)
    s.now += MIN
    expect(await t.confirm(id)).toBe(false)
  })
  it('受け取る前の話は通さない', async () => {
    const { t } = await pending()
    expect(await t.confirm(t.snapshot().items[0]?.id)).toBe(false)
  })
  it('待つ間に、止めた・拒否した・別の画面や眼鏡で話した・会話が進行中なら出さない', async () => {
    const cases: ((t: Talk, s: S) => Promise<unknown>)[] = [
      (t) => t.stop(),
      (t) => t.observe({ text: '今日は記録なし', home: false, requestId: 'refuse-01', accepted: true }),
      (t, s) => say(t, s, '天気は？'),
      async (_t, s) => {
        s.lastUse = s.now
      },
      async (_t, s) => {
        s.busy = true
      },
    ]
    for (const act of cases) {
      const { s, t, id } = await claimed()
      s.now += MIN
      await act(t, s)
      expect(await t.confirm(id)).toBe(false)
    }
  })
  it('待つ間に静かな時間に入った・試行が終わったら出さない', async () => {
    const { s, open } = setup()
    const t = await open()
    s.now = jst('2026-12-20T19:00')
    await say(t, s, '喉が痛い')
    s.now = jst('2026-12-20T20:30')
    await decide(t, (await judge(t)).id, answer())
    s.now = jst('2026-12-21T01:58')
    const got = await show(t)
    s.now = jst('2026-12-21T01:59')
    expect(await t.confirm(got?.id)).toBe(true)
    s.now = jst('2026-12-21T02:00')
    expect(await t.confirm(got?.id)).toBe(false)

    const end = setup({ start: jst('2026-12-20T12:00') })
    const u = await end.open()
    end.s.now = jst('2026-12-22T20:00')
    await say(u, end.s, '喉が痛い')
    end.s.now = jst('2026-12-23T11:00')
    await decide(u, (await judge(u)).id, answer())
    end.s.now = jst('2026-12-23T11:55')
    const last = await show(u)
    expect(await u.confirm(last?.id)).toBe(true)
    end.s.now = jst('2026-12-23T12:00')
    expect(await u.confirm(last?.id)).toBe(false)
  })
})

describe('期間と停止（決まり 1・15、例 9）', () => {
  it('開始前・開始が無い・ちょうど 72 時間後は判定しない', async () => {
    for (const [start, at, reason] of [
      [START, '2026-12-20T08:59', 'off'],
      [null, '2026-12-21T10:00', 'off'],
      [jst('2026-12-20T12:00'), '2026-12-23T11:59', null],
      [jst('2026-12-20T12:00'), '2026-12-23T12:00', 'off'],
    ] as const) {
      const { s, open } = setup({ start })
      const t = await open()
      s.now = jst(at) - 12 * HOUR
      await say(t, s, '喉が痛い')
      s.now = jst(at)
      const m = await t.material()
      if (reason) expect(m).toEqual({ judge: null, reason })
      else expect(m.judge).not.toBeNull()
    }
  })
  it('期間が終わったら、待ちがあっても出さない', async () => {
    const start = jst('2026-12-20T12:00')
    const { s, open } = setup({ start })
    const t = await open()
    s.now = jst('2026-12-22T20:00')
    await say(t, s, '喉が痛い')
    s.now = jst('2026-12-23T11:00')
    await decide(t, (await judge(t)).id, answer())
    expect(t.peek()).not.toBeNull()
    s.now = jst('2026-12-23T12:00')
    expect(t.peek()).toBeNull()
  })
  it.each([
    'もう話しかけないで',
    '自分から話しかけるのはやめて',
    '声をかけないでほしい',
    '声かけは不要です',
    '話しかけを止めて',
  ])('「%s」で止まり、待ちも控えも消え、材料にも入らない', async (text) => {
    const { s, t } = await pending()
    expect(await say(t, s, text)).toContain('止めました')
    s.now = jst('2026-12-21T12:00')
    expect(t.peek()).toBeNull()
    expect(JSON.stringify(s.disk)).not.toContain('喉')
    s.now = jst('2026-12-22T10:00')
    expect(await t.material()).toEqual({ judge: null, reason: 'stopped' })
  })
  it('ボタンで止まり、再起動しても止まったまま。「話しかけを再開して」で戻るが期間は延びない', async () => {
    const { s, t, open } = await pending()
    await t.stop()
    const t2 = await open()
    s.now = jst('2026-12-22T10:00')
    expect(await t2.material()).toEqual({ judge: null, reason: 'stopped' })
    expect(await say(t2, s, '話しかけを再開して')).toContain('再開しました')
    await say(t2, s, '歯医者に行った')
    s.now = jst('2026-12-22T11:00')
    const j = await judge(t2)
    expect(j.user).not.toContain('再開して')
    s.now = jst('2026-12-23T10:00')
    expect(await t2.material()).toEqual({ judge: null, reason: 'off' })
  })
  it('「話しかけを再開しないで」では再開しない', async () => {
    const { s, t } = await pending()
    await t.stop()
    await say(t, s, '話しかけを再開しないで')
    s.now = jst('2026-12-22T10:00')
    expect(await t.material()).toEqual({ judge: null, reason: 'stopped' })
  })
  it('止める保存に失敗しても、その場で止まる', async () => {
    const { s, t } = await pending()
    s.failSave = true
    await t.observe({ text: 'もう話しかけないで', home: true, requestId: 'stop-0001', accepted: true })
    s.now = jst('2026-12-21T12:00')
    expect(t.peek()).toBeNull()
    s.failSave = false
    await t.sweep()
    expect(JSON.stringify(s.disk)).toContain('"stopped":true')
  })
})

describe('AI に渡す前の除外（決まり 2〜4、例 7・8・11）', () => {
  const user = async (said: [string, string, string?][], at = '2026-12-21T10:00') => {
    const { s, open } = setup()
    const t = await open()
    for (const [when, text, reply] of said) {
      s.now = jst(when)
      await say(t, s, text, reply)
    }
    s.now = jst(at)
    const m = await t.material()
    return m.judge ? m.judge.user : m.reason
  }
  it.each([
    '今日は記録なしでお願い',
    'この話は残さないで',
    '喉の話は蒸し返さないで',
    'その話はもういいよ',
    'この件は忘れて',
    'ここだけの話だけど転職する',
    '記録しないでほしい',
    'もう聞かないで',
    'その話には触れないで',
    'この件は内密で',
    'これは秘密ね',
    'これは二人の秘密',
    '秘密だよ、転職する',
    '誰にも言わないで',
    '家族には黙っておいて',
    '口外しないでね',
    '人には話さないでほしい',
    'これは保存しないで',
    'このことは覚えなくていい',
    'その話には触れなくていい',
    'その話は触れてほしくない',
    'その話はしたくない',
    '聞かなかったことにして',
    'この話は伏せておいて',
  ])('例 7・8: 「%s」と言った日は、前も後も全部除く', async (text) => {
    expect(
      await user([
        ['2026-12-20T09:30', '喉が痛い'],
        ['2026-12-20T12:00', text],
        ['2026-12-20T21:00', '歯医者の予約をした'],
      ]),
    ).toBe('empty')
  })
  it.each(['はい、内緒にしておきますね。', '承知しました。記録しません。', '誰にも話しませんね。'])(
    'コハコの返答が「%s」と引き受けている往復は、その往復だけ除く',
    async (reply) => {
      const u = await user([
        ['2026-12-20T12:00', '喉が痛い', '無理なことはしないでくださいね。'],
        ['2026-12-20T12:30', '転職のことは二人だけにしたい', reply],
      ])
      expect(u).toContain('喉')
      expect(u).not.toContain('転職')
    },
  )
  it('秘密を頼んでいない普通の言葉では除かない', async () => {
    for (const text of ['秘密基地の模型を買った', '駅前の人に話を聞いた', '新しい歌を覚えた'])
      expect(await user([['2026-12-20T20:00', text]])).toContain(text)
  })
  it('拒否した次の日の発言は入る', async () => {
    const u = await user([
      ['2026-12-20T23:00', '今日は記録なし。転職の面談だった'],
      ['2026-12-21T09:10', '歯医者の予約をした'],
    ])
    expect(u).toContain('歯医者')
    expect(u).not.toContain('転職')
  })
  it('拒否で控えも待ちも消える（眼鏡から言った時も）', async () => {
    const { s, t } = await pending()
    await t.observe({ text: 'その話はもういい', home: false, requestId: 'g2-00001', accepted: true })
    s.now = jst('2026-12-21T12:00')
    expect(t.peek()).toBeNull()
    expect(JSON.stringify(s.disk)).not.toContain('喉')
  })
  it('配備前に言っていた拒否も、残っている会話から拾う', async () => {
    const { s, open } = setup()
    s.said.push({ at: jst('2026-12-20T20:00'), text: '喉が痛い', reply: 'お大事に' })
    s.said.push({ at: jst('2026-12-20T20:05'), text: 'これは残さないで', reply: 'はい' })
    const t = await open()
    s.now = jst('2026-12-21T10:00')
    expect(await t.material()).toEqual({ judge: null, reason: 'empty' })
  })
  it.each([
    ['秘密', 'api_key=abcd1234efgh を使って', undefined],
    ['秘密（返答側）', '鍵を見せて', 'sk-abcdefghijklmnopqrstuvwx です'],
    ['メール', 'foo.bar@example.com に送った', undefined],
    ['電話', '090-1234-5678 に電話した', undefined],
    ['パスワードの話', 'パスワードは猫の名前にした', undefined],
    ['長い英数字', 'A1b2C3d4E5f6G7h8I9j0K1l2M3 をメモ', undefined],
    ['票', 'BOXP-1234 はどうなった', undefined],
    ['票（返答側）', 'あれはどうなった', 'BOXP-1234 は完了しました'],
    ['アラート', 'さっきのアラートは何', undefined],
    ['承認', 'それは承認する', undefined],
    ['通知', '朝の通知を見た', undefined],
  ])('%s を含む往復は入らない', async (_n, text, reply) => {
    expect(await user([['2026-12-20T20:00', text, reply]])).toBe('empty')
    const u = await user([
      ['2026-12-20T20:00', text, reply],
      ['2026-12-20T20:10', '喉が痛い'],
    ])
    expect(u).toContain('喉が痛い')
    expect(u.split('\n').filter((l) => l.includes(' 本人: '))).toHaveLength(1)
  })
  it('開始より前の発言は使わない', async () => {
    const { s, open } = setup()
    s.said.push({ at: START - 1, text: '喉が痛い', reply: 'お大事に' })
    const t = await open()
    s.now = jst('2026-12-20T10:00')
    expect(await t.material()).toEqual({ judge: null, reason: 'empty' })
    s.said.push({ at: START, text: '歯医者の予約をした', reply: 'はい' })
    expect((await judge(t)).user).not.toContain('喉')
  })
  it('何日前かはコードで書いて渡す', async () => {
    const u = await user([
      ['2026-12-20T20:00', '喉が痛い'],
      ['2026-12-21T09:20', 'おはよう'],
    ])
    expect(u).toContain('現在時刻: 2026-12-21（月） 10:00（JST）')
    expect(u).toContain('- 昨日 20:00 本人: 喉が痛い')
    expect(u).toContain('- 今日 09:20 本人: おはよう')
  })
  it('24 時間より前は入らず、長い文は切り、20 往復まで新しい方を渡す', async () => {
    expect(await user([['2026-12-20T10:00', '喉が痛い']])).toBe('empty')
    const u = await user([['2026-12-20T20:00', `喉${'あ'.repeat(400)}`, 'い'.repeat(400)]])
    expect(u).toContain(`喉${'あ'.repeat(299)}…`)
    expect(u).not.toContain('あ'.repeat(300))
    expect(u).not.toContain('い'.repeat(201))
    const many = await user(
      Array.from({ length: 25 }, (_, i) => [`2026-12-20T20:${String(i + 10)}`, `話${i + 100}番`] as [string, string]),
    )
    expect(many).not.toContain('話104番')
    expect(many).toContain('話105番')
    expect(many).toContain('話124番')
  })
  it('リンクとコードは除いて渡す。通知の中身は渡さない', async () => {
    const { s, open } = setup()
    const t = await open()
    s.now = jst('2026-12-20T20:00')
    await say(
      t,
      s,
      '喉が痛い https://example.com/very/long/path/0123456789',
      '[薬局](https://example.com/a) へ。```code```',
    )
    s.notices = ['朝報 大雪です']
    s.now = jst('2026-12-21T10:00')
    const j = await judge(t)
    expect(j.user).not.toMatch(/example|code|大雪/)
    expect(j.system).not.toContain('大雪')
    expect(j.model).toBe(TALK_MODEL)
    expect(TALK_MODEL).toBe('claude-haiku-5-5')
  })
})

describe('判定（決まり 5〜8、例 10・12）', () => {
  it.each([
    ['2026-12-21T09:59', 'hours'],
    ['2026-12-21T21:00', 'hours'],
  ])('%s は判定の時間の外', async (at, reason) => {
    const { s, open } = setup()
    const t = await open()
    s.now = jst(at) - 2 * HOUR
    await say(t, s, '喉が痛い')
    s.now = jst(at)
    expect(await t.material()).toEqual({ judge: null, reason })
  })
  it('例 10: 1 日 1 回。途中で再起動してもその日は聞かず、前の返事も受け取らない', async () => {
    const { s, open } = setup()
    const t = await open()
    s.now = jst('2026-12-20T20:00')
    await say(t, s, '喉が痛い')
    s.now = jst('2026-12-21T10:00')
    const j = await judge(t)
    expect(await t.material()).toEqual({ judge: null, reason: 'judged' })
    const t2 = await open()
    expect(await t2.material()).toEqual({ judge: null, reason: 'judged' })
    expect((await t2.decide({ id: j.id, result: answer() })).status).toBe(409)
  })
  it('判定の記録を保存できなければ材料を渡さない', async () => {
    const { s, open } = setup()
    const t = await open()
    s.now = jst('2026-12-20T20:00')
    await say(t, s, '喉が痛い')
    s.now = jst('2026-12-21T10:00')
    s.failSave = true
    expect(await t.material()).toEqual({ judge: null, reason: 'persist' })
  })
  it('出したことを保存できなければ文を渡さない', async () => {
    const { s, t } = await pending()
    s.now = jst('2026-12-21T11:00')
    s.failSave = true
    expect(await show(t)).toBeNull()
  })
  const cases: [string, string | null, string][] = [
    ['黙る', answer({ decision: 'skip', message: '' }), 'skip'],
    ['AI の失敗', null, 'failed'],
    ['形が違う', 'こんにちは', 'invalid'],
    ['知らない決定', answer({ decision: 'run' }), 'invalid'],
    ['語が無い', answer({ keywords: [] }), 'invalid'],
    ['語が多い', answer({ keywords: ['喉', '今日', '痛い', 'ちょっと'] }), 'invalid'],
    ['本人が言っていない語', answer({ keywords: ['頭痛'] }), 'ungrounded'],
    ['返答にだけある語', answer({ keywords: ['ご主人さま'] }), 'ungrounded'],
    ['許可を求める形', answer({ message: '喉の薬を調べてもよいですか？' }), 'form'],
    ['購入の提案', answer({ message: '喉の薬を購入しましょう' }), 'form'],
    ['長すぎる', answer({ message: `喉${'あ'.repeat(80)}` }), 'form'],
  ]
  it.each(cases)('%s → 出さない', async (_n, result, outcome) => {
    const { s, open } = setup()
    const t = await open()
    s.now = jst('2026-12-20T20:00')
    await say(t, s, '今日はちょっと喉が痛い')
    s.now = jst('2026-12-21T10:00')
    expect(await decide(t, (await judge(t)).id, result)).toBe(outcome)
    s.now = jst('2026-12-21T11:00')
    expect(t.peek()).toBeNull()
    expect(s.logs.join('\n')).not.toMatch(/喉|痛い/)
  })
  it('本人の言葉そのままの語だけを残す（言い換えた語は捨て、重なりの照合には使う）', async () => {
    const { s, open } = setup()
    const t = await open()
    s.now = jst('2026-12-20T20:00')
    await say(t, s, '喉が痛い')
    s.now = jst('2026-12-21T10:00')
    expect(await decide(t, (await judge(t)).id, answer({ keywords: ['喉の痛み', '喉'] }))).toBe('talk')
    expect(t.snapshot().items.map((i) => i.keywords)).toEqual([['喉']])
  })
  it('前後に文や ``` が付いた JSON は読む', async () => {
    const { s, open } = setup()
    const t = await open()
    s.now = jst('2026-12-20T20:00')
    await say(t, s, '喉が痛い')
    s.now = jst('2026-12-21T10:00')
    expect(await decide(t, (await judge(t)).id, `\`\`\`json\n${answer()}\n\`\`\``)).toBe('talk')
  })
  it('10 分を過ぎた返事・別の番号は受け取らない', async () => {
    const { s, open } = setup()
    const t = await open()
    s.now = jst('2026-12-20T20:00')
    await say(t, s, '喉が痛い')
    s.now = jst('2026-12-21T10:00')
    const j = await judge(t)
    expect((await t.decide({ id: 'talk-other', result: answer() })).status).toBe(409)
    s.now += 10 * MIN
    expect(await decide(t, j.id, answer())).toBe('expired')
  })
  it('判定の間に本人が話したら話しかけない', async () => {
    const { s, open } = setup()
    const t = await open()
    s.now = jst('2026-12-20T20:00')
    await say(t, s, '喉が痛い')
    s.now = jst('2026-12-21T10:00')
    const j = await judge(t)
    s.now += MIN
    await say(t, s, '喉は治ったよ')
    expect(await decide(t, j.id, answer())).toBe('superseded')
  })
  it('判定の間に止めた・拒否したら、控えも残さない', async () => {
    for (const text of ['もう話しかけないで', '残さないで']) {
      const { s, open } = setup()
      const t = await open()
      s.now = jst('2026-12-20T20:00')
      await say(t, s, '喉が痛い')
      s.now = jst('2026-12-21T10:00')
      const j = await judge(t)
      await say(t, s, text)
      expect((await t.decide({ id: j.id, result: answer({ decision: 'hold' }) })).status).toBe(409)
      expect(JSON.stringify(s.disk)).not.toContain('喉')
    }
  })
  it('控えた話は翌日の判定に渡り、本人の発言が 24 時間で消えても語の根拠になる', async () => {
    const { s, open } = setup()
    const t = await open()
    s.now = jst('2026-12-20T20:00')
    await say(t, s, '水曜に歯医者の予約をした')
    s.now = jst('2026-12-21T10:00')
    const hold = answer({ decision: 'hold', topic: '歯医者', keywords: ['歯医者'], quote: '水曜に歯医者', message: '' })
    expect(await decide(t, (await judge(t)).id, hold)).toBe('hold')
    s.now = jst('2026-12-22T10:00')
    const j = await judge(t)
    expect(j.user).toContain('水曜に歯医者')
    const talk = answer({ topic: '歯医者', keywords: ['歯医者'], quote: '', message: '今日は歯医者の日ですね。' })
    expect(await decide(t, j.id, talk)).toBe('talk')
    expect(await show(t)).toMatchObject({ text: '今日は歯医者の日ですね。' })
  })
  it('一度出した話は、新しく話題に出ても二度と出さない', async () => {
    const { s, t } = await pending()
    s.now = jst('2026-12-21T11:00')
    await show(t)
    s.now = jst('2026-12-21T20:00')
    await say(t, s, '喉の調子がまだ悪い')
    s.now = jst('2026-12-22T10:00')
    const j = await judge(t)
    expect(j.user).toContain('喉の調子')
    expect(await decide(t, j.id, answer({ keywords: ['喉の調子'] }))).toBe('repeat')
  })
  it('例 12: 直近の家の通知と同じ語の話は出さない', async () => {
    const { s, open } = setup()
    const t = await open()
    s.now = jst('2026-12-20T20:00')
    await say(t, s, '明日は雪かな')
    s.notices = ['朝のお知らせ 今日は雪です']
    s.now = jst('2026-12-21T10:00')
    const r = answer({ topic: '雪', keywords: ['雪'], quote: '明日は雪', message: '今日は雪だそうですよ。' })
    expect(await decide(t, (await judge(t)).id, r)).toBe('notice')
  })
})

describe('夕方の判定（BOXP-1474、決まり 5・16・17、例 13〜21）', () => {
  const HOLD = answer({ decision: 'hold', message: '' })
  /** 12-20 20:00 に話し、12-21 の at に通常の判定で控える。 */
  const held = async (at = '2026-12-21T11:00', result: string | null = HOLD) => {
    const x = setup()
    const t = await x.open()
    x.s.now = jst('2026-12-20T20:00')
    await say(t, x.s, '今日はちょっと喉が痛い')
    x.s.now = jst(at)
    const j = await judge(t)
    await t.decide({ id: j.id, result, usage: { input: 100, output: 10 } })
    return { ...x, t }
  }
  it('例 13: 控えがある日だけ、17:00 から 1 回だけ聞く。渡す案内文とモデルは同じ', async () => {
    const { s, t } = await held()
    s.now = jst('2026-12-21T16:59')
    expect(await t.material()).toEqual({ judge: null, reason: 'judged' })
    s.now = jst('2026-12-21T17:00')
    const j = await judge(t)
    expect(j.user).toContain('今日 11:00 に控えた話: 喉の調子')
    expect(j.model).toBe('claude-haiku-5-5')
    expect(await decide(t, j.id, HOLD)).toBe('hold')
    s.now = jst('2026-12-21T20:00')
    expect(await t.material()).toEqual({ judge: null, reason: 'judged' })
    s.now = jst('2026-12-22T10:00')
    expect((await t.material()).judge).not.toBeNull()
  })
  it('21:00 からは聞かない', async () => {
    const { s, t } = await held()
    s.now = jst('2026-12-21T20:59')
    s.lastUse = s.now
    expect(await t.material()).toEqual({ judge: null, reason: 'owner-recent' })
    s.lastUse = 0
    s.now = jst('2026-12-21T21:00')
    expect(await t.material()).toEqual({ judge: null, reason: 'hours' })
  })
  it('例 14: 控えが無ければ、新しい発言があっても聞かない', async () => {
    const { s, t } = await held('2026-12-21T11:00', answer({ decision: 'skip' }))
    s.now = jst('2026-12-21T14:00')
    await say(t, s, '明日は歯医者')
    s.now = jst('2026-12-21T17:00')
    expect(await t.material()).toEqual({ judge: null, reason: 'no-hold' })
  })
  it('例 15: 通常の判定から 2 時間たつまで聞かない', async () => {
    const { s, t } = await held('2026-12-21T15:30')
    s.now = jst('2026-12-21T17:00')
    expect(await t.material()).toEqual({ judge: null, reason: 'evening-soon' })
    s.now = jst('2026-12-21T17:30')
    expect((await t.material()).judge).not.toBeNull()
  })
  it('夕方に初めて判定する日は、通常が先', async () => {
    const { s, t } = await held('2026-12-21T18:00')
    expect(t.snapshot().days.map((d) => d.slot)).toEqual([undefined])
    s.now = jst('2026-12-21T19:59')
    expect(await t.material()).toEqual({ judge: null, reason: 'evening-soon' })
    s.now = jst('2026-12-21T20:00')
    await judge(t)
    expect(t.snapshot().days.map((d) => d.slot)).toEqual([undefined, 'evening'])
  })
  it('例 16: 拒否・停止で控えが消えた日は聞かない', async () => {
    for (const [text, reason] of [
      ['今日は記録なし', 'no-hold'],
      ['もう話しかけないで', 'stopped'],
    ] as const) {
      const { s, t } = await held()
      s.now = jst('2026-12-21T15:00')
      await say(t, s, text)
      s.now = jst('2026-12-21T17:00')
      expect(await t.material()).toEqual({ judge: null, reason })
    }
  })
  it('例 17: その日に出した・待ちがあるなら、別の控えがあっても聞かない', async () => {
    const { s, t } = await held('2026-12-21T11:00')
    s.now = jst('2026-12-21T20:00')
    await say(t, s, '歯医者の予約をした')
    s.now = jst('2026-12-22T11:00')
    const talk = answer({ topic: '歯医者', keywords: ['歯医者'], quote: '', message: '歯医者はいかがでしたか？' })
    expect(await decide(t, (await judge(t)).id, talk)).toBe('talk')
    s.now = jst('2026-12-22T17:00')
    expect(await t.material()).toEqual({ judge: null, reason: 'pending' })
    expect(await show(t)).not.toBeNull()
    s.now = jst('2026-12-22T19:00')
    expect(await t.material()).toEqual({ judge: null, reason: 'daily-cap' })
    // 夕方の機会にも数えない。
    expect(s.logs.filter((l) => l.includes('2026-12-22 chance slot=evening'))).toEqual([])
  })
  it('例 18: 夕方に決めた話は、その夜だけ出る', async () => {
    for (const [at, out] of [
      ['2026-12-21T19:00', true],
      ['2026-12-22T02:00', false],
      ['2026-12-22T09:00', false],
    ] as const) {
      const { s, t } = await held()
      s.now = jst('2026-12-21T17:00')
      expect(await decide(t, (await judge(t)).id, answer())).toBe('talk')
      s.now = jst(at)
      expect(!!(await show(t))).toBe(out)
      if (!out) continue
      expect(s.logs.at(-1)).toBe('kohako_talk 2026-12-21 shown slot=evening wait_min=120')
      s.now += 5 * MIN
      await say(t, s, 'まだちょっと')
      expect(s.logs.at(-1)).toBe('kohako_talk 2026-12-21 replied slot=evening after_min=5')
    }
  })
  it('例 19: 夕方の途中で再起動しても、その日はもう聞かず、前の返事も受け取らない', async () => {
    const { s, t, open } = await held()
    s.now = jst('2026-12-21T17:00')
    const j = await judge(t)
    const t2 = await open()
    expect(await t2.material()).toEqual({ judge: null, reason: 'judged' })
    expect((await t2.decide({ id: j.id, result: answer() })).status).toBe(409)
  })
  it('通常の判定が失敗した日も、前の日の控えがあれば夕方は聞く', async () => {
    const { s, t } = await held()
    s.now = jst('2026-12-22T11:00')
    expect(await decide(t, (await judge(t)).id, null)).toBe('failed')
    s.now = jst('2026-12-22T17:00')
    expect((await t.material()).judge).not.toBeNull()
  })
  it('夕方の判定の記録を保存できなければ材料を渡さない', async () => {
    const { s, t } = await held()
    s.now = jst('2026-12-21T17:00')
    s.failSave = true
    expect(await t.material()).toEqual({ judge: null, reason: 'persist' })
  })
  it('例 20: 前の試行の控えと出した話題は渡さず、夕方の理由にもしない', async () => {
    const old = { topic: '前の話', keywords: ['前の語'], quote: '前の引用', createdAt: jst('2026-12-19T12:00') }
    const { s, open } = setup({
      saved: {
        v: 1,
        stopped: false,
        cut: 0,
        // 前の試行の記録には回の印が無い。
        days: [
          {
            day: '2026-12-19',
            id: 'talk-2026-12-19-a',
            at: jst('2026-12-19T12:00'),
            outcome: 'hold',
            input: 1,
            output: 1,
          },
        ],
        items: [
          { id: 'old-1', status: 'hold', ...old },
          { id: 'old-2', status: 'shown', ...old, topic: '出した話', shownAt: jst('2026-12-19T12:30') },
        ],
      },
    })
    const t = await open()
    s.now = jst('2026-12-20T10:00')
    expect(await t.material()).toEqual({ judge: null, reason: 'empty' })
    await say(t, s, '喉が痛い')
    s.now = jst('2026-12-20T11:00')
    const j = await judge(t)
    expect(j.user).not.toMatch(/前の|出した話/)
    expect(await decide(t, j.id, answer({ decision: 'skip' }))).toBe('skip')
    expect(JSON.stringify(s.disk)).not.toContain('前の話')
    s.now = jst('2026-12-20T17:00')
    expect(await t.material()).toEqual({ judge: null, reason: 'no-hold' })
  })
  it('例 21: 控え直しても、30 日の起点は最初に控えた時刻のまま', async () => {
    const { s, t } = await held()
    s.now = jst('2026-12-21T17:00')
    expect(await decide(t, (await judge(t)).id, HOLD)).toBe('hold')
    s.now = jst('2026-12-22T11:00')
    expect(await decide(t, (await judge(t)).id, HOLD)).toBe('hold')
    s.now = jst('2026-12-22T17:00')
    expect(await decide(t, (await judge(t)).id, answer())).toBe('talk')
    expect(t.snapshot().items.map((i) => i.createdAt)).toEqual([jst('2026-12-21T11:00')])
    s.now = jst('2026-12-21T11:00') + 30 * 24 * HOUR
    await t.sweep()
    expect(JSON.stringify(s.disk)).not.toContain('喉')
  })
  it('機会・実行・結果・使った量を、通常と夕方で分けて記録する（中身は出さない）', async () => {
    const { s, t } = await held()
    // 聞く材料はそろったが、本人が話した直後で聞けない（機会だけ。見回りのたびには出さない）。
    s.now = jst('2026-12-21T17:00')
    s.lastUse = s.now
    expect(await t.material()).toEqual({ judge: null, reason: 'owner-recent' })
    s.now = jst('2026-12-21T17:10')
    expect(await t.material()).toEqual({ judge: null, reason: 'owner-recent' })
    s.now = jst('2026-12-21T17:40')
    const j = await judge(t)
    await t.decide({ id: j.id, result: HOLD, usage: { input: 200, output: 20 } })
    expect(s.logs).toEqual([
      'kohako_talk 2026-12-21 chance slot=normal',
      'kohako_talk 2026-12-21 asked slot=normal exchanges=1 holds=0',
      'kohako_talk 2026-12-21 judged slot=normal outcome=hold input=100 output=10',
      'kohako_talk 2026-12-21 chance slot=evening',
      'kohako_talk 2026-12-21 asked slot=evening exchanges=1 holds=1',
      'kohako_talk 2026-12-21 judged slot=evening outcome=hold input=200 output=20',
    ])
  })
  it('夕方も、期間が終わったら聞かない', async () => {
    const { s, open } = setup({ start: jst('2026-12-20T17:30') })
    const t = await open()
    s.now = jst('2026-12-22T20:00')
    await say(t, s, '喉が痛い')
    s.now = jst('2026-12-23T11:00')
    expect(await decide(t, (await judge(t)).id, HOLD)).toBe('hold')
    s.now = jst('2026-12-23T17:29')
    s.busy = true
    expect(await t.material()).toEqual({ judge: null, reason: 'owner-recent' })
    s.busy = false
    s.now = jst('2026-12-23T17:30')
    expect(await t.material()).toEqual({ judge: null, reason: 'off' })
  })
})

describe('文の形（決まり 8）', () => {
  it.each([
    ['ご主人さま、喉の調子はどうですか？', true],
    ['お薬を買ってもいいですか？', false],
    ['調べましょうか', false],
    ['A：はい B：いいえ', false],
    ['承認をお願いします', false],
    ['予定を変更しますね', false],
    ['https://example.com を見てください', false],
    ['1 行目\n2 行目', false],
    ['token=abcdefgh1234 です', false],
    ['', false],
    ['あ'.repeat(80), true],
    ['あ'.repeat(81), false],
  ])('%j → %s', (text, ok) => {
    expect(formReasons(text).length === 0).toBe(ok)
  })
})

describe('控え（決まり 16・17）', () => {
  it('30 日で消える（期間が終わっていても、開始の設定が無くても）', async () => {
    const { s, t: live } = await pending()
    s.now = jst('2026-12-21T11:00')
    await show(live)
    const late = setup({ start: null, saved: s.disk, at: jst('2026-12-21T10:00') + 30 * 24 * HOUR - 1 })
    const t = await late.open()
    await t.sweep()
    expect(JSON.stringify(late.s.disk)).toContain('喉')
    late.s.now += 1
    await t.sweep()
    expect(JSON.stringify(late.s.disk)).not.toMatch(/喉|talk-2026/)
  })
  it('起動した時にも期限切れを消す', async () => {
    const { s } = await pending()
    const late = setup({ start: null, saved: s.disk, at: jst('2026-12-21T10:00') + 31 * 24 * HOUR })
    await late.open()
    expect(JSON.stringify(late.s.disk)).not.toContain('喉')
  })
  it('壊れた控えは、止まった状態で作り直す', async () => {
    for (const saved of ['broken', { v: 1, items: 'x' }, null]) {
      const { s, open } = setup({ saved })
      const t = await open()
      s.now = jst('2026-12-20T20:00')
      await say(t, s, '喉が痛い')
      s.now = jst('2026-12-21T10:00')
      expect(await t.material()).toEqual({ judge: null, reason: 'stopped' })
    }
  })
  it('材料と AI の生の返事は保存せず、ログに中身を出さない', async () => {
    const { s, t } = await pending()
    s.now = jst('2026-12-21T11:00')
    await show(t)
    await t.observe({ text: 'まだちょっと', home: true, requestId: 'reply-003', accepted: true })
    expect(JSON.stringify(s.disk)).not.toMatch(/今日はちょっと|まだちょっと|はい、ご主人さま/)
    expect(s.logs.length).toBeGreaterThan(2)
    expect(s.logs.join('\n')).not.toMatch(/喉|ちょっと|ご主人さま/)
  })
  it('使った量は数だけを記録する', async () => {
    const { s, open } = setup()
    const t = await open()
    s.now = jst('2026-12-20T20:00')
    await say(t, s, '喉が痛い')
    s.now = jst('2026-12-21T10:00')
    await t.decide({ id: (await judge(t)).id, result: answer(), usage: { input: 2800, output: 90, evil: '喉' } })
    expect(s.logs.join('\n')).toMatch(/input=2800 output=90/)
    expect(s.logs.join('\n')).not.toContain('喉')
  })
})

/**
 * モデルとの照合: 記号は contract/talk-model/README.md のとおり。話題の語は毎回使っていないものを選ぶ
 * （同じ話題・通知との重なりはモデルの外で、上の例で見る）。
 */
it('モデルの並びと実装が一致する', { timeout: 240_000 }, async () => {
  const lines = gunzipSync(readFileSync(new URL('../contract/talk-model/cases.txt.gz', import.meta.url)))
    .toString('utf8')
    .split('\n')
    .filter(Boolean)
  expect(lines.length).toBeGreaterThan(80_000)
  const T0 = jst('2026-12-20T00:00')
  const unit = 30 * MIN
  for (const line of lines) {
    const [start, name, result, at, stopped, held, judged, evening, until, shown] = line.split(' ')
    const { s, open } = setup({ start: T0 + Number(start) * unit, at: T0 + Number(start) * unit })
    let t = await open()
    let id = ''
    let word = 100
    let given = ''
    const picked = new Set<string>()
    let last = false
    for (const c of name) {
      last = false
      if (c === 'a') s.now += unit
      else if (c === 'b') s.now += 8 * unit
      else if (c === 'c') s.now += 24 * unit
      else if (c === 'M') {
        word += 10
        await say(t, s, Array.from({ length: 8 }, (_, i) => `語${word + i}番`).join(' '))
      } else if (c === 'X') await say(t, s, '今日は記録なし')
      else if (c === 'S') await say(t, s, 'もう話しかけないで')
      else if (c === 'U') await say(t, s, '話しかけを再開して')
      else if (c === 'J') {
        const m = await t.material()
        last = !!m.judge
        if (m.judge) {
          id = m.judge.id
          given = m.judge.user
        }
      } else if (c === 'R') t = await open()
      else if (c === 'F') last = !!(await show(t))
      else {
        // 渡した材料（発言か控えの引用）から、まだ選んでいない語を取る。引用には続く 2 語も入れ、控えだけの時の根拠にする。
        const key = [...given.matchAll(/語\d+番/g)].map((m) => m[0]).find((w) => !picked.has(w)) ?? 'none'
        picked.add(key)
        const quote = given.slice(given.indexOf(key)).slice(0, 17)
        const r = await t.decide({
          id,
          result: answer({
            decision: c === 'T' ? 'talk' : 'hold',
            topic: key,
            keywords: [key],
            quote,
            message: 'どうですか。',
          }),
        })
        last = r.body.outcome === (c === 'T' ? 'talk' : 'hold')
      }
    }
    const d = t.snapshot()
    const pend = d.items.find((i) => i.status === 'pending')
    const shownAt = Math.max(-1, ...d.items.flatMap((i) => (i.shownAt === undefined ? [] : [i.shownAt])))
    const lastAt = (slot?: string) => {
      const at = d.days.filter((x) => x.slot === slot).at(-1)?.at
      return at === undefined ? '-' : String((at - T0) / unit)
    }
    const got = [
      last ? '1' : '0',
      String((s.now - T0) / unit),
      d.stopped ? '1' : '0',
      d.items.some((i) => i.status === 'hold') ? '1' : '0',
      lastAt(),
      lastAt('evening'),
      pend ? String(((pend.until ?? 0) - T0) / unit) : '-',
      shownAt < 0 ? '-' : String((shownAt - T0) / unit),
    ].join(' ')
    if (got !== [result, at, stopped, held, judged, evening, until, shown].join(' '))
      expect(`${name}: ${got}`).toBe(line)
  }
})

it('見回りは 1 分ごとに動く（30 日の期限から 1 分以内に消す）', async () => {
  vi.useFakeTimers()
  try {
    const { s } = await pending()
    let disk = s.disk
    let at = jst('2026-12-21T10:00')
    await createTalk({
      store: {
        load: async () => disk,
        save: async (v) => {
          disk = structuredClone(v)
        },
      },
      now: () => at,
      source: () => [],
      lastUse: () => 0,
      busy: () => false,
      notices: () => [],
      log: () => {},
    })
    at += 30 * 24 * HOUR
    await vi.advanceTimersByTimeAsync(MIN)
    expect(JSON.stringify(disk)).not.toContain('喉')
  } finally {
    vi.useRealTimers()
  }
})
