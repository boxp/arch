import { describe, expect, it } from 'vitest'
import { type Kind, parseOsc, TouchSignal } from './vrchat-osc.js'

// 期待値は仕様（vault Projects/kohako-home/vrchat-room-spec.md「接触の信号」と contact-osc-probe-spec.md の表）から書く。
const str = (s: string) => {
  const b = Buffer.from(`${s}\0`, 'latin1')
  return Buffer.concat([b, Buffer.alloc((4 - (b.length % 4)) % 4)])
}
const msg = (address: string, types: string, args = Buffer.alloc(0)) =>
  Buffer.concat([str(address), str(`,${types}`), args])
const bundle = (...items: Buffer[]) =>
  Buffer.concat([
    str('#bundle'),
    Buffer.alloc(8),
    ...items.flatMap((x) => {
      const size = Buffer.alloc(4)
      size.writeInt32BE(x.length)
      return [size, x]
    }),
  ])
const TOUCH = '/avatar/parameters/KohakoRoomTouch'

describe('OSC の読み取り', () => {
  it('許可した宛名の真偽だけを接触として読む', () => {
    expect(parseOsc(msg(TOUCH, 'T'))).toEqual(['T'])
    expect(parseOsc(msg(TOUCH, 'F'))).toEqual(['F'])
    expect(parseOsc(msg(TOUCH, 'i', Buffer.from([0, 0, 0, 1])))).toEqual(['wrongtype'])
    expect(parseOsc(msg(TOUCH, 'TT'))).toEqual(['wrongtype'])
  })
  it('ほかの宛名は件数だけにし、宛名も値も返さない', () => {
    for (const address of [
      `${TOUCH}2`,
      '/avatar/parameters/Voice',
      '/avatar/parameters/kohakoroomtouch',
      '/chatbox/input',
    ])
      expect(parseOsc(msg(address, 'T'))).toEqual(['other'])
    expect(parseOsc(msg('/avatar/change', 's', str('avtr_secret')))).toEqual(['change'])
  })
  it('束を 4 段まで開き、壊れた物で止まらない', () => {
    let nested = msg(TOUCH, 'T')
    for (let i = 0; i < 4; i++) nested = bundle(nested)
    expect(parseOsc(nested)).toEqual(['T'])
    expect(parseOsc(bundle(nested))).toEqual(['broken'])
    expect(parseOsc(bundle(msg(TOUCH, 'T'), msg('/x', 'T'), msg(TOUCH, 'F')))).toEqual(['T', 'other', 'F'])
    const whole = bundle(msg(TOUCH, 'T'))
    for (let n = 0; n < whole.length; n++) expect(parseOsc(whole.subarray(0, n))).not.toContain('T')
    for (const junk of [Buffer.alloc(0), Buffer.from('hello'), Buffer.from([0, 0, 0, 0]), str('x')])
      expect(parseOsc(junk)).toEqual(['broken'])
  })
})

/** 仕様の表から別に書いた模型。 */
function model(steps: [Kind, number][]) {
  let state: 'unknown' | 'on' | 'off' = 'unknown',
    onAt = 0
  const counted: number[] = []
  for (const [kind, t] of steps) {
    if (state === 'on' && t - onAt >= 10_000) state = 'unknown'
    if (kind === 'change') state = 'unknown'
    if (kind === 'F') state = 'off'
    if (kind === 'T' && state !== 'on') {
      state = 'on'
      onAt = t
      if (counted.length === 0 || t - (counted.at(-1) as number) >= 500) counted.push(t)
    }
  }
  return { state, counted }
}

describe('接触の数え方', () => {
  it('表の例', () => {
    const run = (...steps: [Kind, number][]) => {
      const s = new TouchSignal()
      for (const [k, t] of steps) s.input(k, t)
      return s.touches
    }
    expect(run(['T', 0])).toBe(1)
    expect(run(['T', 0], ['T', 900])).toBe(1)
    expect(run(['T', 0], ['F', 600], ['T', 1200])).toBe(2)
    expect(run(['F', 0])).toBe(0)
    expect(run(['T', 0], ['F', 100], ['T', 200])).toBe(1)
    expect(run(['T', 0], ['change', 600], ['T', 700])).toBe(2)
    expect(run(['T', 0], ['T', 10_000])).toBe(2)
    expect(run(['wrongtype', 0], ['other', 1], ['broken', 2])).toBe(0)
  })
  it('5 種の知らせ×3 種の間隔の長さ 5 までの全ての並びが模型と一致する', () => {
    const kinds: Kind[] = ['T', 'F', 'change', 'other', 'wrongtype']
    const gaps = [100, 600, 10_000]
    let checked = 0
    const walk = (steps: [Kind, number][]) => {
      if (steps.length) {
        const s = new TouchSignal()
        for (const [k, t] of steps) s.input(k, t)
        const want = model(steps)
        if (s.touches !== want.counted.length || s.lastTouchAt !== want.counted.at(-1) || s.state !== want.state)
          throw Error(`mismatch ${JSON.stringify(steps)}`)
        checked++
      }
      if (steps.length === 5) return
      const from = steps.at(-1)?.[1] ?? 0
      for (const k of kinds)
        if (!steps.length) walk([[k, 1000]])
        else for (const g of gaps) walk([...steps, [k, from + g]])
    }
    walk([])
    expect(checked).toBe(5 * (1 + 15 + 15 ** 2 + 15 ** 3 + 15 ** 4))
  })
})
