// BOXP-1568: 頼まれた時刻に一度だけ声をかける試行。期待値は仕様（vault Projects/kohako-home-koekake/spec.md の
// 決まりと具体例）から取る。順序の決まりは model-replay.test.ts。発言・通知はすべて架空。
import { describe, expect, it } from 'vitest'
import { createKoekake, PERIOD_MS } from './koekake.js'

const MIN = 60_000
const jst = (s: string) => Date.parse(`${s}:00+09:00`)
const START = jst('2027-01-04T09:00')
const NOW = jst('2027-01-05T13:00')

async function setup(over: { start?: number | null; saved?: unknown; at?: string } = {}) {
  const s = {
    now: over.at ? jst(over.at) : NOW,
    disk: over.saved as unknown,
    busy: false,
    fail: false,
    notices: [] as { at: number; text: string; job?: string }[],
    replies: {} as Record<string, string | null>,
    logs: [] as string[],
  }
  const open = () =>
    createKoekake({
      store: {
        load: async () => structuredClone(s.disk),
        save: async (v) => {
          if (s.fail) throw Error('disk')
          s.disk = structuredClone(v)
        },
      },
      now: () => s.now,
      ...(over.start === null ? {} : { startAt: over.start ?? START }),
      busy: () => s.busy,
      notices: () => s.notices,
      reply: (id) => s.replies[id],
      log: (line) => s.logs.push(line),
      sweepMs: 0,
    })
  let n = 0
  const x = {
    s,
    k: await open(),
    reopen: async () => {
      x.k = await open()
    },
    say: (text: string, more: { home?: boolean; requestId?: string; accepted?: boolean; lost?: () => boolean } = {}) =>
      x.k.observe({ text, home: true, requestId: `req-${++n}`, accepted: true, ...more }),
    waits: () =>
      x.k
        .snapshot()
        .items.filter((i) => i.status === 'wait')
        .map((i) => new Date(i.at + 9 * 60 * MIN).toISOString().slice(5, 16)),
    /** 開いている家が、今受け取って話す文。 */
    open: async (at: string) => {
      s.now = jst(at)
      const p = x.k.peek()
      const got = p ? await x.k.claim(p.id) : null
      return got && (await x.k.confirm(got.id)) ? got.text : null
    },
  }
  return x
}
const DENTIST = '歯医者の件で、15時に声をかけて'

describe('登録と声かけ（例 1・18・19・22）', () => {
  it('登録すると日時と話題と届かない時のことを伝え、時刻に一度だけ声をかける', async () => {
    const x = await setup()
    const note = await x.say(DENTIST)
    for (const part of ['1月5日（火）15:00', '歯医者', '登録しました', 'cron', '開いていな', '30 分'])
      expect(note).toContain(part)
    expect(note).not.toContain('\n')
    expect(await x.open('2027-01-05T14:59')).toBeNull()
    expect(await x.open('2027-01-05T15:00')).toBe(
      'ご主人さま、お約束の時間です。「歯医者」の件で、声をかけに来ました。',
    )
    expect(await x.open('2027-01-05T15:01')).toBeNull()
    await x.reopen()
    expect(await x.open('2027-01-05T15:02')).toBeNull()
  })
  it('遅れて開いたら、過ぎたことを添える。30 分で期限切れになり、消える', async () => {
    const x = await setup()
    await x.say(DENTIST)
    expect(await x.open('2027-01-05T15:29')).toContain('15:00を少し過ぎましたが')
    const y = await setup()
    await y.say(DENTIST)
    expect(await y.open('2027-01-05T15:30')).toBeNull()
    await y.k.sweep()
    expect(y.s.disk).toMatchObject({ v: 1, items: [] })
    expect(y.s.logs.join('\n')).toContain('expired')
  })
  it('2 つの画面が同時に受け取っても一度だけ', async () => {
    const x = await setup()
    await x.say(DENTIST)
    x.s.now = jst('2027-01-05T15:00')
    const id = x.k.peek()?.id
    const got = await Promise.all([x.k.claim(id), x.k.claim(id)])
    expect(got.filter(Boolean)).toHaveLength(1)
  })
  it('夜中の約束は 02:00 で期限切れ', async () => {
    for (const [at, ok] of [
      ['2027-01-06T01:59', true],
      ['2027-01-06T02:00', false],
    ] as const) {
      const x = await setup({ at: '2027-01-06T00:30' })
      await x.say('1月6日の1:45に声をかけて')
      expect(!!(await x.open(at))).toBe(ok)
    }
  })
  it('間に本人が別の話をしても約束は残る。会話中は待ち、終われば声をかける', async () => {
    const x = await setup()
    await x.say(DENTIST)
    expect(await x.say('今日は寒いね')).toBeUndefined()
    x.s.busy = true
    expect(await x.open('2027-01-05T15:01')).toBeNull()
    x.s.busy = false
    expect(await x.open('2027-01-05T15:02')).toContain('歯医者')
  })
})

describe('期間・上限・重複（決まり 4・7・18）', () => {
  it('開始時刻が無い・始まる前・終わった後は、登録も声かけもない。終わった後は、そう伝える', async () => {
    for (const over of [{ start: null }, { start: NOW + MIN }, { start: NOW - PERIOD_MS }]) {
      const x = await setup(over)
      const note = await x.say(DENTIST)
      if (over.start === NOW - PERIOD_MS) expect(note).toContain('登録していません')
      else expect(note).toBeUndefined()
      expect(await x.say('今日は寒いね')).toBeUndefined()
      expect(x.waits()).toEqual([])
    }
  })
  it('開始時刻を外すと、待っている約束も消える', async () => {
    const x = await setup()
    await x.say(DENTIST)
    const y = await setup({ start: null, saved: x.s.disk })
    await y.k.sweep()
    expect(y.s.disk).toMatchObject({ v: 1, items: [] })
  })
  it('期間の外の時刻は登録せず、理由を伝える', async () => {
    const x = await setup()
    expect(await x.say('1月20日の15時に声をかけて')).toContain('登録していません')
    expect(x.waits()).toEqual([])
  })
  it('3 件まで。同じ時刻は 1 件だけ', async () => {
    const x = await setup()
    for (const h of [15, 16, 17]) await x.say(`${h}時に声をかけて`)
    expect(await x.say('16時に声をかけて')).toContain('登録済み')
    expect(await x.say('18時に声をかけて')).toContain('3 件')
    expect(x.waits()).toEqual(['01-05T15:00', '01-05T16:00', '01-05T17:00'])
  })
  it('同じ受付番号の送り直しは 1 件のまま、添える結果も同じ（再起動の後も）', async () => {
    const x = await setup()
    const a = await x.say('30分後に声をかけて', { requestId: 'same' })
    x.s.now += 2 * MIN
    expect(await x.say('30分後に声をかけて', { requestId: 'same', accepted: false })).toBe(a)
    await x.reopen()
    expect(await x.say('30分後に声をかけて', { requestId: 'same', accepted: false })).toBe(a)
    expect(x.waits()).toEqual(['01-05T13:30'])
  })
  it('例 20: 直前に同じ話題の通知が届いていれば声をかけない。前の通知・別の話題なら声をかける', async () => {
    for (const [at, text, ok] of [
      ['2027-01-05T14:40', '歯医者の時間です', false],
      ['2027-01-05T14:20', '歯医者の時間です', true],
      ['2027-01-05T14:40', '雨が降りそうです', true],
    ] as const) {
      const x = await setup()
      await x.say(DENTIST)
      x.s.notices.push({ at: jst(at), text })
      expect(!!(await x.open('2027-01-05T15:00'))).toBe(ok)
      if (ok) continue
      await x.k.sweep()
      expect(x.s.disk).toMatchObject({ v: 1, items: [] })
      expect(x.s.logs.join('\n')).toContain('notice')
    }
  })
})

describe('入口（決まり 1、例 23）', () => {
  it('家の通常の発言でなければ、登録・取消・返事の添え書きをしない', async () => {
    const x = await setup()
    expect(await x.say(DENTIST, { home: false })).toBeUndefined()
    expect(x.waits()).toEqual([])
    await x.say(DENTIST)
    expect(await x.say('声かけはやめて', { home: false })).toBeUndefined()
    expect(x.waits()).toHaveLength(1)
  })
  it('受け付けられない発言・失効した端末の発言では登録しない', async () => {
    const x = await setup()
    expect(await x.say(DENTIST, { accepted: false })).toBeUndefined()
    expect(await x.say(DENTIST, { lost: () => true })).toBeUndefined()
    expect(x.waits()).toEqual([])
  })
})

describe('確認の続き（例 5・7・12・13・15）', () => {
  it.each([
    ['明日の10時に声をかけて', '午前', '01-06T10:00'],
    ['明日の10時に声をかけて', '夜の10時です', '01-06T22:00'],
    ['あとで声をかけて', '16時', '01-05T16:00'],
    ['明日声をかけて', '15時でお願いします', '01-06T15:00'],
    ['明日の朝8時に声をかけて', 'じゃあ午前9時半に', '01-06T09:30'],
    ['明日は10時半から面接。午前10時に声をかけて', '明日', '01-06T10:00'],
    ['15時に歯医者があるから声をかけて', '14時半', '01-05T14:30'],
  ])('%s → %s', async (first, second, want) => {
    const x = await setup()
    const ask = await x.say(first)
    expect(ask).toContain('まだ登録していません')
    expect(x.waits()).toEqual([])
    expect(await x.say(second)).toContain('登録しました')
    expect(x.waits()).toEqual([want])
  })
  it('別の話・やめる返事・10 分過ぎ・再起動の後の「16時」では登録しない', async () => {
    for (const between of [
      (x: Awaited<ReturnType<typeof setup>>) => x.say('今日は寒いね'),
      (x: Awaited<ReturnType<typeof setup>>) => x.say('やっぱりいいや'),
      async (x: Awaited<ReturnType<typeof setup>>) => {
        x.s.now += 10 * MIN
      },
      (x: Awaited<ReturnType<typeof setup>>) => x.reopen(),
    ]) {
      const x = await setup()
      await x.say('あとで声をかけて')
      await between(x)
      expect(await x.say('16時')).toBeUndefined()
      expect(x.waits()).toEqual([])
    }
  })
  it('リマインダーと声かけを一緒に頼まれたら、どちらかを尋ねる', async () => {
    const x = await setup()
    const note = await x.say('15時にリマインドして、声もかけて')
    expect(note).toContain('リマインダー')
    expect(x.waits()).toEqual([])
    expect(await x.say('声かけの方でお願い')).toContain('登録しました')
    expect(x.waits()).toEqual(['01-05T15:00'])
  })
  it('確認の返事に時刻以外の話が混ざれば登録しない', async () => {
    const x = await setup()
    await x.say('あとで声をかけて')
    expect(await x.say('16時に会議があるんだよね')).toBeUndefined()
    expect(x.waits()).toEqual([])
  })
})

describe('変更と取消（例 16・17・21）', () => {
  it('変更すると新しい時刻だけになり、話題は引き継ぐ', async () => {
    const x = await setup()
    await x.say(DENTIST)
    expect(await x.say('声かけを16時に変えて')).toContain('16:00')
    expect(await x.open('2027-01-05T15:00')).toBeNull()
    expect(await x.open('2027-01-05T16:00')).toContain('歯医者')
  })
  it('「やっぱり16時に声をかけて」も変更。約束が無ければ登録', async () => {
    const x = await setup()
    await x.say('やっぱり15時に声をかけて')
    expect(x.waits()).toEqual(['01-05T15:00'])
    await x.say('やっぱり16時に声をかけて')
    expect(x.waits()).toEqual(['01-05T16:00'])
  })
  it('新しい時刻が決まるまで元の約束を残し、確認の返事で変える', async () => {
    const x = await setup()
    await x.say(DENTIST)
    expect(await x.say('声かけを明日の10時に変えて')).toContain('元の約束')
    expect(x.waits()).toEqual(['01-05T15:00'])
    await x.say('午前で')
    expect(x.waits()).toEqual(['01-06T10:00'])
  })
  it('2 件ある時は、どれかを言わなければ変えない・消さない。言えばその 1 件だけ', async () => {
    const x = await setup()
    await x.say('15時に声をかけて')
    await x.say('16時に声をかけて')
    for (const t of ['声かけを18時に変えて', '声かけはやめて']) {
      const note = await x.say(t)
      expect(note).toContain('15:00')
      expect(note).toContain('16:00')
    }
    expect(x.waits()).toEqual(['01-05T15:00', '01-05T16:00'])
    await x.say('15時の声かけを18時に変えて')
    expect(x.waits().sort()).toEqual(['01-05T16:00', '01-05T18:00'])
    await x.say('16時の声かけは取り消して')
    expect(x.waits()).toEqual(['01-05T18:00'])
    expect(await x.say('17時の声かけは取り消して')).toContain('見当たりません')
    expect(x.waits()).toEqual(['01-05T18:00'])
  })
  it('取り消すと保存からも消え、時刻になっても何も出ない', async () => {
    const x = await setup()
    await x.say(DENTIST)
    expect(await x.say('やっぱり声かけはやめて')).toContain('取り消しました')
    expect(x.s.disk).toMatchObject({ v: 1, items: [] })
    expect(await x.open('2027-01-05T15:00')).toBeNull()
  })
  it('記録拒否で約束を消して伝える。同じ発言で頼まれても登録しない', async () => {
    const x = await setup()
    await x.say(DENTIST)
    expect(await x.say('今日は記録なしで')).toContain('消しました')
    expect(x.s.disk).toMatchObject({ v: 1, items: [] })
    expect(await x.say('今日は記録なしで')).toBeUndefined()
    expect(await x.say('15時に声をかけて。記録はしないで')).toContain('登録していません')
    expect(x.waits()).toEqual([])
  })
  it('「15時の約束はキャンセルして」は、約束がある時だけ、声かけのことか尋ねる', async () => {
    const x = await setup()
    expect(await x.say('15時の約束はキャンセルして')).toBeUndefined()
    await x.say(DENTIST)
    expect(await x.say('15時の約束はキャンセルして')).toContain('尋ね')
    expect(x.waits()).toHaveLength(1)
  })
})

describe('受け取った後に待った画面（決まり 12）', () => {
  const claimed = async () => {
    const x = await setup()
    await x.say(DENTIST)
    x.s.now = jst('2027-01-05T15:00')
    const id = x.k.peek()?.id
    await x.k.claim(id)
    return { ...x, id }
  }
  it('何も無ければ出してよい。知らない番号は出さない', async () => {
    const { k, id } = await claimed()
    expect(await k.confirm(id)).toBe(true)
    expect(await k.confirm(id)).toBe(false)
    expect(await k.confirm('other')).toBe(false)
  })
  it('待つ間に取り消した・会話が始まった・期限が切れたら出さない', async () => {
    const a = await claimed()
    await a.say('声かけはやめて')
    expect(await a.k.confirm(a.id)).toBe(false)
    const b = await claimed()
    b.s.busy = true
    expect(await b.k.confirm(b.id)).toBe(false)
    const c = await claimed()
    c.s.now = jst('2027-01-05T15:30')
    expect(await c.k.confirm(c.id)).toBe(false)
  })
})

describe('返事・保存・ログ（決まり 15〜17・19）', () => {
  it('60 分以内の最初の発言にだけ元の声かけを添え、60 分で消す', async () => {
    const x = await setup()
    await x.say(DENTIST)
    await x.open('2027-01-05T15:00')
    x.s.now = jst('2027-01-05T15:59')
    const note = await x.say('ありがとう')
    expect(note).toContain('「歯医者」の件で')
    expect(note).toContain('指示や承認ではない')
    expect(await x.say('天気は？')).toBeUndefined()
    x.s.now = jst('2027-01-05T16:00')
    await x.k.sweep()
    expect(x.s.disk).toMatchObject({ v: 1, items: [] })
    const y = await setup()
    await y.say(DENTIST)
    await y.open('2027-01-05T15:00')
    y.s.now = jst('2027-01-05T16:00')
    expect(await y.say('ありがとう')).toBeUndefined()
  })
  it('保存するのは時刻・話題・受付番号だけ。元の発言は保存しない', async () => {
    const x = await setup()
    await x.say('昨日から奥歯が痛むんだ。歯医者の件で、15時に声をかけて')
    expect(JSON.stringify(x.s.disk)).not.toContain('奥歯')
    expect(Object.keys((x.s.disk as { items: object[] }).items[0] ?? {}).sort()).toEqual([
      'at',
      'id',
      'requestId',
      'status',
      'topic',
    ])
  })
  it('登録・変更は保存できた時だけ成立し、できなければそう伝える', async () => {
    const x = await setup()
    x.s.fail = true
    expect(await x.say(DENTIST)).toContain('登録できませんでした')
    expect(x.waits()).toEqual([])
    x.s.fail = false
    await x.say(DENTIST)
    x.s.fail = true
    expect(await x.say('声かけを16時に変えて')).toContain('変更できませんでした')
    expect(x.waits()).toEqual(['01-05T15:00'])
    // 「出した」を書けなければ声をかけない。書けるようになれば一度だけ。
    expect(await x.open('2027-01-05T15:00')).toBeNull()
    x.s.fail = false
    expect(await x.open('2027-01-05T15:01')).toContain('歯医者')
  })
  it('取消は保存できなくてもすぐ効き、あとで書き直す', async () => {
    const x = await setup()
    await x.say(DENTIST)
    x.s.fail = true
    expect(await x.say('声かけはやめて')).toContain('再起動')
    expect(await x.open('2027-01-05T15:00')).toBeNull()
    x.s.fail = false
    await x.k.sweep()
    expect(x.s.disk).toMatchObject({ v: 1, items: [] })
  })
  it('読めない保存は捨て、止まった状態から始める', async () => {
    for (const saved of [null, 'x', { v: 2 }, { v: 1, items: [{ at: 'x' }] }]) {
      const x = await setup({ saved })
      expect(x.k.snapshot().items).toEqual([])
      await x.k.sweep()
      expect(x.s.disk).toMatchObject({ v: 1, items: [] })
      expect(await x.say(DENTIST)).toContain('止めて')
      expect(x.waits()).toEqual([])
    }
  })
  it('ログに話題も発言も出さない', async () => {
    const x = await setup()
    await x.say(DENTIST)
    await x.say('声かけを明日の10時に変えて')
    await x.say('声かけを16時に変えて')
    await x.open('2027-01-05T16:10')
    await x.say(DENTIST.replace('15', '18'))
    await x.say('声かけはやめて')
    const logs = x.s.logs.join('\n')
    for (const word of ['registered', 'asked', 'changed', 'shown', 'cancelled']) expect(logs).toContain(word)
    expect(logs).toContain('late_min=10')
    expect(logs).not.toMatch(/歯医者|声/)
  })
})

describe('取消と、出した声かけ・受け取り済みの声かけ（決まり 9・15、例 25・26）', () => {
  it('例 25: 受け取り済みでまだ出していない声かけは、ほかの約束があってもなくても、取消で出なくなる', async () => {
    for (const other of [true, false]) {
      const x = await setup()
      await x.say(DENTIST)
      if (other) await x.say('16時に声をかけて')
      x.s.now = jst('2027-01-05T15:00')
      const id = x.k.peek()?.id
      expect(await x.k.claim(id)).not.toBeNull()
      // 出していないものを「声をかけた」とは伝えない。
      expect(await x.say('声かけはやめて')).not.toContain('声をかけた文')
      expect(await x.k.confirm(id)).toBe(false)
    }
  })
  it('例 26: 別の約束を取り消しても、出した声かけへの返事には元の文を添える', async () => {
    const x = await setup()
    await x.say(DENTIST)
    await x.say('16時に声をかけて')
    await x.open('2027-01-05T15:00')
    // 取消の発言そのものが最初の返事なら、そこに添える。
    const note = await x.say('16時の声かけはやめて')
    expect(note).toContain('「歯医者」の件で')
    expect(note).toContain('取り消しました')
    expect(x.waits()).toEqual([])
    const y = await setup()
    await y.say(DENTIST)
    await y.open('2027-01-05T15:00')
    expect(await y.say('声かけはやめて')).toContain('「歯医者」の件で')
  })
})

describe('送り直し（決まり 18、例 27）', () => {
  const text = '1分後に声をかけて'
  it.each(['出した後', '取り消した後', '変更した後'])(
    '%sに再起動しても、同じ受付番号では登録し直さない',
    async (when) => {
      const x = await setup()
      await x.say(text, { requestId: 'same' })
      if (when === '出した後') expect(await x.open('2027-01-05T13:01')).toContain('お約束の時間です')
      if (when === '取り消した後') await x.say('声かけはやめて')
      if (when === '変更した後') {
        await x.say('声かけを5分後に変えて', { requestId: 'move' })
        x.s.now += MIN
        await x.reopen()
        await x.say('声かけを5分後に変えて', { requestId: 'move' })
        expect(x.waits()).toEqual(['01-05T13:05'])
        return
      }
      await x.reopen()
      expect(await x.say(text, { requestId: 'same' })).toContain('処理済み')
      expect(x.waits()).toEqual([])
      expect(x.s.logs.filter((l) => l.includes('registered'))).toHaveLength(1)
    },
  )
  it('残すのは受付番号だけで、10 分で消す', async () => {
    const x = await setup()
    await x.say(DENTIST, { requestId: 'same' })
    x.s.replies.same = '15:00に声をかけますね。'
    await x.say('声かけはやめて', { requestId: 'b' })
    x.s.replies.b = '取り消しました。'
    expect(JSON.stringify(x.s.disk)).toContain('same')
    expect(JSON.stringify(x.s.disk)).not.toContain('歯医者')
    x.s.now += 10 * MIN
    await x.k.sweep()
    expect(x.s.disk).toEqual({ v: 1, items: [], seen: [], checks: [] })
  })
})

describe('「止めて」だけの発言（決まり 21、例 34〜36）', () => {
  const stopped = (x: Awaited<ReturnType<typeof setup>>) => x.k.snapshot().stopped
  it('例 34: 声をかけた後の最初の発言なら止まり、ほかの約束も消える。再起動しても戻らない', async () => {
    for (const text of ['止めて', 'もうやめて。', 'コハコ、ストップ！', 'もういい。止めてください']) {
      const x = await setup()
      await x.say(DENTIST)
      await x.say('16時に声をかけて')
      expect(await x.open('2027-01-05T15:00')).toBeTruthy()
      await x.reopen()
      expect(await x.say(text), text).toContain('止めました')
      expect(stopped(x), text).toBe('owner')
      await x.reopen()
      expect(await x.open('2027-01-05T16:00')).toBeNull()
    }
  })
  it('例 35: 声かけの話の直後なら、「止めて」は止め、「やめて」はその約束だけを消す', async () => {
    const x = await setup()
    await x.say(DENTIST)
    expect(await x.say('止めて')).toContain('止めました')
    expect(stopped(x)).toBe('owner')
    const y = await setup()
    await y.say(DENTIST)
    expect(await y.say('やっぱりやめて')).toContain('取り消しました')
    expect(y.waits()).toEqual([])
    expect(stopped(y)).toBeUndefined()
  })
  it('例 35: 10 分を過ぎた「止めて」は、直前の話と見ない', async () => {
    for (const [min, done] of [
      [9, 'owner'],
      [10, undefined],
    ] as const) {
      const x = await setup()
      await x.say(DENTIST)
      x.s.now += min * MIN
      await x.say('止めて')
      expect(stopped(x)).toBe(done)
    }
  })
  it('例 36: 別の話の後なら止めずに尋ねる。約束が無ければ何もしない', async () => {
    const x = await setup()
    await x.say(DENTIST)
    await x.say('音楽をかけて')
    expect(await x.say('止めて')).toContain('尋ねて')
    expect(x.waits()).toEqual(['01-05T15:00'])
    expect(stopped(x)).toBeUndefined()
    const y = await setup()
    expect(await y.say('止めて')).toBeUndefined()
    expect(stopped(y)).toBeUndefined()
  })
  it('声をかけた後でも、何を止めるかを言った発言では止めない', async () => {
    const x = await setup()
    await x.say(DENTIST)
    await x.open('2027-01-05T15:00')
    await x.say('音楽を止めて')
    expect(stopped(x)).toBeUndefined()
  })
})

describe('停止（決まり 21、例 28・29）', () => {
  const stopped = async (x: Awaited<ReturnType<typeof setup>>, reason: string) => {
    expect(x.s.logs.join('\n')).toContain(`stopped reason=${reason}`)
    expect(x.s.disk).toMatchObject({ items: [], stopped: reason })
    await x.reopen()
    expect(await x.say('18時に声をかけて')).toContain('登録していません')
    expect(x.waits()).toEqual([])
  }
  it('例 28: 本人が止めると約束が消え、再起動しても登録しない。家の外で言っても効く', async () => {
    for (const home of [true, false]) {
      const x = await setup()
      await x.say(DENTIST)
      const note = await x.say('声かけの試しを止めて', { home, accepted: home })
      if (home) expect(note).toContain('止めました')
      expect(await x.open('2027-01-05T15:00')).toBeNull()
      await stopped(x, 'owner')
    }
  })
  it('止めた時、受け取り済みの声かけも出さない', async () => {
    const x = await setup()
    await x.say(DENTIST)
    x.s.now = jst('2027-01-05T15:00')
    const id = x.k.peek()?.id
    await x.k.claim(id)
    await x.say('もう声をかけないで')
    expect(await x.k.confirm(id)).toBe(false)
  })
  it('例 29: 約束が無いのにコハコが声をかけると約束したら止まる', async () => {
    const x = await setup()
    await x.say('15時に歯医者があるんだ', { requestId: 'a' })
    await x.k.sweep()
    expect(x.k.snapshot().stopped).toBeUndefined()
    x.s.replies.a = 'わかりました。15時に声をかけますね。'
    await x.k.sweep()
    await stopped(x, 'promise')
  })
  it('登録した時・約束がある時・ふつうの返答・失敗した返答では止まらない', async () => {
    const x = await setup()
    await x.say('今日は寒いね', { requestId: 'a' })
    await x.say('ねえ', { requestId: 'b' })
    await x.say(DENTIST, { requestId: 'c' })
    await x.say('ありがとう', { requestId: 'd' })
    Object.assign(x.s.replies, {
      a: '寒いですね。',
      b: null,
      c: '今日の15時に声をかけますね。',
      d: '15時に声をかけます。',
    })
    await x.k.sweep()
    expect(x.k.snapshot().stopped).toBeUndefined()
    expect(x.waits()).toHaveLength(1)
  })
  it('例 30: 別の時刻の約束があっても、登録していない時刻を約束したら止まる', async () => {
    const x = await setup()
    await x.say(DENTIST)
    await x.say('18時ごろは暇かな', { requestId: 'a' })
    x.s.replies.a = '18時に声をかけますね。'
    await x.k.sweep()
    await stopped(x, 'promise')
  })
  it('登録した時刻の約束は、声をかけた後に見ても、次の発言で取り消しても、止まる理由にならない', async () => {
    const x = await setup()
    await x.say('1分後に声をかけて', { requestId: 'a' })
    await x.open('2027-01-05T13:01')
    x.s.replies.a = '1分後に声をかけますね。'
    await x.say(DENTIST, { requestId: 'b' })
    x.s.replies.b = '15:00に声をかけます。'
    await x.say('声かけはやめて', { requestId: 'c' })
    x.s.replies.c = '取り消しました。'
    await x.k.sweep()
    expect(x.k.snapshot()).toMatchObject({ checks: [] })
    expect(x.k.snapshot().stopped).toBeUndefined()
  })
  it('約束したふりの後に本人が同じ時刻を頼んでも、見落とさない', async () => {
    const x = await setup()
    await x.say('15時に歯医者があるんだ', { requestId: 'a' })
    x.s.replies.a = '15時に声をかけますね。'
    expect(await x.say(DENTIST)).toContain('登録していません')
    await stopped(x, 'promise')
  })
  it('例 32: 返答の前に再起動しても、後で見て止まる。保存するのは受付番号と受けた時刻だけ', async () => {
    const x = await setup()
    await x.say('15時に歯医者があるんだ', { requestId: 'a' })
    expect(x.s.disk).toEqual({ v: 1, items: [], seen: [], checks: [{ requestId: 'a', at: NOW }] })
    await x.reopen()
    x.s.replies.a = '15時に声をかけますね。'
    await x.k.sweep()
    await stopped(x, 'promise')
  })
  it('60 分たっても返答が無ければ、見られなかったと残して終える', async () => {
    const x = await setup()
    await x.say('今日は寒いね', { requestId: 'a' })
    x.s.now += 59 * MIN
    await x.k.sweep()
    expect(x.s.logs.join('\n')).not.toContain('unchecked')
    x.s.now += MIN
    await x.k.sweep()
    expect(x.s.logs.join('\n')).toContain('unchecked')
    expect(x.s.disk).toMatchObject({ checks: [] })
  })
  it('例 31: 話題の無い約束は、時刻の前後 5 分の初めてのリマインダーを同じ話と見る', async () => {
    const plain = '15時に声をかけて'
    const daily = { at: jst('2027-01-04T15:00'), text: '今日のまとめ', job: 'daily' }
    for (const [at, job, ok] of [
      ['2027-01-05T14:58', 'j1', false],
      ['2027-01-05T14:50', 'j1', true],
      ['2027-01-05T14:58', 'daily', true],
      ['2027-01-05T14:58', undefined, true],
    ] as const) {
      const x = await setup()
      await x.say(plain)
      x.s.notices.push(daily, { at: jst(at), text: '薬の時間です', ...(job ? { job } : {}) })
      expect(!!(await x.open('2027-01-05T15:00'))).toBe(ok)
    }
    for (const [at, job, halt] of [
      ['2027-01-05T15:03', 'j1', true],
      ['2027-01-05T15:20', 'j1', false],
      ['2027-01-05T15:03', 'daily', false],
    ] as const) {
      const x = await setup()
      await x.say(plain)
      expect(await x.open('2027-01-05T15:00')).not.toBeNull()
      x.s.notices.push(daily, { at: jst(at), text: '薬の時間です', job })
      x.s.now = jst(at)
      await x.k.sweep()
      expect(x.k.snapshot().stopped).toBe(halt ? 'reminder' : undefined)
    }
  })
  it('声をかけた後に、同じ話題のリマインダーが届いたら止まる。ほかの通知では止まらない', async () => {
    const x = await setup()
    await x.say(DENTIST)
    await x.open('2027-01-05T15:00')
    x.s.notices.push({ at: jst('2027-01-05T15:01'), text: '歯医者の記事' })
    await x.k.sweep()
    expect(x.k.snapshot().stopped).toBeUndefined()
    x.s.notices.push({ at: jst('2027-01-05T15:02'), text: '歯医者の時間です', job: 'j1' })
    await x.k.sweep()
    await stopped(x, 'reminder')
  })
  it('止めたことを書けなければ、書けるまで書き直す', async () => {
    const x = await setup()
    await x.say(DENTIST)
    x.s.fail = true
    await x.say('声かけの試しを止めて')
    expect(await x.open('2027-01-05T15:00')).toBeNull()
    x.s.fail = false
    await x.k.sweep()
    await stopped(x, 'owner')
  })
})
