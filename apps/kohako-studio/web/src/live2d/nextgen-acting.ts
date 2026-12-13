// BOXP-1179 段3: 次世代モデル（kohako-next-*、RigModel.acting === 'params'）の演技の舞台。
// v11r の層番号・座標・補修は使わず、モデルのパラメータだけを動かす。仕様は vault の nextgen-acting-spec.md
// （spec_feature kohako-nextgen-acting）。3a は R1〜R4・R6・R9・R10、3b は腕の入替（R7・R8）・まばたきの抑え（R5）。なでの層名（R11）は home/touch.ts の petMeshesFor。
import type { ActingStage, Emotion, Gesture } from './acting'
import { armIdle, armRequest, armTick, type ArmSwap } from './arm-swap'
import { clips, sample } from './gesture'
import { installMipmaps, textureSizes } from './mipmaps'
import type { Player } from './rig'

const FACE_PARAMS = [
  'ParamEyeLSmile',
  'ParamEyeRSmile',
  'ParamEyeSurprise',
  'ParamMouthShape',
  'ParamCheek',
  'ParamBrowLY',
  'ParamBrowRY',
  'ParamBrowLAngle',
  'ParamBrowRAngle',
] as const
type FaceParam = (typeof FACE_PARAMS)[number]

const face = (v: {
  smile?: number
  surprise?: number
  shape?: number
  cheek?: number
  browY?: number
  browAngle?: number
}): Record<FaceParam, number> => ({
  ParamEyeLSmile: v.smile ?? 0,
  ParamEyeRSmile: v.smile ?? 0,
  ParamEyeSurprise: v.surprise ?? 0,
  ParamMouthShape: v.shape ?? 0,
  ParamCheek: v.cheek ?? 0,
  ParamBrowLY: v.browY ?? 0,
  ParamBrowRY: v.browY ?? 0,
  ParamBrowLAngle: v.browAngle ?? 0,
  ParamBrowRAngle: v.browAngle ?? 0,
})

/** R4 の表。 */
export const EMOTION_PARAMS: Readonly<Record<Emotion, Readonly<Record<FaceParam, number>>>> = {
  neutral: face({}),
  smile: face({ shape: 0.6, cheek: 0.3, browY: 0.3 }),
  smileClosed: face({ smile: 1, shape: 0.6, cheek: 0.4, browY: 0.3 }),
  surprised: face({ surprise: 1, browY: 1 }),
  serious: face({ shape: -0.4, browY: -0.6, browAngle: -0.5 }),
  troubled: face({ shape: -0.8, browY: 0.4, browAngle: 0.6 }),
  shy: face({ shape: 0.3, cheek: 1, browAngle: 0.3 }),
}

// R6: viseme.ts の形の表（あ・い・う・え・お）。番号はリグの ParamMouthVowel。
const VOWEL_SHAPES: readonly (readonly [number, number])[] = [
  [0.9, 1],
  [0.3, 1.12],
  [0.3, 0.8],
  [0.55, 1.06],
  [0.7, 0.85],
]
export function vowelFor(open: number, width: number): number {
  let best = 0,
    bestD = Number.POSITIVE_INFINITY
  VOWEL_SHAPES.forEach(([o, w], i) => {
    const d = (open - o) ** 2 + (2 * (width - w)) ** 2
    if (d < bestD) {
      bestD = d
      best = i
    }
  })
  return best
}

const POSE_PARAMS = {
  headX: 'ParamAngleX',
  headY: 'ParamAngleY',
  headZ: 'ParamAngleZ',
  bodyX: 'ParamBodyAngleX',
  bodyZ: 'ParamBodyAngleZ',
  lean: 'ParamBodyLean',
  eyeX: 'ParamEyeBallX',
  eyeY: 'ParamEyeBallY',
} as const
type PoseKey = keyof typeof POSE_PARAMS

// R7: 身振りの腕（度・手の形）。right はキャラの右（ParamArmR）。肩 0 は下げた腕・90 でほぼ水平・120 で頭の上の斜め上、
// 肘は体の内側へ曲がる向きだけ（3c の描画で確認して 3b の初期値から直した。変えたら仕様の表も直す）。
export type ArmTarget = { a: number; b: number; hand: number; form: number }
type Side = 'left' | 'right'
const REST: ArmTarget = { a: 0, b: 0, hand: 0, form: 0 }
const JOY: ArmTarget = { a: 120, b: 15, hand: 0, form: 0 }
const HALT: ArmTarget = { a: 95, b: 20, hand: -10, form: 0 }
const GREET: ArmTarget = { a: 120, b: 30, hand: 0, form: 0 }
const GUIDE: ArmTarget = { a: 45, b: 15, hand: 10, form: 3 }
const SHY: ArmTarget = { a: 35, b: 135, hand: 0, form: 1 }
/** R8: 照れの手の発話後（拳を下げる）。 */
const SHY_SPEAK: ArmTarget = { a: 20, b: 120, hand: 0, form: 2 }
export const GESTURE_ARMS: Partial<Record<Gesture, Partial<Record<Side, ArmTarget>>>> = {
  joy: { right: JOY, left: JOY },
  halt: { right: HALT },
  greet: { right: GREET },
  guide: { right: GUIDE },
  shyHand: { right: SHY },
}
/** 腕を休みへ戻す時刻（秒）。v11r のクリップの戻り始めに合わせ、0.25 秒の入替が長さの内に収まる。 */
const RELEASE_AT: Partial<Record<Gesture, number>> = { joy: 1.5, halt: 2.55, greet: 2.1, guide: 2.6, shyHand: 3.45 }
// 大きな姿勢替え: 肩の差 0.3rad 以上か手の形が変わる（R7）。
const BIG_SHOULDER_DEG = (0.3 * 180) / Math.PI
// R12: 待機の腕（v11r と同じラジアンの値）を次世代の角度（度）へ写す。肘の倍率は 3c の描画で決めた（tidy の肘 1.05 → 90°）。
type IdleArmValue = { up?: number; fo?: number; ha?: number }
const clamp = (v: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, v))
const IDLE_ELBOW_DEG_PER_RAD = 90 / 1.05
export function idleArmTarget(v: IdleArmValue | undefined): ArmTarget {
  return {
    a: clamp(((v?.up ?? 0) * 180) / Math.PI, -30, 120),
    b: clamp((v?.fo ?? 0) * IDLE_ELBOW_DEG_PER_RAD, 0, 140),
    hand: clamp(((v?.ha ?? 0) * 180) / Math.PI, -60, 60),
    form: 0,
  }
}
const isBig = (x: ArmTarget, y: ArmTarget) => Math.abs(x.a - y.a) >= BIG_SHOULDER_DEG || x.form !== y.form
const sameArm = (x: ArmTarget, y: ArmTarget) => x.a === y.a && x.b === y.b && x.hand === y.hand && x.form === y.form
const ARM_PARAMS: Record<Side, { a: string; b: string; hand: string; form: string; mesh: RegExp }> = {
  right: {
    a: 'ParamArmRA',
    b: 'ParamArmRB',
    hand: 'ParamHandR',
    form: 'ParamHandRForm',
    mesh: /^ArtMeshHandwearR\d*$/,
  },
  left: { a: 'ParamArmLA', b: 'ParamArmLB', hand: 'ParamHandL', form: 'ParamHandLForm', mesh: /^ArtMeshHandwearL\d*$/ },
}
// R5: p2l の behaviors の印（p2l.js と同じ値）。
const BLINK = 1,
  BREATH = 2,
  LOOK = 4,
  LIP_SYNC = 8

// 0.2 秒で 98% 寄る（R4）。なでの閉眼は 0.15 秒で 98%（R9、K9）。小さな腕の動き・連続方式は 0.25 秒で 98%（R7）。
const FACE_RATE = -Math.log(0.02) / 0.2
const PET_EYE_RATE = -Math.log(0.02) / 0.15
const ARM_RATE = -Math.log(0.02) / 0.25
const POSE_RATE = 7

type Runtime = { p2l_mesh_opacity(rig: number, mesh: number): number }
type Internal = Player & {
  update(dt: number): void
  rt?: Runtime
  rig?: number
  textures?: unknown[]
  meshIds?: string[]
  behaviors?(flags: number): void
}

export type ParamsStageOptions = {
  /** 'k7'（既定）: 大きな姿勢替えは腕の層の入替。'continuous': 補間で連続して動かす（?arms=continuous、比較環境の別の切替）。 */
  arms?: 'k7' | 'continuous'
}

export function createParamsStage(
  player: Player,
  options: ParamsStageOptions = {},
): ActingStage & { report(): Record<string, unknown> } {
  const p = player as Internal
  const continuous = options.arms === 'continuous'
  // R3: v11r 専用の補修は掛けない。縮小のちらつき防止（mipmap）だけ掛ける。
  let mipmaps: number | string = 'skipped'
  if (p.rt && typeof p.rig === 'number' && Array.isArray(p.textures) && p.gl) {
    try {
      const mp = p as unknown as Parameters<typeof installMipmaps>[0] & { rt: Parameters<typeof textureSizes>[0] }
      mipmaps = installMipmaps(mp, textureSizes(mp.rt, p.rig, mp.textures.length))
    } catch (e) {
      mipmaps = e instanceof Error ? e.message : String(e)
    }
  }
  let emotion: Emotion = 'neutral'
  const current: Record<FaceParam, number> = { ...EMOTION_PARAMS.neutral }
  let vowel = 0,
    petEyes = false,
    eyeClosed = 0,
    lastShut = 0
  let idlePose: Partial<Record<PoseKey, number>> = {}
  let petOffset = { headX: 0, headY: 0, headZ: 0 }
  const pose: Record<PoseKey, number> = { headX: 0, headY: 0, headZ: 0, bodyX: 0, bodyZ: 0, lean: 0, eyeX: 0, eyeY: 0 }

  // R7・R8: 腕。左右別の入替（arm-swap.ts、Lean モデル contract/arm-swap-model）。
  const swap: Record<Side, ArmSwap<ArmTarget>> = { right: armIdle(REST), left: armIdle(REST) }
  const shownValues: Record<Side, ArmTarget> = { right: { ...REST }, left: { ...REST } }
  let gesture: { g: Gesture; t: number; tag?: string; spoke: boolean; released: boolean } | null = null
  // R12: 待機の腕。優先は 身振り ＞ 大きな姿勢 ＞ 小さな揺れ ＞ 休み。
  let idleSway: Record<Side, ArmTarget> | null = null
  let idleSet: Record<Side, ArmTarget> | null = null
  const idleArmFor = (side: Side): ArmTarget => idleSet?.[side] ?? idleSway?.[side] ?? REST
  const toTargets = (v: { right?: IdleArmValue; left?: IdleArmValue } | null): Record<Side, ArmTarget> | null =>
    v ? { right: idleArmTarget(v.right), left: idleArmTarget(v.left) } : null
  /** mode: 'auto' は大きさで決める、'swap' は必ず入替（continuous を除く）、'blend' は必ず補間。 */
  const wantArm = (side: Side, target: ArmTarget, mode: 'auto' | 'swap' | 'blend' = 'auto') => {
    const s = swap[side]
    if (sameArm(s.target, target)) return
    const big = mode === 'swap' ? true : mode === 'blend' ? false : isBig(s.target, target)
    if (continuous || !big) {
      // 小さな動き（または連続方式）は補間。入替の途中なら飛ばす先・描く姿勢を差し替えるだけ。
      swap[side] =
        s.phase === 'idle' ? armIdle(target) : s.phase === 'down' ? { ...s, target } : { ...s, shown: target, target }
      return
    }
    swap[side] = armRequest(s, target, sameArm)
  }
  const armsFor = (g: Gesture | null): Record<Side, ArmTarget> => ({
    right: (g && GESTURE_ARMS[g]?.right) || REST,
    left: (g && GESTURE_ARMS[g]?.left) || REST,
  })
  // 腕の層の不透明度を描画へ掛ける（腕でない層はそのまま）。
  const armSideOf = new Map<number, Side>()
  ;(p.meshIds ?? []).forEach((id, i) => {
    if (ARM_PARAMS.right.mesh.test(id)) armSideOf.set(i, 'right')
    else if (ARM_PARAMS.left.mesh.test(id)) armSideOf.set(i, 'left')
  })
  if (p.rt && armSideOf.size > 0) {
    const rt = p.rt
    p.rt = Object.create(rt, {
      p2l_mesh_opacity: {
        value: (rig: number, mesh: number) => {
          const side = armSideOf.get(mesh)
          const base = rt.p2l_mesh_opacity(rig, mesh)
          return side ? base * swap[side].opacity : base
        },
      },
    }) as Runtime
  }

  // R5: 笑い目の間・なでて目を閉じている間は自動まばたきを外す。lipSync は behaviors を全部入れ直すので外し直す。
  let lipOn = false,
    blinkOff: boolean | null = null
  const applyBehaviors = (force = false) => {
    const off = emotion === 'smileClosed' || petEyes
    if (!force && off === blinkOff) return
    blinkOff = off
    p.behaviors?.(BREATH | LOOK | (off ? 0 : BLINK) | (lipOn ? LIP_SYNC : 0))
  }
  const baseLipSync = typeof p.lipSync === 'function' ? p.lipSync.bind(p) : null
  if (baseLipSync)
    p.lipSync = (level: number) => {
      baseLipSync(level)
      lipOn = true
      if (blinkOff) applyBehaviors(true)
    }

  const baseUpdate = p.update.bind(p)
  p.update = (dt: number) => {
    applyBehaviors()
    const kf = 1 - Math.exp(-dt * FACE_RATE)
    const target = EMOTION_PARAMS[emotion]
    for (const id of FACE_PARAMS) {
      current[id] += (target[id] - current[id]) * kf
      p.setParameter(id, current[id])
    }
    p.setParameter('ParamMouthVowel', vowel)

    // 身振りの時刻表（体・頭は v11r のクリップの body を同じ時刻で使う）。
    let body: Partial<Record<PoseKey, number>> = {}
    if (gesture) {
      gesture.t += dt
      const g = gesture.g as Exclude<Gesture, 'none'>
      const clip = clips[g]
      body = sample(clip, Math.min(gesture.t, clip.duration)).body
      const rel = RELEASE_AT[g]
      if (gesture.g === 'greet' && !gesture.released) {
        // 手を振る: 0.55〜1.45 秒に手首 ±20 度（小さな動き＝補間）。
        const w = gesture.t >= 0.55 && gesture.t <= 1.45 ? 20 * Math.sin((2 * Math.PI * (gesture.t - 0.55)) / 0.6) : 0
        wantArm('right', { ...GREET, hand: Math.round(w * 100) / 100 })
      }
      if (rel != null && !gesture.released && gesture.t >= rel - 1e-9) {
        gesture.released = true
        wantArm('right', idleArmFor('right'), idleSet ? 'swap' : 'auto')
        wantArm('left', idleArmFor('left'), idleSet ? 'swap' : 'auto')
      }
      if (gesture.t >= clip.duration - 1e-9) gesture = null
    }
    const kp = 1 - Math.exp(-dt * POSE_RATE)
    for (const key of Object.keys(POSE_PARAMS) as PoseKey[]) {
      const head = key === 'headX' || key === 'headY' || key === 'headZ' ? petOffset[key] : 0
      const want = (idlePose[key] ?? 0) + head + (body[key] ?? 0)
      pose[key] += (want - pose[key]) * kp
      p.setParameter(POSE_PARAMS[key], pose[key])
    }

    // 腕: 入替を進め、不透明度 0 で姿勢を飛ばす。止まっている・上がり中の小さな動きは補間。
    const ka = 1 - Math.exp(-dt * ARM_RATE)
    for (const side of ['right', 'left'] as const) {
      const before = swap[side]
      const after = armTick(before, dt)
      swap[side] = after
      const v = shownValues[side]
      if (!continuous && after.opacity <= 1e-9 && after.shown !== before.shown) Object.assign(v, after.shown)
      else if (!continuous && after.phase === 'down') {
        // 薄くしている間は描いている姿勢のまま（途中の姿勢へ動かさない）。
      } else {
        for (const k of ['a', 'b', 'hand'] as const) {
          v[k] += (after.shown[k] - v[k]) * ka
          if (Math.abs(after.shown[k] - v[k]) < 1e-3) v[k] = after.shown[k]
        }
        v.form = after.shown.form
      }
      const ids = ARM_PARAMS[side]
      p.setParameter(ids.a, v.a)
      p.setParameter(ids.b, v.b)
      p.setParameter(ids.hand, v.hand)
      p.setParameter(ids.form, v.form)
    }

    eyeClosed += ((petEyes ? 1 : 0) - eyeClosed) * (1 - Math.exp(-dt * PET_EYE_RATE))
    // R4（例12）: リグの笑い目の弧は開き 0.17 以下でしか出ないので、smileClosed は笑いの量だけ目を閉じる。
    const shut = Math.max(eyeClosed, current.ParamEyeLSmile, current.ParamEyeRSmile)
    // なでていない・笑い目でない間は自動まばたき（p2l の behaviors）に任せる。閉じから開き終わるまでだけ値を置く。
    if (petEyes || emotion === 'smileClosed' || lastShut > 0.001) {
      p.setParameter('ParamEyeLOpen', 1 - shut)
      p.setParameter('ParamEyeROpen', 1 - shut)
    }
    lastShut = shut
    baseUpdate(dt)
  }
  const startGesture = (g: Gesture, tag?: string) => {
    if (g === 'none') return
    gesture = { g, t: 0, tag, spoke: false, released: false }
    const arms = armsFor(g)
    wantArm('right', arms.right)
    wantArm('left', arms.left)
  }
  return {
    setEmotion(e) {
      emotion = e
    },
    playGesture: startGesture,
    cancelGesture(tag) {
      if (!gesture || gesture.tag !== tag) return
      gesture = null
      wantArm('right', idleArmFor('right'), idleSet ? 'swap' : 'auto')
      wantArm('left', idleArmFor('left'), idleSet ? 'swap' : 'auto')
    },
    reset() {
      emotion = 'neutral'
      gesture = null
      wantArm('right', idleArmFor('right'), idleSet ? 'swap' : 'auto')
      wantArm('left', idleArmFor('left'), idleSet ? 'swap' : 'auto')
    },
    setViseme(v) {
      vowel = v ? vowelFor(v.open, v.width) : 0
      // R8: 照れの手は発話が始まったら拳を下げる姿勢へ入れ替える。
      if (v && gesture?.g === 'shyHand' && !gesture.spoke && !gesture.released) {
        gesture.spoke = true
        wantArm('right', SHY_SPEAK)
      }
    },
    setPetEyes(on) {
      petEyes = on
    },
    setIdlePose(v) {
      idlePose = { ...v }
    },
    setIdleArms(v) {
      idleSway = toTargets(v)
      // 身振り中・大きな姿勢の間は戻り先だけ変わる。揺れは大きさによらず補間。
      if (gesture || idleSet) return
      wantArm('right', idleArmFor('right'), 'blend')
      wantArm('left', idleArmFor('left'), 'blend')
    },
    setIdleArmSet(v) {
      const next = toTargets(v)
      const same =
        (next === null && idleSet === null) ||
        (next !== null && idleSet !== null && sameArm(next.right, idleSet.right) && sameArm(next.left, idleSet.left))
      if (same) return
      idleSet = next
      if (gesture) return
      // 大きな姿勢の出し入れは大きさによらず入替（BOXP-694 TD-01: 腕を動かして運ばない）。
      wantArm('right', idleArmFor('right'), 'swap')
      wantArm('left', idleArmFor('left'), 'swap')
    },
    setPetOffset(v) {
      petOffset = v
    },
    setSeat: () => false,
    report: () => ({
      acting: 'params',
      emotion,
      vowel,
      mipmaps,
      arms: continuous ? 'continuous' : 'k7',
      armOpacity: { right: swap.right.opacity, left: swap.left.opacity },
      gesture: gesture?.g ?? 'none',
      idleArms: idleSet ? 'set' : idleSway ? 'sway' : 'none',
      blink: blinkOff ? 'off' : 'on',
    }),
  }
}
