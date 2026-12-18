/**
 * BOXP-1289: 画像は送る前に端末で縮小する（vault Projects/kohako-home/attachment-paste-spec.md の決まり 2）。
 * 180 KiB 以下かつ長辺 2,048px 以下ならそのまま。超えれば長辺 2,048px 以下の JPEG にし、画質を 0.85→0.55 と下げ、
 * まだ大きければ 3/4 ずつ縮めて 180 KiB 以下にする。30 枚でも合計 5.27 MiB 以下で、Hermes へ一度に渡せる。
 * 縮小できなければ送らずに理由を出す（無言にしない）。
 */
/** BFF の IMAGE_SEND_MAX と同じ。 */
export const IMAGE_SEND_MAX = 180 * 1024
export const IMAGE_MAX_EDGE = 2048
/** これより小さくはしない（読めない絵を送らない）。 */
export const IMAGE_MIN_EDGE = 320
export const JPEG_QUALITIES = [0.85, 0.75, 0.65, 0.55] as const

export type Step = { width: number; height: number; quality: number }

/** 長辺を maxEdge 以下へ縦横比を保って縮めた大きさ（拡大はしない）。 */
export function fitWithin(width: number, height: number, maxEdge: number): { width: number; height: number } {
  const long = Math.max(width, height)
  if (long <= maxEdge) return { width, height }
  const k = maxEdge / long
  return { width: Math.max(1, Math.round(width * k)), height: Math.max(1, Math.round(height * k)) }
}

/** そのまま送ってよいか（大きさも寸法も上限内）。 */
export const fitsAsIs = (size: number, width: number, height: number) =>
  size <= IMAGE_SEND_MAX && Math.max(width, height) <= IMAGE_MAX_EDGE

/** 試す順番: 長辺 2,048px で画質を下げ、それでも大きければ 3/4 ずつ縮める（長辺 320px まで）。 */
export function reductionSteps(width: number, height: number): Step[] {
  const steps: Step[] = []
  let edge = Math.min(IMAGE_MAX_EDGE, Math.max(width, height))
  for (;;) {
    const size = fitWithin(width, height, edge)
    for (const quality of JPEG_QUALITIES) steps.push({ ...size, quality })
    if (edge <= IMAGE_MIN_EDGE) break
    edge = Math.max(IMAGE_MIN_EDGE, Math.floor(edge * 0.75))
  }
  return steps
}

export type Decoded = { width: number; height: number; close?: () => void }
export type ReduceDeps<D extends Decoded> = {
  decode: (file: Blob) => Promise<D>
  encode: (image: D, step: Step) => Promise<Blob>
}
export class ImageReduceError extends Error {}

/**
 * 送る画像を決める。`reduced` は縮小した（JPEG に作り直した）か。
 * 小さな画像は開けなくてもそのまま送る（BFF が形式を確かめる）。大きな画像を開けない・縮められない時は ImageReduceError。
 */
export async function reduceImage<D extends Decoded>(
  file: Blob,
  deps: ReduceDeps<D>,
): Promise<{ blob: Blob; reduced: boolean }> {
  let image: D
  try {
    image = await deps.decode(file)
  } catch {
    if (file.size <= IMAGE_SEND_MAX) return { blob: file, reduced: false }
    throw new ImageReduceError('decode')
  }
  try {
    if (fitsAsIs(file.size, image.width, image.height)) return { blob: file, reduced: false }
    for (const step of reductionSteps(image.width, image.height)) {
      const blob = await deps.encode(image, step)
      if (blob.size > 0 && blob.size <= IMAGE_SEND_MAX) return { blob, reduced: true }
    }
    throw new ImageReduceError('too_large')
  } finally {
    image.close?.()
  }
}

/** 縮小できなかった時の案内。 */
export const imageReduceProblem = (name: string) =>
  `「${name}」をこの端末で縮小できませんでした。PNG/JPEG で保存し直すか、スクリーンショットを撮り直して添付してください。`

type Bitmap = Decoded & { source: CanvasImageSource }

/** ブラウザでの開き方・描き方（createImageBitmap と canvas。透明部分は白で埋める）。 */
export const browserReduceDeps: ReduceDeps<Bitmap> = {
  async decode(file) {
    if (typeof createImageBitmap === 'function') {
      try {
        const bitmap = await createImageBitmap(file)
        return { width: bitmap.width, height: bitmap.height, source: bitmap, close: () => bitmap.close() }
      } catch {
        /* Safari などで開けない形式は <img> で試す */
      }
    }
    const url = URL.createObjectURL(file)
    try {
      const img = new Image()
      img.decoding = 'async'
      img.src = url
      await img.decode()
      return { width: img.naturalWidth, height: img.naturalHeight, source: img }
    } finally {
      URL.revokeObjectURL(url)
    }
  },
  async encode(image, step) {
    const canvas = document.createElement('canvas')
    canvas.width = step.width
    canvas.height = step.height
    const ctx = canvas.getContext('2d')
    if (!ctx) throw new ImageReduceError('canvas')
    ctx.fillStyle = '#fff'
    ctx.fillRect(0, 0, step.width, step.height)
    ctx.drawImage(image.source, 0, 0, step.width, step.height)
    const blob = await new Promise<Blob | null>((resolve) => canvas.toBlob(resolve, 'image/jpeg', step.quality))
    canvas.width = canvas.height = 0
    if (!blob) throw new ImageReduceError('encode')
    return blob
  },
}
