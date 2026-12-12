// BOXP-1179 段3: 次世代モデル（kohako-next-*、RigModel.acting === 'params'）の演技の舞台。
// v11r の層番号・座標・補修は使わず、モデルのパラメータだけを動かす。仕様は vault の nextgen-acting-spec.md
// （spec_feature kohako-nextgen-acting）。3a は R1〜R4・R6・R9・R10。腕（R7・R8）・まばたきの抑え（R5）・なでの層名（R11）は 3b。
import type { ActingStage, Emotion } from './acting'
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

// 0.2 秒で 98% 寄る（R4）。なでの閉眼は 0.15 秒で 98%（R9、K9）。
const FACE_RATE = -Math.log(0.02) / 0.2
const PET_EYE_RATE = -Math.log(0.02) / 0.15
const POSE_RATE = 7

type Internal = Player & {
  update(dt: number): void
  rt?: unknown
  rig?: number
  textures?: unknown[]
}

export function createParamsStage(player: Player): ActingStage & { report(): Record<string, unknown> } {
  const p = player as Internal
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
    eyeClosed = 0
  let idlePose: Partial<Record<PoseKey, number>> = {}
  let petOffset = { headX: 0, headY: 0, headZ: 0 }
  const pose: Record<PoseKey, number> = { headX: 0, headY: 0, headZ: 0, bodyX: 0, bodyZ: 0, lean: 0, eyeX: 0, eyeY: 0 }
  const baseUpdate = p.update.bind(p)
  p.update = (dt: number) => {
    const kf = 1 - Math.exp(-dt * FACE_RATE)
    const target = EMOTION_PARAMS[emotion]
    for (const id of FACE_PARAMS) {
      current[id] += (target[id] - current[id]) * kf
      p.setParameter(id, current[id])
    }
    p.setParameter('ParamMouthVowel', vowel)
    const kp = 1 - Math.exp(-dt * POSE_RATE)
    for (const key of Object.keys(POSE_PARAMS) as PoseKey[]) {
      const want = (idlePose[key] ?? 0) + (key === 'headX' || key === 'headY' || key === 'headZ' ? petOffset[key] : 0)
      pose[key] += (want - pose[key]) * kp
      p.setParameter(POSE_PARAMS[key], pose[key])
    }
    const wasClosed = eyeClosed
    eyeClosed += ((petEyes ? 1 : 0) - eyeClosed) * (1 - Math.exp(-dt * PET_EYE_RATE))
    // なでていない間は自動まばたき（p2l の behaviors）に任せる。閉じから開き終わるまでだけ値を置く。
    if (petEyes || wasClosed > 0.001) {
      p.setParameter('ParamEyeLOpen', 1 - eyeClosed)
      p.setParameter('ParamEyeROpen', 1 - eyeClosed)
    }
    baseUpdate(dt)
  }
  return {
    setEmotion(e) {
      emotion = e
    },
    playGesture() {},
    reset() {
      emotion = 'neutral'
    },
    setViseme(v) {
      vowel = v ? vowelFor(v.open, v.width) : 0
    },
    setPetEyes(on) {
      petEyes = on
    },
    setIdlePose(v) {
      idlePose = { ...v }
    },
    setPetOffset(v) {
      petOffset = v
    },
    setSeat: () => false,
    report: () => ({ acting: 'params', emotion, vowel, mipmaps, arms: 'pending' }),
  }
}
