// BOXP-1364 TD-12: 期待値は vault Projects/kohako-home/video-avatar-spec.md「第10版」〜「第12版」の表と遷移図から取る。
import { describe, expect, it } from 'vitest'
import {
  type AvatarEvent,
  type AvatarState,
  aligned,
  createIdlePlan,
  createStallClock,
  forcedRig,
  idleRound,
  initialAvatar,
  loopBack,
  nextHop,
  MOTIONS,
  type Motion,
  motionFor,
  needFor,
  nextAvatar,
  nextLoad,
  ONCE_MS,
  parseAvatar,
  rateAt,
  STALL_MS,
  targetMotion,
  videoVisible,
  visemeMouth,
} from './videoavatar'

it('既定・壊れた値・知らない値は今の姿', () => {
  for (const raw of [null, '', '{', 'rig', 'VIDEO', '1']) expect(parseAvatar(raw)).toBe('rig')
  expect(parseAvatar('video')).toBe('video')
  expect(forcedRig('?avatar=rig')).toBe(true)
  expect(forcedRig('?avatar=video')).toBe(false)
  expect(forcedRig('')).toBe(false)
})

it('選ぶ → 描けた → 戻す', () => {
  let s = initialAvatar
  expect(s.phase).toBe('rig')
  s = nextAvatar(s, { type: 'choose', avatar: 'video' })
  expect(s.phase).toBe('loading')
  const seq = s.seq
  s = nextAvatar(s, { type: 'painted', seq })
  expect(s.phase).toBe('video')
  s = nextAvatar(s, { type: 'choose', avatar: 'rig' })
  expect(s.phase).toBe('rig')
  expect(nextAvatar(s, { type: 'painted', seq }).phase).toBe('rig')
})

it('失敗したら今の姿。選び直すとやり直し、前回の遅い通知では変わらない', () => {
  let s = nextAvatar(initialAvatar, { type: 'choose', avatar: 'video' })
  const old = s.seq
  s = nextAvatar(s, { type: 'failed', seq: old, reason: 'load' })
  expect(s).toMatchObject({ phase: 'failed', reason: 'load' })
  expect(nextAvatar(s, { type: 'painted', seq: old }).phase).toBe('failed')
  s = nextAvatar(s, { type: 'choose', avatar: 'video' })
  expect(s.phase).toBe('loading')
  expect(nextAvatar(s, { type: 'failed', seq: old, reason: 'stall' }).phase).toBe('loading')
  expect(nextAvatar(s, { type: 'painted', seq: old }).phase).toBe('loading')
})

it('どの順の出来事でも、選んでいない・描けていない・失敗した動画は出ない（長さ 6 までの全列）', () => {
  type Step = 'video' | 'rig' | 'painted' | 'failed' | 'oldPainted' | 'oldFailed'
  const steps: Step[] = ['video', 'rig', 'painted', 'failed', 'oldPainted', 'oldFailed']
  let checked = 0
  // 仕様側の追跡: 最後の選択と、その選択の後に今の番号で届いた描画・失敗だけを見る。
  const walk = (s: AvatarState, want: { video: boolean; painted: boolean; failed: boolean }, depth: number) => {
    const shown = want.video && want.painted && !want.failed
    expect(s.phase === 'video').toBe(shown)
    expect(videoVisible(s, { forced: false, reduced: false, arrival: 'home' })).toBe(shown)
    checked++
    if (!depth) return
    for (const step of steps) {
      const w = { ...want }
      let e: AvatarEvent
      if (step === 'video') {
        e = { type: 'choose', avatar: 'video' }
        if (!w.video || w.failed) Object.assign(w, { video: true, painted: false, failed: false })
      } else if (step === 'rig') {
        e = { type: 'choose', avatar: 'rig' }
        Object.assign(w, { video: false, painted: false, failed: false })
      } else {
        const old = step.startsWith('old'),
          seq = old ? s.seq - 1 : s.seq
        if (step.toLowerCase().endsWith('painted')) {
          e = { type: 'painted', seq }
          if (!old && w.video && !w.failed) w.painted = true
        } else {
          e = { type: 'failed', seq, reason: 'stall' }
          if (!old && w.video) w.failed = true
        }
      }
      walk(nextAvatar(s, e), w, depth - 1)
    }
  }
  walk(initialAvatar, { video: false, painted: false, failed: false }, 6)
  expect(checked).toBe((6 ** 7 - 1) / 5)
})

it('強制・動きを減らす・転送の演出中は今の姿', () => {
  const s: AvatarState = { phase: 'video', seq: 1 }
  expect(videoVisible(s, { forced: true, reduced: false, arrival: 'home' })).toBe(false)
  expect(videoVisible(s, { forced: false, reduced: true, arrival: 'home' })).toBe(false)
  for (const arrival of ['arriving', 'away', 'landing'])
    expect(videoVisible(s, { forced: false, reduced: false, arrival })).toBe(false)
})

it('家の状態と文の内容 → 動き', () => {
  for (const s of ['idle', 'done', 'listening', 'approval', 'failed', 'offline', 'stopped'] as const)
    expect(motionFor(s, '')).toBe('rest')
  expect(motionFor('thinking', '')).toBe('think')
  expect(motionFor('speaking', '明日は晴れです。')).toBe('talk')
  expect(motionFor('speaking', 'テストが成功しました。')).toBe('joy')
  expect(motionFor('speaking', '照れてしまいます。')).toBe('shy')
  expect(motionFor('speaking', 'ありがとうございます。')).toBe('bow')
  expect(motionFor('speaking', '申し訳ありません。')).toBe('bow')
  expect(motionFor('thinking', '申し訳ありません。')).toBe('think')
})

const calm: Motion[] = ['idle', 'breathe'],
  peeks: Motion[] = ['peek', 'lean'],
  lively: Motion[] = ['peek', 'lean', 'tilt', 'look', 'chest', 'down']
/** 値を順に返し、使い切ったら再現できる乱数を続ける。 */
const values = (first: number[], seed = 1) => {
  let i = 0,
    x = seed
  return () => {
    if (i < first.length) return first[i++]
    x = (x * 48271) % 2147483647
    return x / 2147483647
  }
}
const ruleOk = (list: (Motion | null)[]) =>
  list.every((m, i) => {
    const before = list[i - 1]
    return !i || (m !== before && !(peeks.includes(m as Motion) && peeks.includes(before as Motion)))
  })

it('一巡はしぐさ 6 種と目を閉じる動き 1 つ。同じもの・覗き込みどうしは隣り合わない（並べ替えの全通り）', () => {
  let checked = 0
  for (const last of [null, 'peek', 'down'] as (Motion | null)[])
    for (let n = 0; n < 720 * 3; n++) {
      const v: number[] = []
      let q = n
      for (const size of [6, 5, 4, 3, 2, 3]) {
        v.push(((q % size) + 0.5) / size)
        q = Math.floor(q / size)
      }
      const c = calm[n % 2],
        round = idleRound(c, last, values(v, n + 1))
      expect([...round].sort()).toEqual([...lively, c].sort())
      expect(round.indexOf(c)).toBeGreaterThanOrEqual(2)
      expect(round.indexOf(c)).toBeLessThanOrEqual(4)
      expect(ruleOk([last, ...round])).toBe(true)
      checked++
    }
  expect(checked).toBe(3 * 720 * 3)
})

it('静かな立ち姿と交互で、深呼吸は二巡に 1 回、目を閉じる動きの間は 4 つ以上', () => {
  for (let seed = 1; seed <= 30; seed++) {
    const plan = createIdlePlan(values([], seed)),
      ready = new Set<Motion>(MOTIONS),
      seen: Motion[] = []
    let now: Motion = 'rest'
    for (let i = 0; i < 280; i++) {
      const next = plan.next(now, ready)
      expect(plan.next(now, ready)).toBe(next) // 見るだけでは進まない
      expect(next === 'rest').toBe(now !== 'rest')
      plan.used(next)
      if (next !== 'rest') seen.push(next)
      now = next
    }
    expect(seen).toHaveLength(140)
    expect(ruleOk(seen)).toBe(true)
    expect(seen.filter((m) => m === 'breathe')).toHaveLength(10)
    expect(seen.filter((m) => m === 'idle')).toHaveLength(10)
    expect(seen.filter((m) => peeks.includes(m))).toHaveLength(40)
    const at = seen.flatMap((m, i) => (calm.includes(m) ? [i] : []))
    at.slice(1).forEach((x, i) => {
      expect(x - at[i] - 1).toBeGreaterThanOrEqual(4)
    })
  }
})

it('届いていないしぐさは飛ばし、1 つも無ければ静かな立ち姿', () => {
  const plan = createIdlePlan(values([]))
  expect(plan.next('rest', new Set<Motion>(['rest', 'talk']))).toBe('rest')
  const one = new Set<Motion>(['rest', 'tilt'])
  expect(plan.next('rest', one)).toBe('tilt')
  plan.used('tilt')
  expect(plan.next('tilt', one)).toBe('rest')
  expect(plan.next('rest', one)).toBe('rest') // 同じしぐさは続けない
  one.add('chest')
  expect(plan.next('rest', one)).toBe('chest')
  plan.used('chest')
  expect(plan.next('rest', one)).toBe('tilt')
})

it('届く途中で飛ばしても、覗き込みどうし・近すぎる深呼吸は並ばない', () => {
  const only = createIdlePlan(values([]))
  only.next('rest', new Set<Motion>(['peek']))
  only.used('peek')
  expect(only.next('rest', new Set<Motion>(['peek', 'lean']))).toBe('rest')
  expect(only.next('rest', new Set<Motion>(['peek', 'lean', 'tilt']))).toBe('tilt')
  const gestures = [...lively, ...calm]
  for (let seed = 1; seed <= 60; seed++) {
    // 届く順をずらし、しぐさ 1 つごと・3 つごとに 1 本ずつ届く場合を見る
    const order = gestures.map((_, i) => gestures[(i * (1 + (seed % 7)) + seed) % gestures.length]),
      arrival = [...new Set([...order, ...gestures])],
      plan = createIdlePlan(values([], seed)),
      ready = new Set<Motion>(['rest']),
      seen: Motion[] = []
    for (let i = 0; i < 120; i++) {
      if (i % (seed % 2 ? 1 : 3) === 0 && arrival.length) ready.add(arrival.shift() as Motion)
      const next = plan.next('rest', ready)
      if (next === 'rest') continue
      expect(ready.has(next)).toBe(true)
      plan.used(next)
      seen.push(next)
    }
    seen.slice(1).forEach((m, i) => {
      expect(m).not.toBe(seen[i])
      expect(peeks.includes(m) && peeks.includes(seen[i])).toBe(false)
    })
    const at = seen.flatMap((m, i) => (calm.includes(m) ? [i] : []))
    at.slice(1).forEach((x, i) => {
      expect(x - at[i] - 1).toBeGreaterThanOrEqual(4)
    })
    expect(new Set(seen).size).toBe(gestures.length) // 止まらず、全部出る
  }
})

it('波形が無い時の口は母音の値から作り、閉口は 0', () => {
  expect(visemeMouth({ open: 0, width: 1 })).toEqual([0, 0])
  const [ao, aw] = visemeMouth({ open: 0.9, width: 1 }),
    [, iw] = visemeMouth({ open: 0.3, width: 1.12 }),
    [, uw] = visemeMouth({ open: 0.3, width: 0.8 })
  expect(ao).toBeGreaterThan(0.5)
  expect(aw).toBe(0)
  expect(iw).toBeGreaterThan(0)
  expect(uw).toBeLessThan(0)
  for (const w of [iw, uw]) expect(Math.abs(w)).toBeLessThanOrEqual(1)
})

it('速さは 1 倍を超えない。腕の上げ下げの区間だけ 2/3 倍', () => {
  const slow: [number, number][] = [
    [14, 30],
    [122, 138],
  ]
  for (let k = 0; k < 164; k++)
    expect(rateAt(k, slow)).toBeCloseTo((k >= 14 && k < 30) || (k >= 122 && k < 138) ? 2 / 3 : 1)
  expect(rateAt(20, undefined)).toBe(1)
})

it('続ける動きは区間の終わりで区間の始めへ戻る。飛び越えた時・区間が無い時は戻らない', () => {
  const at = (k: number) => loopBack(k, [16, 213])
  expect([0, 16, 212].map(at)).toEqual([null, null, null])
  expect([213, 214, 215].map(at)).toEqual([16, 16, 16])
  expect([216, 229].map(at)).toEqual([null, null])
  expect(loopBack(213, undefined)).toBeNull()
})

it('重ねるのは顔の差が 2.5px・1.5 度以内の時だけ', () => {
  const deg = Math.PI / 180
  expect(aligned([370, 280, 0, '#fff'], [372, 281, deg, '#fff'])).toBe(true)
  expect(aligned([370, 280, 0, '#fff'], [373, 280, 0, '#fff'])).toBe(false)
  expect(aligned([370, 280, 0, '#fff'], [370, 280, -2 * deg, '#fff'])).toBe(false)
  expect(aligned([370, 280, 0, '#fff'], null)).toBe(false)
  expect(aligned([370, 280, 0, '#fff'], [370, 280, 0, '#fff', 1, 1.029])).toBe(true)
  expect(aligned([370, 280, 0, '#fff'], [370, 280, 0, '#fff', 1, 1.04])).toBe(false)
})

it('感情の動きは予約になり、続く文では消えず、送信・聞き取り・停止・失敗で捨てる', () => {
  expect(needFor('speaking', 'テストが成功しました。')).toEqual({ base: 'talk', once: 'joy', cancel: false })
  expect(needFor('speaking', '次へ進みます。')).toEqual({ base: 'talk', once: null, cancel: false })
  for (const s of ['idle', 'done'] as const) expect(needFor(s, '')).toEqual({ base: 'rest', once: null, cancel: false })
  expect(needFor('thinking', '')).toEqual({ base: 'think', once: null, cancel: true })
  for (const s of ['listening', 'approval', 'failed', 'offline', 'stopped'] as const)
    expect(needFor(s, '')).toEqual({ base: 'rest', once: null, cancel: true })
})

it('立ち姿での行き先: 10 秒以内の予約 → 今の状態 → 待機。届いていない動きは選ばない（全組合せ）', () => {
  const resting = ['rest', 'idle', 'breathe', 'peek', 'lean', 'tilt', 'look', 'chest', 'down']
  let checked = 0
  for (const mode of MOTIONS)
    for (const base of ['rest', 'talk', 'think'] as Motion[])
      for (const once of [null, 'joy', 'bow', 'shy'] as (Motion | null)[])
        for (const age of [0, ONCE_MS, ONCE_MS + 1])
          for (const have of [[], [base], once ? [once] : [], once ? [base, once] : [base]] as Motion[][]) {
            const ready = new Set<Motion>(['rest', mode, ...have])
            const got = targetMotion({ mode, base, once: once && { motion: once, at: 1000 }, now: 1000 + age, ready })
            // 仕様側: 変えないなら null
            let want: Motion | null
            if (once && age <= 10000 && ready.has(once)) want = once
            else if (base !== 'rest' && ready.has(base)) want = base === mode ? null : base
            else if (base !== 'rest') want = ['joy', 'bow', 'shy'].includes(mode) ? 'rest' : null
            else want = resting.includes(mode) ? null : 'rest'
            expect(got).toBe(want)
            checked++
          }
  expect(checked).toBe(14 * 3 * 4 * 3 * 4)
})

describe('動画だけが止まったかの見分け', () => {
  const run = (gaps: number[]) => {
    const c = createStallClock()
    let now = 1000
    c.reset()
    c.tick(now)
    for (const g of gaps) {
      now += g
      c.tick(now)
    }
    return c
  }
  it('画面は描けているのに動画が 4 秒進まなければ、止まったとみなす', () => {
    expect(run(Array(239).fill(16)).quiet()).toBeLessThan(STALL_MS)
    expect(run(Array(251).fill(16)).quiet()).toBeGreaterThan(STALL_MS)
  })
  it('画面全体が 5 秒描けなかっただけでは、止まったとみなさない', () => {
    expect(run([16, 5000, 16]).quiet()).toBe(282)
  })
  it('動画のコマが描けたら数え直す', () => {
    const c = run(Array(200).fill(16))
    c.painted()
    expect(c.quiet()).toBe(0)
    c.tick(1000 + 3200 + 16)
    expect(c.quiet()).toBe(16)
  })
  it('隠れていた間は数えない', () => {
    const c = run([16])
    c.reset()
    c.tick(900000)
    expect(c.quiet()).toBe(0)
  })
})

it('通信量の節約では、立ち姿 1 回につき新しいしぐさを 1 本だけ読む', () => {
  const at = { lite: true, fresh: true, gestures: true, mode: 'rest' as Motion, wanted: 'rest' as Motion }
  const has = (...m: Motion[]) => new Set<Motion>(m)
  expect(nextLoad({ ...at, asked: has('rest'), loaded: has('rest') })).toBe('peek')
  expect(nextLoad({ ...at, asked: has('rest', 'peek'), loaded: has('rest', 'peek') })).toBe('tilt')
  const later = { asked: has('rest', 'peek'), loaded: has('rest', 'peek') }
  expect(nextLoad({ ...at, ...later, fresh: false })).toBeNull() // この立ち姿ではもう読んだ
  expect(nextLoad({ ...at, ...later, mode: 'peek' })).toBeNull()
  expect(nextLoad({ ...at, ...later, wanted: 'talk' })).toBeNull()
  expect(nextLoad({ ...at, ...later, gestures: false })).toBeNull()
  expect(nextLoad({ ...at, asked: has('rest', 'peek'), loaded: has('rest') })).toBeNull() // 読んでいる途中
  // 待ち続ければ、しぐさは全部そろう。会話の動きは読まない。
  const all = has('rest')
  for (let m = nextLoad({ ...at, asked: all, loaded: all }); m; m = nextLoad({ ...at, asked: all, loaded: all }))
    all.add(m)
  expect([...all].sort()).toEqual(['rest', ...lively, ...calm].sort())
})

it('節約でなければ、会話の動きも含めて 1 本ずつ先読みする', () => {
  const at = { lite: false, fresh: false, gestures: true, mode: 'talk' as Motion, wanted: 'talk' as Motion }
  const all = new Set<Motion>(['rest'])
  expect(nextLoad({ ...at, asked: all, loaded: all })).toBe('think')
  expect(nextLoad({ ...at, asked: new Set<Motion>(['rest', 'think']), loaded: all })).toBeNull()
  for (let m = nextLoad({ ...at, asked: all, loaded: all }); m; m = nextLoad({ ...at, asked: all, loaded: all }))
    all.add(m)
  expect([...all].sort()).toEqual([...MOTIONS].sort())
  const off = new Set<Motion>(['rest', 'think', 'talk', 'joy', 'bow', 'shy'])
  expect(nextLoad({ ...at, gestures: false, asked: off, loaded: off })).toBeNull()
})

it('そろう前に姿を往復しても、届いている動画の続きから読む', () => {
  // 今の姿へ戻すと asked は空になり、届いた動画だけが残る。
  const back = {
    gestures: true,
    mode: 'rest' as Motion,
    wanted: 'rest' as Motion,
    fresh: true,
    asked: new Set<Motion>(),
  }
  for (const lite of [true, false]) {
    const loaded = new Set<Motion>(['rest', lite ? 'peek' : 'think'])
    const want: Motion[] = lite ? ['rest', ...lively, ...calm] : [...MOTIONS]
    while (loaded.size < want.length) {
      const m = nextLoad({ ...back, lite, loaded })
      expect(m).not.toBeNull()
      expect(loaded.has(m as Motion)).toBe(false)
      loaded.add(m as Motion)
    }
    expect([...loaded].sort()).toEqual(want.sort())
    expect(nextLoad({ ...back, lite, loaded })).toBeNull()
  }
})

describe('nextHop(戻り道の移り先)', () => {
  const next = [1, 2, 3, 40, 41, 6, 7, 8]
  it('全コマを描けている間は、そのコマの移り先だけを見る', () => {
    expect(nextHop(next, 2, 1)).toBeNull()
    expect(nextHop(next, 3, 1)).toEqual([3, 40])
    expect(nextHop(next, 5, 1)).toBeNull()
  })
  it('描画が落ちている間は、次に描くまでに過ぎてしまう移り先を先に使う', () => {
    expect(nextHop(next, 0, 4)).toEqual([3, 40])
    expect(nextHop(next, 0, 3)).toBeNull()
  })
  it('半秒より先の移り先は使わない', () => {
    const far = Array.from({ length: 30 }, (_, i) => (i === 13 ? 90 : i + 1))
    expect(nextHop(far, 0, 100)).toBeNull()
    expect(nextHop(far, 2, 100)).toEqual([13, 90])
  })
  it('終わりを越えて探さない', () => expect(nextHop(next, 7, 5)).toBeNull())
})
