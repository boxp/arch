// BOXP-1122: knee1122.mjs frames の変更前・変更後のコマを、区間（立ち・座る・座っている前半・ぶらぶら・立つ・立ち）ごとにそろえて同じ番号の連番へ並べ直す。
// 座る・立つは「待ち」（座り具合が動き出す前。椅子が出るまでなど）と「動き」に分け、動き出しのコマをそろえる（待ちの長さは回によって違う）。
// 短いほうの区間は最後のコマを繰り返す。片方に無い区間は、その直前のコマを繰り返す。
// 実行: node knee1122-align.mjs <before の出力先> <after の出力先> <並べ直した出力先>
// その後、ffmpeg で左右に並べる（例: `ffmpeg -framerate 30 -i <out>/before/knee/%05d.png -framerate 30 -i <out>/after/knee/%05d.png -filter_complex hstack -c:v libx264 -pix_fmt yuv420p out.mp4`）。
import fs from 'node:fs'
import path from 'node:path'
const [A, B, OUT] = process.argv.slice(2)
// 前回の連番が残ると ffmpeg が古いコマまで動画に入れるので、空でない出力先は断る。
if (fs.existsSync(OUT) && fs.readdirSync(OUT).length) throw Error(`出力先が空でない: ${OUT}`)
const segments = (dir) => {
  const rows = JSON.parse(fs.readFileSync(path.join(dir, 'frames.json'), 'utf8')).rows, out = []
  let key = null
  for (const r of rows) {
    if (r.phase === 'skip') { key = null; continue }
    const k = r.phase === 'sit' ? (r.level > 0.001 ? 'sit:move' : 'sit:wait') : r.phase === 'stand' ? (r.level < 0.999 ? 'stand:move' : 'stand:wait') : r.phase
    if (k !== key) { out.push({ phase: k, frames: [] }); key = k }
    out.at(-1).frames.push(r.n)
  }
  return out
}
// 区間の並びを両方の和でそろえる（片方に無い区間は、直前のコマ 1 枚の区間にする）。
const fill = (x, y) => {
  const out = []
  let i = 0
  for (const seg of y) {
    if (x[i]?.phase === seg.phase) out.push(x[i++])
    else out.push({ phase: seg.phase, frames: [out.at(-1)?.frames.at(-1) ?? x[0].frames[0]] })
  }
  if (i !== x.length) throw Error(`区間がそろわない: ${x.map((s) => s.phase)} / ${y.map((s) => s.phase)}`)
  return out
}
let a = segments(A), b = segments(B)
const all = a.length >= b.length ? a : b
a = fill(a, all)
b = fill(b, all)
const log = []
let n = 0
a.forEach((sa, i) => {
  const sb = b[i], len = Math.max(sa.frames.length, sb.frames.length)
  log.push({ phase: sa.phase, from: n, before: sa.frames.length, after: sb.frames.length })
  for (let k = 0; k < len; k++, n++)
    for (const [src, seg, name] of [[A, sa, 'before'], [B, sb, 'after']])
      for (const crop of ['avatar', 'knee']) {
        const d = path.join(OUT, name, crop)
        fs.mkdirSync(d, { recursive: true })
        const f = String(seg.frames[Math.min(k, seg.frames.length - 1)]).padStart(5, '0') + '.png'
        fs.copyFileSync(path.join(src, crop, f), path.join(d, String(n).padStart(5, '0') + '.png'))
      }
})
fs.writeFileSync(path.join(OUT, 'align.json'), JSON.stringify({ frames: n, segments: log }, null, 1))
console.log(JSON.stringify({ frames: n, segments: log }))
