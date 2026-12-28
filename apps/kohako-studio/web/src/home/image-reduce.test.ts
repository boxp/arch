import { describe, expect, it } from 'vitest'
import {
  fitWithin,
  IMAGE_MAX_EDGE,
  IMAGE_MIN_EDGE,
  IMAGE_SEND_MAX,
  ImageReduceError,
  reduceImage,
  reductionSteps,
  type Step,
} from './image-reduce'

/** BOXP-1289: 画像の縮小（vault Projects/kohako-home/attachment-paste-spec.md の決まり 2）。期待値は仕様の数値から。 */
const blob = (size: number) => new Blob([new Uint8Array(size)])
/** 面積と画質に比例した大きさの JPEG を返す偽の encoder（写真 4,000×3,000 を 0.85 で約 6 MB とみなす）。 */
const fake = (width: number, height: number, bytesPerPixel = 0.5, fail = false) => {
  const encoded: Step[] = []
  let closed = 0
  return {
    encoded,
    closed: () => closed,
    deps: {
      decode: async () => {
        if (fail) throw new Error('cannot decode')
        return { width, height, close: () => closed++ }
      },
      encode: async (_: unknown, step: Step) => {
        encoded.push(step)
        return blob(Math.round(step.width * step.height * bytesPerPixel * (step.quality / 0.85)))
      },
    },
  }
}

describe('image reduction before upload', () => {
  it('fits the long edge within 2,048px keeping the aspect ratio and never enlarges', () => {
    expect(fitWithin(4000, 3000, IMAGE_MAX_EDGE)).toEqual({ width: 2048, height: 1536 })
    expect(fitWithin(1080, 2400, IMAGE_MAX_EDGE)).toEqual({ width: 922, height: 2048 })
    expect(fitWithin(800, 600, IMAGE_MAX_EDGE)).toEqual({ width: 800, height: 600 })
  })

  it('tries 0.85→0.55 at 2,048px first, then shrinks by 3/4 down to 320px', () => {
    const steps = reductionSteps(4000, 3000)
    expect(steps.slice(0, 4)).toEqual(
      [0.85, 0.75, 0.65, 0.55].map((quality) => ({ width: 2048, height: 1536, quality })),
    )
    expect(steps[4]).toEqual({ width: 1536, height: 1152, quality: 0.85 })
    expect(Math.max(steps.at(-1)?.width ?? 0, steps.at(-1)?.height ?? 0)).toBe(IMAGE_MIN_EDGE)
  })

  it('sends a small image as it is', async () => {
    const f = fake(1200, 800)
    const file = blob(IMAGE_SEND_MAX)
    expect(await reduceImage(file, f.deps)).toEqual({ blob: file, reduced: false })
    expect(f.encoded).toEqual([])
    expect(f.closed()).toBe(1)
  })

  it('reduces a 30 MiB photo to 180 KiB or less', async () => {
    const f = fake(6000, 4500)
    const out = await reduceImage(blob(30 * 1024 * 1024), f.deps)
    expect(out.reduced).toBe(true)
    expect(out.blob.size).toBeLessThanOrEqual(IMAGE_SEND_MAX)
    expect(f.encoded.every((s) => Math.max(s.width, s.height) <= IMAGE_MAX_EDGE)).toBe(true)
    // 30 枚でも Hermes へ一度に渡す合計 5.5 MiB に収まる。
    expect(out.blob.size * 30).toBeLessThanOrEqual(5.5 * 1024 * 1024)
  })

  it('reduces a small file whose edge is over 2,048px', async () => {
    const f = fake(5000, 100, 0.01)
    const out = await reduceImage(blob(50 * 1024), f.deps)
    expect(out.reduced).toBe(true)
    expect(f.encoded[0]).toMatchObject({ width: 2048 })
  })

  it('fails loudly instead of sending a large image it cannot open or shrink', async () => {
    await expect(reduceImage(blob(IMAGE_SEND_MAX + 1), fake(0, 0, 1, true).deps)).rejects.toBeInstanceOf(
      ImageReduceError,
    )
    // 開けない小さな画像はそのまま（BFF が形式を確かめる）
    const small = blob(1000)
    expect(await reduceImage(small, fake(0, 0, 1, true).deps)).toEqual({ blob: small, reduced: false })
    // どこまで縮めても 180 KiB を超える（異常な encoder）
    const f = fake(4000, 3000, 100)
    await expect(reduceImage(blob(10 * 1024 * 1024), f.deps)).rejects.toBeInstanceOf(ImageReduceError)
    expect(f.closed()).toBe(1)
  })
})
