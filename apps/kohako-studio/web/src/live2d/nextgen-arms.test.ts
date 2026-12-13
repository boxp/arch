import { describe, expect, it } from 'vitest'
import { HAND_MESHES, HEAD_MESHES, petMeshesFor } from '../home/touch'
import { rigModels, type RigModel } from './model'
import { createParamsStage, GESTURE_ARMS } from './nextgen-acting'
import type { Player } from './rig'

// 期待値は vault の nextgen-acting-spec.md（spec_feature kohako-nextgen-acting）の R5・R7・R8・R11 と例 4・5・9〜11 から。

const MESH_IDS = ['ArtMeshFace', 'ArtMeshHandwearR', 'ArtMeshHandwearR3', 'ArtMeshHandwearL', 'ArtMeshHandwearL12']
function fakePlayer() {
  const values = new Map<string, number>()
  const flags: number[] = []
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
    behaviors: (f: number) => flags.push(f),
    lipSync: (_l: number) => flags.push(1 | 2 | 4 | 8),
    update: (_dt: number) => {},
  }
  return { player, values, flags }
}
const TICK = 1 / 16
const tick = (p: { update(dt: number): void }, n = 1) => {
  for (let i = 0; i < n; i++) p.update(TICK)
}
const opacityOf = (player: { rt: { p2l_mesh_opacity(r: number, m: number): number } }, id: string) =>
  player.rt.p2l_mesh_opacity(7, MESH_IDS.indexOf(id))

describe('R7 身振りの表', () => {
  it('表の値（度・手の形）', () => {
    expect(GESTURE_ARMS.joy).toEqual({
      right: { a: 120, b: 15, hand: 0, form: 0 },
      left: { a: 120, b: 15, hand: 0, form: 0 },
    })
    expect(GESTURE_ARMS.halt?.right).toEqual({ a: 95, b: 20, hand: -10, form: 0 })
    expect(GESTURE_ARMS.greet?.right).toEqual({ a: 120, b: 30, hand: 0, form: 0 })
    expect(GESTURE_ARMS.guide?.right).toEqual({ a: 45, b: 15, hand: 10, form: 3 })
    expect(GESTURE_ARMS.shyHand?.right).toEqual({ a: 35, b: 135, hand: 0, form: 1 })
    expect(GESTURE_ARMS.nod).toBeUndefined()
  })
})

describe('R7 K7 方式（例4）', () => {
  it('喜び: 0.125 秒は待機の腕のまま薄くなり、0.125 秒で姿勢が飛び、0.25 秒で戻る。途中の肩の角度は出ない', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    tick(player)
    stage.playGesture('joy')
    const seen = new Set<number>()
    tick(player)
    expect(opacityOf(player, 'ArtMeshHandwearR')).toBe(0.5)
    expect(values.get('ParamArmRA')).toBe(0)
    seen.add(values.get('ParamArmRA') as number)
    tick(player)
    expect(opacityOf(player, 'ArtMeshHandwearR3')).toBe(0)
    expect(values.get('ParamArmRA')).toBe(120)
    expect(values.get('ParamArmLA')).toBe(120)
    tick(player, 2)
    expect(opacityOf(player, 'ArtMeshHandwearL12')).toBe(1)
    for (let i = 0; i < 8; i++) {
      tick(player)
      seen.add(values.get('ParamArmRA') as number)
    }
    expect([...seen].sort()).toEqual([0, 120])
  })
  it('腕でない層の不透明度は変えない', () => {
    const { player } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.playGesture('joy')
    tick(player)
    expect(opacityOf(player, 'ArtMeshFace')).toBe(1)
  })
  it('身振りが終わると休みの姿勢へ入れ替えて戻る', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.playGesture('joy')
    tick(player, 32) // 2 秒
    expect(values.get('ParamArmRA')).toBe(0)
    expect(opacityOf(player, 'ArtMeshHandwearR')).toBe(1)
  })
})

describe('R8 割り込み（例5）', () => {
  it('下がり中に制止 → 喜びは描かれず制止へ飛ぶ。左腕は休みのまま', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.playGesture('joy')
    tick(player)
    stage.playGesture('halt')
    const rightA = new Set<number>(),
      leftA = new Set<number>()
    for (let i = 0; i < 12; i++) {
      tick(player)
      rightA.add(values.get('ParamArmRA') as number)
      leftA.add(values.get('ParamArmLA') as number)
    }
    expect([...rightA].every((a) => a === 0 || a === 95)).toBe(true)
    expect(rightA.has(95)).toBe(true)
    expect([...leftA]).toEqual([0])
    expect(values.get('ParamArmRB')).toBe(20)
  })
  it('照れの手は発話が始まったら拳を下げる姿勢へ入れ替える', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.playGesture('shyHand')
    tick(player, 16)
    expect(values.get('ParamHandRForm')).toBe(1)
    stage.setViseme?.({ open: 0.9, width: 1 })
    tick(player, 2)
    expect(values.get('ParamHandRForm')).toBe(2)
    expect(values.get('ParamArmRA')).toBe(20)
    expect(values.get('ParamArmRB')).toBe(120)
  })
  it('cancelGesture は同じ印の身振りだけ休みへ戻す', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.playGesture('guide', 'idle')
    tick(player, 8)
    stage.cancelGesture?.('other')
    tick(player, 8)
    expect(values.get('ParamHandRForm')).toBe(3)
    stage.cancelGesture?.('idle')
    tick(player, 8)
    expect(values.get('ParamHandRForm')).toBe(0)
    expect(values.get('ParamArmRA')).toBe(0)
  })
})

describe('?arms=continuous', () => {
  it('不透明度は 1 のまま、肩は途中の角度を通って補間される', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player, { arms: 'continuous' })
    stage.playGesture('joy')
    tick(player, 2)
    expect(opacityOf(player, 'ArtMeshHandwearR')).toBe(1)
    const a = values.get('ParamArmRA') as number
    expect(a).toBeGreaterThan(5)
    expect(a).toBeLessThan(110)
    tick(player, 6)
    expect(values.get('ParamArmRA') as number).toBeGreaterThan(110)
  })
})

describe('身振りの体・頭', () => {
  it('首かしげは v11r のクリップと同じ時刻で頭を傾ける', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.playGesture('tilt')
    tick(player, 13) // 0.81 秒
    expect(values.get('ParamAngleZ') as number).toBeGreaterThan(8)
    tick(player, 40)
    expect(Math.abs(values.get('ParamAngleZ') as number)).toBeLessThan(0.5)
  })
})

describe('R5 まばたき（例11）', () => {
  it('笑い目の間だけ behaviors から BLINK を外し、lipSync のあとも外し直す', () => {
    const { player, flags } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.setEmotion('smileClosed')
    tick(player)
    expect((flags.at(-1) as number) & 1).toBe(0)
    expect((flags.at(-1) as number) & 6).toBe(6)
    ;(player as unknown as Player).lipSync(0.5)
    expect((flags.at(-1) as number) & 1).toBe(0)
    expect((flags.at(-1) as number) & 8).toBe(8)
    stage.setEmotion('neutral')
    tick(player)
    expect((flags.at(-1) as number) & 1).toBe(1)
  })
  it('なでて目を閉じている間も BLINK を外す', () => {
    const { player, flags } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.setPetEyes?.(true)
    tick(player)
    expect((flags.at(-1) as number) & 1).toBe(0)
  })
})

describe('R11 なでの当たり判定の層名（例10）', () => {
  const byId = (id: string) => rigModels.find((m) => m.id === id) as RigModel
  it('v11r は今の HEAD_MESHES・HAND_MESHES', () => {
    expect(petMeshesFor(byId('kohako-full-v11r'))).toEqual({ head: HEAD_MESHES, hand: HAND_MESHES })
  })
  it('次世代の手は armX-hand-* の 8 枚、頭は今と同じ 4 枚', () => {
    const m = petMeshesFor(byId('kohako-next-v1'))
    expect(m.head).toEqual(['ArtMeshFrontHair', 'ArtMeshFrontHairL', 'ArtMeshFrontHairR', 'ArtMeshFace'])
    expect([...m.hand].sort()).toEqual(
      [2, 3, 4, 5].flatMap((i) => [`ArtMeshHandwearL${i}`, `ArtMeshHandwearR${i}`]).sort(),
    )
  })
})
