// BOXP-1568: 頼まれた時刻に一度だけ声をかける試作を、Lean のモデル（contract/koekake-model/KoekakeModel.lean）が
// 出した出来事の並び（cases.txt.gz）と照合する。期待値はモデルの出力から取る。発言はすべて架空。
import { readFileSync } from 'node:fs'
import { gunzipSync } from 'node:zlib'
import { expect, it } from 'vitest'
import { createKoekake, PERIOD_MS } from './koekake.js'

const UNIT = 15 * 60_000
/** 0 日目の JST 0 時。 */
const ZERO = Date.parse('2027-01-04T00:00:00+09:00')
/** 「1月5日の9:15」。日付も時刻もはっきり言う（読み分けは parse.test.ts）。 */
const say = (unit: number) => {
  const d = new Date(ZERO + unit * UNIT + 9 * 3_600_000)
  return `${d.getUTCMonth() + 1}月${d.getUTCDate()}日の${d.getUTCHours()}:${String(d.getUTCMinutes()).padStart(2, '0')}`
}
const TICK: Record<string, number> = { a: 1, b: 4, c: 32 }
const ADD: Record<string, number> = { P: 1, Q: 4, L: 32 }
const MOVE: Record<string, number> = { V: 2, W: 36 }

async function replay(start: number, fin: number, seq: string) {
  let now = start
  let disk: unknown
  let n = 0
  let last: { text: string; requestId: string } | undefined
  const held: string[] = []
  let shown = 0
  let result = false
  const open = () =>
    createKoekake({
      store: {
        load: async () => structuredClone(disk),
        save: async (v) => {
          disk = structuredClone(v)
        },
      },
      now: () => ZERO + now * UNIT,
      startAt: ZERO + fin * UNIT - PERIOD_MS,
      busy: () => false,
      notices: () => [],
      log: () => {},
      sweepMs: 0,
    })
  let k = await open()
  const times = () =>
    k
      .snapshot()
      .items.filter((i) => i.status === 'wait')
      .map((i) => (i.at - ZERO) / UNIT)
      .sort((a, b) => a - b)
      .join(',') || '-'
  const tell = async (text: string, requestId = `req-${++n}`) => {
    const before = times()
    await k.observe({ text, home: true, requestId, accepted: true })
    return times() !== before
  }
  for (const e of seq) {
    result = false
    if (TICK[e] !== undefined) {
      now += TICK[e]
      await k.sweep()
    } else if (ADD[e] !== undefined) {
      const text = `${say(now + ADD[e])}に声をかけて`
      result = await tell(text)
      last = { text, requestId: `req-${n}` }
    } else if (MOVE[e] !== undefined) result = await tell(`声かけを${say(now + MOVE[e])}に変えて`)
    else if (e === 'C') result = await tell('声かけは全部取り消して')
    else if (e === 'D') result = await tell('声かけはやめて')
    else if (e === 'Z') await tell('今日は寒いね')
    else if (e === 'F') {
      const p = k.peek()
      result = !!p && !!(await k.claim(p.id)) && (await k.confirm(p.id))
      if (result) shown++
    } else if (e === 'T') {
      const p = k.peek()
      result = !!p && !!(await k.claim(p.id))
      if (p && result) held.push(p.id)
    } else if (e === 'S') {
      // 取消や時計で流れた分は、画面がもう持っていない。いちばん新しい分を確かめる。
      const id = held.pop()
      result = await k.confirm(id)
      if (result) shown++
      // 一度通った確認は、もう通らない。
      if (await k.confirm(id)) shown++
    } else if (e === 'A') await tell(last?.text ?? '', last?.requestId)
    else if (e === 'R') k = await open()
    else throw Error(`unknown event ${e}`)
  }
  return `${result ? 1 : 0} ${now} ${times()} ${shown}`
}

it('モデルの並びと、結果・待っている約束・声をかけた回数が一致する', async () => {
  const lines = gunzipSync(readFileSync(new URL('../../contract/koekake-model/cases.txt.gz', import.meta.url)))
    .toString()
    .trim()
    .split('\n')
  expect(lines.length).toBeGreaterThan(80_000)
  const bad: string[] = []
  for (const line of lines) {
    const [start, fin, seq, ...want] = line.split(' ')
    const got = await replay(Number(start), Number(fin), String(seq))
    if (got !== want.join(' ') && bad.length < 10) bad.push(`${line} => ${got}`)
  }
  expect(bad).toEqual([])
}, 180_000)
