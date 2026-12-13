import { describe, expect, it } from 'vitest'
import { createParamsStage, idleArmTarget } from './nextgen-acting'
import type { Player } from './rig'

// 期待値は vault の nextgen-acting-spec.md（spec_feature kohako-nextgen-acting）の R12 と例 13〜15 から。

const MESH_IDS = ['ArtMeshFace', 'ArtMeshHandwearR', 'ArtMeshHandwearL']
function fakePlayer() {
  const values = new Map<string, number>()
  const player = {
    parameters: [] as string[],
    expressions: [],
    meshIds: MESH_IDS,
    rig: 7,
    rt: { p2l_mesh_opacity: (_rig: number, _m: number) => 1 },
    expression: () => {},
    setParameter: (id: string, v: number) => values.set(id, v),
    parameterRanges: () => [],
    parameterValues: () => [],
    behaviors: (_f: number) => {},
    lipSync: (_l: number) => {},
    update: (_dt: number) => {},
  }
  return { player, values }
}
const TICK = 1 / 16
const tick = (p: { update(dt: number): void }, n = 1) => {
  for (let i = 0; i < n; i++) p.update(TICK)
}
const opacity = (player: { rt: { p2l_mesh_opacity(r: number, m: number): number } }, id: string) =>
  player.rt.p2l_mesh_opacity(7, MESH_IDS.indexOf(id))
const TIDY = { right: { up: 0.08, fo: 1.05, ha: -0.15 }, left: { up: 0.07, fo: 0.98, ha: -0.25 } }
const DEG = 180 / Math.PI

describe('R12 写し方', () => {
  it('肩・手首は度へ、肘は 90/1.05 倍、範囲に収める', () => {
    const t = idleArmTarget({ up: 0.08, fo: 1.05, ha: -0.15 })
    expect(t.a).toBeCloseTo(0.08 * DEG, 6)
    expect(t.b).toBeCloseTo(90, 6)
    expect(t.hand).toBeCloseTo(-0.15 * DEG, 6)
    expect(t.form).toBe(0)
    expect(idleArmTarget({ fo: 0.98 }).b).toBeCloseTo(84, 6)
    expect(idleArmTarget({ up: -1, fo: -0.5, ha: 2 })).toEqual({ a: -30, b: 0, hand: 60, form: 0 })
    expect(idleArmTarget({ up: 3, fo: 3, ha: -2 })).toEqual({ a: 120, b: 140, hand: -60, form: 0 })
    expect(idleArmTarget(undefined)).toEqual({ a: 0, b: 0, hand: 0, form: 0 })
  })
})

describe('R12 大きな姿勢（例13）', () => {
  it('tidy は K7 で入れ替え、途中の肘は出ない。null で同じく戻る', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    tick(player)
    stage.setIdleArmSet?.(TIDY)
    tick(player)
    expect(opacity(player, 'ArtMeshHandwearR')).toBe(0.5)
    expect(values.get('ParamArmRB')).toBe(0)
    stage.setIdleArmSet?.(TIDY) // 毎コマ同じ形を渡しても入れ替え直さない
    tick(player)
    expect(opacity(player, 'ArtMeshHandwearR')).toBe(0)
    expect(values.get('ParamArmRB')).toBeCloseTo(90, 6)
    expect(values.get('ParamArmRA')).toBeCloseTo(0.08 * DEG, 6)
    expect(values.get('ParamHandR')).toBeCloseTo(-0.15 * DEG, 6)
    expect(values.get('ParamArmLB')).toBeCloseTo(84, 6)
    const seen = new Set<number>()
    for (let i = 0; i < 6; i++) {
      stage.setIdleArmSet?.(TIDY)
      tick(player)
      seen.add(Math.round(values.get('ParamArmRB') as number))
    }
    expect(opacity(player, 'ArtMeshHandwearL')).toBe(1)
    expect([...seen]).toEqual([90])
    stage.setIdleArmSet?.(null)
    tick(player, 2)
    expect(opacity(player, 'ArtMeshHandwearR')).toBe(0)
    expect(values.get('ParamArmRB')).toBe(0)
    tick(player, 2)
    expect(opacity(player, 'ArtMeshHandwearR')).toBe(1)
  })
  it('?arms=continuous では補間（入替なし）', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player, { arms: 'continuous' })
    stage.setIdleArmSet?.(TIDY)
    tick(player)
    expect(opacity(player, 'ArtMeshHandwearR')).toBe(1)
    const b = values.get('ParamArmRB') as number
    expect(b).toBeGreaterThan(0)
    expect(b).toBeLessThan(90)
  })
})

describe('R12 小さな揺れ（例14）', () => {
  it('入替なしで 0.25 秒で寄る', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    for (let i = 0; i < 4; i++) {
      stage.setIdleArms?.({ right: { up: 0.05 }, left: { up: -0.05 } })
      tick(player)
      expect(opacity(player, 'ArtMeshHandwearR')).toBe(1)
    }
    // R7: 0.25 秒で 98% 寄る
    expect(values.get('ParamArmRA') as number).toBeGreaterThanOrEqual(0.98 * 0.05 * DEG - 1e-9)
    expect(values.get('ParamArmLA') as number).toBeLessThanOrEqual(-0.98 * 0.05 * DEG + 1e-9)
  })
  it('肩の差が大きくても揺れは入れ替えない', () => {
    const { player } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.setIdleArms?.({ right: { up: 0.6 } })
    tick(player)
    expect(opacity(player, 'ArtMeshHandwearR')).toBe(1)
  })
  it('大きな姿勢が出ている間は揺れより姿勢が勝つ', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.setIdleArmSet?.(TIDY)
    stage.setIdleArms?.({ right: { up: 0.05 } })
    tick(player, 8)
    expect(values.get('ParamArmRB')).toBeCloseTo(90, 6)
  })
})

describe('R12 身振りとの優先（例15）', () => {
  it('tidy 中の喜びは身振りの腕、終わると tidy へ戻る', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.setIdleArmSet?.(TIDY)
    tick(player, 6)
    stage.playGesture('joy')
    tick(player, 6)
    expect(values.get('ParamArmRA')).toBe(120)
    for (let i = 0; i < 16 * 4; i++) {
      stage.setIdleArmSet?.(TIDY)
      tick(player)
    }
    expect(values.get('ParamArmRB')).toBeCloseTo(90, 6)
    expect(opacity(player, 'ArtMeshHandwearR')).toBe(1)
  })
  it('身振りの間に揺れが来ても身振りの腕は変えない', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.playGesture('joy')
    tick(player, 6)
    stage.setIdleArms?.({ right: { up: 0.05 } })
    tick(player, 4)
    expect(values.get('ParamArmRA')).toBe(120)
  })
  it('reset は待機の姿勢へ戻す（休みへ固定しない）', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.setIdleArmSet?.(TIDY)
    stage.playGesture('joy')
    tick(player, 6)
    stage.reset()
    tick(player, 6)
    expect(values.get('ParamArmRB')).toBeCloseTo(90, 6)
  })
})
