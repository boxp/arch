import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { ARM_HALF, armIdle, armRequest, armTick, type ArmSwap } from './arm-swap'

// 期待値は vault の nextgen-acting-spec.md（R7・R8・状態図）と Lean モデル contract/arm-swap-model の cases.txt から。
const same = (a: string, b: string) => a === b
const TICK = 1 / 16

describe('腕の入替（K7 方式）の例', () => {
  it('半周期は 0.125 秒（入替全体で 0.25 秒）', () => {
    expect(ARM_HALF).toBe(0.125)
  })
  it('止まっている a に b → 0.125 秒で b へ飛び、0.25 秒で止まる', () => {
    let s: ArmSwap<string> = armRequest(armIdle('a'), 'b', same)
    expect([s.phase, s.shown, s.opacity]).toEqual(['down', 'a', 1])
    s = armTick(s, TICK)
    expect([s.shown, s.opacity]).toEqual(['a', 0.5])
    s = armTick(s, TICK)
    expect([s.phase, s.shown, s.opacity]).toEqual(['up', 'b', 0])
    s = armTick(armTick(s, TICK), TICK)
    expect([s.phase, s.shown, s.opacity]).toEqual(['idle', 'b', 1])
  })
  it('上がり中で不透明度 0 のときの要求は、その場で替えて上がり直す（例9）', () => {
    const s = armRequest(armTick(armTick(armRequest(armIdle('a'), 'b', same), TICK), TICK), 'c', same)
    expect([s.phase, s.shown, s.target, s.opacity]).toEqual(['up', 'c', 'c', 0])
  })
  it('同じ姿勢の要求では何もしない', () => {
    expect(armRequest(armIdle('a'), 'a', same)).toEqual(armIdle('a'))
  })
})

describe('armRequest・armTick は Lean モデルの全ての並び（長さ 6 まで）で同じ', () => {
  const lines = readFileSync(new URL('../../contract/arm-swap-model/cases.txt', import.meta.url), 'utf8')
    .trim()
    .split('\n')
  it('並びは 5,460 本', () => {
    expect(lines.length).toBe(5460)
  })
  it('各出来事のあとの描く姿勢・不透明度と最後の飛ばす先が一致', () => {
    const bad: string[] = []
    for (const line of lines) {
      const [seq, res, target] = line.split(' ') as [string, string, string]
      const want = res.split('.')
      let s = armIdle('a')
      const got: string[] = []
      for (const code of seq.split('.')) {
        s = code === 't' ? armTick(s, TICK) : armRequest(s, code.toLowerCase(), same)
        got.push(`${s.shown}:${Math.round(s.opacity * 2)}`)
      }
      if (got.join('.') !== want.join('.') || s.target !== target) bad.push(`${line} ≠ ${got.join('.')} ${s.target}`)
    }
    expect(bad.slice(0, 5)).toEqual([])
  })
})
