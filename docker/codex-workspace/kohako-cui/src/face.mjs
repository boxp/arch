// コハコの姿。家で公開済みのドット絵（72×72 点、8 bit RGBA の PNG）を、1 桁に上下 2 点の ▀▄ で描く。
// どの大きさ・色で出すかの決まりは vault Projects/is01/kohako-cui-spec.md「コハコの姿と応答状態」。
import { inflateSync } from 'node:zlib'

/** 1 行目に出す顔文字。IS01 の字体（CP932）にある文字だけ。 */
export const KAOMOJI = {
  idle: '(・ω・)', listening: '(・o・)', thinking: '(-ω-)', guiding: '(・▽・)', happy: '(^ω^)',
  alert: '(・ω・;)', failed: '(;ω;)', stopped: '(・-・)', offline: '(x_x)',
}

/** 端末の色数。24（24 ビット色）、256、0（絵を出さない）。 */
export function colorDepth(env) {
  if (/^(truecolor|24bit)$/.test(env.COLORTERM ?? '') || env.WT_SESSION) return 24
  return /256|fbterm|direct|kitty|alacritty|ghostty|^(tmux|screen)/.test(env.TERM ?? '') ? 256 : 0
}

export function decodePng(png) {
  const idat = []
  let size = 0
  for (let at = 8; at < png.length; ) {
    const view = Buffer.from(png.buffer, png.byteOffset + at)
    const length = view.readUInt32BE(0), type = view.toString('latin1', 4, 8), data = view.subarray(8, 8 + length)
    if (type === 'IHDR') {
      size = data.readUInt32BE(0)
      if (data.readUInt32BE(4) !== size || data[8] !== 8 || data[9] !== 6 || data[12] !== 0) throw new Error('face_format')
    } else if (type === 'IDAT') idat.push(data)
    at += 12 + length
  }
  const raw = inflateSync(Buffer.concat(idat)), row = size * 4, out = new Uint8Array(row * size)
  for (let y = 0; y < size; y++) {
    const filter = raw[y * (row + 1)]
    for (let x = 0; x < row; x++) {
      const a = x >= 4 ? out[y * row + x - 4] : 0, b = y ? out[(y - 1) * row + x] : 0, c = x >= 4 && y ? out[(y - 1) * row + x - 4] : 0
      const p = a + b - c, pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c)
      const guess = [0, a, b, (a + b) >> 1, pa <= pb && pa <= pc ? a : pb <= pc ? b : c][filter]
      out[y * row + x] = raw[y * (row + 1) + 1 + x] + guess
    }
  }
  return { size, rgba: out }
}

/** scale×scale 点を平均して縮める。透明な点は null。 */
function pixels({ size, rgba }, scale) {
  const n = size / scale, out = []
  for (let y = 0; y < n; y++)
    for (let x = 0; x < n; x++) {
      const sum = [0, 0, 0]
      let weight = 0
      for (let i = 0; i < scale * scale; i++) {
        const at = ((y * scale + Math.floor(i / scale)) * size + x * scale + (i % scale)) * 4, alpha = rgba[at + 3]
        weight += alpha
        for (let k = 0; k < 3; k++) sum[k] += rgba[at + k] * alpha
      }
      out.push(weight < 128 * scale * scale ? null : sum.map((v) => Math.round(v / weight)))
    }
  return { n, out }
}

const CUBE = [0, 95, 135, 175, 215, 255]
/** 256 色の番号（16〜255。0〜15 は端末ごとに配色が違うので使わない）。 */
export function nearest256([r, g, b]) {
  const step = (v) => CUBE.reduce((best, c, i) => (Math.abs(c - v) < Math.abs(CUBE[best] - v) ? i : best), 0)
  const far = (x, y, z) => (x - r) ** 2 + (y - g) ** 2 + (z - b) ** 2
  const [i, j, k] = [step(r), step(g), step(b)], gray = Math.max(0, Math.min(23, Math.round(((r + g + b) / 3 - 8) / 10))), level = 8 + gray * 10
  return far(level, level, level) < far(CUBE[i], CUBE[j], CUBE[k]) ? 232 + gray : 16 + 36 * i + 6 * j + k
}

/** 絵を行の列にする。どの行も size / scale 桁。 */
export function faceLines(image, { depth, scale }) {
  const { n, out } = pixels(image, scale)
  const code = (base, c) => (c === null ? `${base + 1}` : depth === 24 ? `${base};2;${c.join(';')}` : `${base};5;${nearest256(c)}`)
  const lines = []
  for (let y = 0; y < n; y += 2) {
    let line = '', style = ''
    for (let x = 0; x < n; x++) {
      const top = out[y * n + x], bottom = out[(y + 1) * n + x] ?? null
      const next = top === null && bottom === null ? '0' : top === null ? `49;${code(38, bottom)}` : `${code(38, top)};${code(48, bottom)}`
      if (next !== style) line += `\x1b[${next}m`
      style = next
      line += top !== null ? '▀' : bottom !== null ? '▄' : ' '
    }
    lines.push(`${line}\x1b[0m`)
  }
  return lines
}

/** 表情の名前 → PNG から、描いた行を返す関数を作る。同じ絵は作り直さない。 */
export function createFaces(pngs, depth) {
  const kept = new Map()
  return {
    depth,
    lines(name, scale) {
      const key = `${name}/${scale}`
      if (!kept.has(key)) kept.set(key, faceLines(decodePng(pngs[name]), { depth, scale }))
      return kept.get(key)
    },
  }
}
