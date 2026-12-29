// 期待値は vault Projects/is01/kohako-cui-spec.md「コハコの姿と応答状態」から。
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { deflateSync } from 'node:zlib'
import { colorDepth, createFaces, decodePng, faceLines, KAOMOJI, nearest256 } from '../../../docker/codex-workspace/kohako-cui/src/face.mjs'
import { sanitize, width } from '../../../docker/codex-workspace/kohako-cui/src/text.mjs'

const studio = new URL('../../../apps/kohako-studio/web/public/kohako/studio/', import.meta.url)
const png = (name) => readFileSync(new URL(`c48v6-${name}-color.png`, studio))
// biome-ignore lint/suspicious/noControlCharactersInRegex: 色の指定
const bare = (l) => l.replace(/\x1b\[[0-9;]*m/g, '')

/** 2×2 点の RGBA。1 行ごとにフィルタの種類を変えて、元の点に戻ることを見る。 */
function make(filter, rows) {
  const chunk = (type, data) => {
    const b = Buffer.alloc(12 + data.length)
    b.writeUInt32BE(data.length)
    b.write(type, 4, 'latin1')
    data.copy(b, 8)
    return b
  }
  const head = Buffer.from([0, 0, 0, 2, 0, 0, 0, 2, 8, 6, 0, 0, 0])
  return Buffer.concat([Buffer.alloc(8), chunk('IHDR', head), chunk('IDAT', deflateSync(Buffer.from(rows.flatMap((r) => [filter, ...r])))), chunk('IEND', Buffer.alloc(0))])
}

test('PNG を読む: なし・左・上・平均・Paeth のどのフィルタでも同じ絵', () => {
  const want = [10, 20, 30, 255, 40, 60, 90, 255, 11, 22, 33, 255, 0, 5, 250, 0]
  const rows = {
    0: [[10, 20, 30, 255, 40, 60, 90, 255], [11, 22, 33, 255, 0, 5, 250, 0]],
    1: [[10, 20, 30, 255, 30, 40, 60, 0], [11, 22, 33, 255, 245, 239, 217, 1]],
    2: [[10, 20, 30, 255, 40, 60, 90, 255], [1, 2, 3, 0, 216, 201, 160, 1]],
    3: [[10, 20, 30, 255, 35, 50, 75, 128], [6, 12, 18, 128, 231, 220, 189, 1]],
    4: [[10, 20, 30, 255, 30, 40, 60, 0], [1, 2, 3, 0, 216, 201, 160, 1]],
  }
  for (const [filter, lines] of Object.entries(rows)) assert.deepEqual([...decodePng(make(Number(filter), lines)).rgba], want, `filter ${filter}`)
})

test('公開済みの 9 つの表情が、大 72 桁 × 36 行・小 36 桁 × 18 行で描ける', () => {
  for (const name of Object.keys(KAOMOJI))
    for (const depth of [24, 256])
      for (const [scale, cols, rows] of [[1, 72, 36], [2, 36, 18]]) {
        const lines = faceLines(decodePng(png(name)), { depth, scale })
        assert.equal(lines.length, rows)
        for (const l of lines) {
          assert.equal(width(bare(l)), cols)
          assert.match(bare(l), /^[▀▄ ]+$/)
          assert.ok(l.endsWith('\x1b[0m'))
          assert.equal(/;2;/.test(l) && depth === 256, false)
        }
      }
})

test('表情ごとに違う絵になる（小さくしても見分けがつく）', () => {
  const faces = createFaces(Object.fromEntries(Object.keys(KAOMOJI).map((n) => [n, png(n)])), 256)
  assert.equal(new Set(Object.keys(KAOMOJI).map((n) => faces.lines(n, 2).join())).size, 9)
})

test('256 色: 端末ごとに違う 0〜15 番は使わず、近い色を選ぶ', () => {
  assert.equal(nearest256([255, 0, 0]), 196)
  assert.equal(nearest256([0, 0, 0]), 16)
  assert.equal(nearest256([255, 255, 255]), 231)
  assert.equal(nearest256([128, 128, 128]), 244)
})

test('端末の色数: IS01（tmux）と一般の端末は 256、対応端末は 24 ビット、8 色なら絵を出さない', () => {
  assert.equal(colorDepth({ TERM: 'tmux-256color' }), 256)
  assert.equal(colorDepth({ TERM: 'fbterm' }), 256)
  assert.equal(colorDepth({ TERM: 'xterm-256color' }), 256)
  assert.equal(colorDepth({ TERM: 'xterm-256color', COLORTERM: 'truecolor' }), 24)
  assert.equal(colorDepth({ WT_SESSION: 'x' }), 24)
  assert.equal(colorDepth({ TERM: 'linux' }), 0)
  assert.equal(colorDepth({ TERM: 'vt100' }), 0)
})

test('顔文字は IS01 の字体にある文字だけ', () => {
  for (const k of Object.values(KAOMOJI)) assert.equal(sanitize(k), k)
})
