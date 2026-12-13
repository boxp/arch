import { describe, expect, it } from 'vitest'
import type { Player } from './rig'
import { actingFor, rigModels, type RigModel } from './model'
import { createActingStage } from './gesture'
import { createParamsStage, EMOTION_PARAMS, vowelFor } from './nextgen-acting'

// 期待値は vault の nextgen-acting-spec.md（spec_feature kohako-nextgen-acting）の R1・R4・R6・R9・R10 と例から。

function fakePlayer() {
  const values = new Map<string, number>()
  const calls: string[] = []
  const player = {
    parameters: [] as string[],
    expressions: ['smile'],
    expression: (name: string | null) => calls.push(`expression:${name}`),
    setParameter: (id: string, v: number) => values.set(id, v),
    parameterRanges: () => [],
    parameterValues: () => [],
    update: (_dt: number) => calls.push('update'),
  }
  return { player, values, calls }
}
const run = (p: { update(dt: number): void }, seconds: number) => {
  for (let t = 0; t < seconds - 1e-9; t += 1 / 60) p.update(1 / 60)
}

describe('R1 演技の作り方の振り分け', () => {
  it('v11r は v11r、次世代は params、その他は無し（モデル設定から）', () => {
    const byId = (id: string) => rigModels.find((m) => m.id === id) as RigModel
    expect(actingFor(byId('kohako-full-v11r'))).toBe('v11r')
    expect(actingFor(byId('kohako-next-v1'))).toBe('params')
    expect(actingFor(byId('kohako-full-v11q'))).toBeUndefined()
    expect(actingFor(byId('kohako-v45'))).toBeUndefined()
  })
  it('acting を書いていない古い呼び出しは ID が kohako-full-v11r のときだけ v11r', () => {
    expect(actingFor({ id: 'kohako-full-v11r' } as RigModel)).toBe('v11r')
    expect(actingFor({ id: 'kohako-full-v9' } as RigModel)).toBeUndefined()
    expect(actingFor({ id: 'kohako-full-v11r', acting: 'params' } as RigModel)).toBe('params')
  })
  it('例3: acting 無しは表情名だけ合わせる舞台', () => {
    const { player, calls } = fakePlayer()
    const stage = createActingStage(player as unknown as Player, { id: 'kohako-v45' } as RigModel)
    stage.setEmotion('smile')
    expect(calls).toEqual(['expression:smile'])
  })
  it('params のモデルでは表情名の舞台を使わず、パラメータの舞台になる', () => {
    const { player, values, calls } = fakePlayer()
    const stage = createActingStage(player as unknown as Player, { id: 'kohako-next-v1', acting: 'params' } as RigModel)
    stage.setEmotion('troubled')
    run(player, 0.5)
    expect(calls.some((c) => c.startsWith('expression'))).toBe(false)
    expect(values.get('ParamMouthShape')).toBeCloseTo(-0.8, 2)
    expect(stage.report().acting).toBe('params')
  })
})

describe('R4 表情の表', () => {
  it('表の値（表にない値は 0）', () => {
    expect(EMOTION_PARAMS.troubled).toMatchObject({ ParamMouthShape: -0.8, ParamBrowLY: 0.4, ParamBrowRY: 0.4 })
    expect(EMOTION_PARAMS.smileClosed).toMatchObject({ ParamEyeLSmile: 1, ParamEyeRSmile: 1, ParamCheek: 0.4 })
    expect(EMOTION_PARAMS.surprised).toMatchObject({ ParamEyeSurprise: 1, ParamBrowLY: 1 })
    expect(EMOTION_PARAMS.shy).toMatchObject({ ParamCheek: 1, ParamMouthShape: 0.3 })
    expect(Object.values(EMOTION_PARAMS.neutral).every((v) => v === 0)).toBe(true)
  })
  it('例2: troubled は 0.2 秒で寄る（95% 以上）、neutral に戻すと 0 へ戻る', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.setEmotion('troubled')
    run(player, 0.2)
    expect(values.get('ParamMouthShape') as number).toBeLessThan(-0.76)
    expect(values.get('ParamBrowLAngle') as number).toBeGreaterThan(0.57)
    expect(values.get('ParamBrowRAngle') as number).toBeGreaterThan(0.57)
    stage.setEmotion('neutral')
    run(player, 0.5)
    expect(Math.abs(values.get('ParamMouthShape') as number)).toBeLessThan(0.01)
  })
  it('reset で中立へ', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.setEmotion('shy')
    run(player, 0.5)
    stage.reset()
    run(player, 0.5)
    expect(values.get('ParamCheek') as number).toBeLessThan(0.01)
  })
  it('値は p2l の評価（元の update）より先に置く', () => {
    const { player, calls } = fakePlayer()
    const order: string[] = []
    player.setParameter = () => {
      order.push('set')
      return new Map()
    }
    player.update = () => {
      order.push('update')
      return 0
    }
    createParamsStage(player as unknown as Player).setEmotion('smile')
    player.update(1 / 60)
    expect(order[order.length - 1]).toBe('update')
    expect(order.indexOf('set')).toBeLessThan(order.indexOf('update'))
    expect(calls).toEqual([])
  })
})

describe('R6 母音', () => {
  it('例6: viseme.ts の形に最も近い母音', () => {
    expect(vowelFor(0.3, 0.8)).toBe(2)
    expect(vowelFor(0.6, 0.84)).toBe(4)
    expect(vowelFor(0.9, 1)).toBe(0)
    expect(vowelFor(0.3, 1.12)).toBe(1)
    expect(vowelFor(0.55, 1.06)).toBe(3)
  })
  it('setViseme は MouthVowel だけを書き、null で 0、MouthOpenY は書かない', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.setViseme?.({ open: 0.3, width: 0.8 })
    player.update(1 / 60)
    expect(values.get('ParamMouthVowel')).toBe(2)
    stage.setViseme?.(null)
    player.update(1 / 60)
    expect(values.get('ParamMouthVowel')).toBe(0)
    expect(values.has('ParamMouthOpenY')).toBe(false)
  })
})

describe('R9 頭・視線・なで', () => {
  it('待機の頭となでのずれを足して角度へ', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.setIdlePose?.({ headX: 10, eyeX: 0.5, lean: 0.2 })
    stage.setPetOffset?.({ headX: 5, headY: 0, headZ: -3 })
    run(player, 1)
    expect(values.get('ParamAngleX')).toBeCloseTo(15, 1)
    expect(values.get('ParamAngleZ')).toBeCloseTo(-3, 1)
    expect(values.get('ParamEyeBallX')).toBeCloseTo(0.5, 2)
    expect(values.get('ParamBodyLean')).toBeCloseTo(0.2, 2)
  })
  it('なでると目を閉じる（0.15 秒で閉じ、離すと開く）', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.setPetEyes?.(true)
    run(player, 0.15)
    expect(values.get('ParamEyeLOpen') as number).toBeLessThan(0.05)
    expect(values.get('ParamEyeROpen') as number).toBeLessThan(0.05)
    stage.setPetEyes?.(false)
    run(player, 0.3)
    expect(values.get('ParamEyeLOpen') as number).toBeGreaterThan(0.95)
  })
})

describe('R4 笑い目は目を閉じる（例12）', () => {
  it('smileClosed で 0.2 秒後に EyeOpen ほぼ 0・EyeSmile ほぼ 1、neutral で開いて戻り終わったら書かない', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    run(player, 0.1)
    expect(values.has('ParamEyeLOpen')).toBe(false)
    stage.setEmotion('smileClosed')
    run(player, 0.2)
    expect(values.get('ParamEyeLOpen') as number).toBeLessThan(0.05)
    expect(values.get('ParamEyeROpen') as number).toBeLessThan(0.05)
    expect(values.get('ParamEyeLSmile') as number).toBeGreaterThan(0.95)
    stage.setEmotion('neutral')
    run(player, 0.2)
    expect(values.get('ParamEyeLOpen') as number).toBeGreaterThan(0.95)
    run(player, 0.5)
    values.delete('ParamEyeLOpen')
    run(player, 0.1)
    expect(values.has('ParamEyeLOpen')).toBe(false)
  })
  it('smile（目は開いたまま）では EyeOpen を書かない', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.setEmotion('smile')
    run(player, 0.5)
    expect(values.has('ParamEyeLOpen')).toBe(false)
  })
})

describe('R10 着座', () => {
  it('例7: 着座は false を返し何も変えない', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    const before = new Map(values)
    expect(stage.setSeat?.({ level: 1, chair: 1, swingRight: 0, swingLeft: 0 })).toBe(false)
    expect(values).toEqual(before)
  })
})

describe('3b の腕（詳しくは nextgen-arms.test.ts）', () => {
  it('身振りで腕のパラメータが動き、report は K7 方式・待機の腕は pending（3c）', () => {
    const { player, values } = fakePlayer()
    const stage = createParamsStage(player as unknown as Player)
    stage.playGesture('joy')
    run(player, 0.5)
    expect(values.get('ParamArmRA')).toBe(120)
    expect(stage.report()).toMatchObject({ arms: 'k7', idleArms: 'pending' })
  })
})
