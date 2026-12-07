// BOXP-1122: 座る・立つ途中のひざ（二重のひざ・太ももの段差・すねの二重輪郭・ぶらぶら時のひざ当て）を、変更前後の build で同じ条件のコマにして比べる。BFF は完全にモック（token 不要）。
// 実行: Playwright 1.56.1 で `PW_WS=ws://host:port/ node knee1122.mjs <build の dist> <出力先> <mode> [label]`
//   frames : 時計を止めて 1/30 秒ずつ進め、立ち → 座る → 座っている（足のぶらぶら。途中の 7 秒は写さない）→ 自分から立つ を、全身と膝の拡大の PNG に書く（30fps で並べると通常速度）。
//            SLOW=4 で 1/(30×4) 秒ずつ（4 倍スロー）。HOLD（座り切ってから写す秒、既定 1.5）・SWING（ぶらぶらを写す秒、既定 4.5。0 で省いてすぐ立つ）。
//            STAND=urgent で、自分から立つ代わりに「動きを減らす」へ切り替えて急いで立たせる（S5 の 0.4 秒の戻り）。
//   mark   : 太ももの絵のひざの裏打ち（モデル y ≥ 1078）を真緑、ひざから下の絵を真っ赤に塗った絵へ差し替え、座る・ぶらぶら・立つの全コマで
//            ひざ当て（赤）の外に出た緑の画素を数える（緑が見える = 宙に浮いたひざの裏打ち）。SEATED（座っている間のコマ数、1/20 秒ずつ、既定 400）・STAND=urgent は frames と同じ。
//   measure: 座りの絵をすべて透明にし、座り具合 0.9 前後で立ち姿の脚の左右の中心を、モデルの行ごとに測る（すねの絵との横のずれを見る）。
// 画面は家の画面そのまま（API は模擬、未ログイン）。描く前にキャンバス以外（吹き出し・会話・通知・入力欄・時計）を見えなくし、アバターの範囲だけを切り抜く。
import { chromium } from 'playwright'
import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'
import { PNG } from 'pngjs'
const [SITE, OUT, MODE, LABEL = ''] = process.argv.slice(2)
const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.wasm': 'application/wasm', '.png': 'image/png', '.json': 'application/json', '.webmanifest': 'application/manifest+json' }
function serve(site) {
  const ROOT = fs.realpathSync(site)
  const inside = (url) => {
    try {
      const p = decodeURIComponent(new URL(url, 'http://x').pathname).replace(/^\/kohako\//, '/')
      if (p.includes('\0')) return null
      for (const base of [ROOT, path.join(ROOT, 'kohako')]) {
        const f = path.resolve(base, '.' + path.posix.normalize('/' + p))
        if (!fs.existsSync(f)) continue
        const real = fs.realpathSync(f)
        if (real.startsWith(ROOT + path.sep) && fs.statSync(real).isFile()) return real
      }
      return null
    } catch {
      return null
    }
  }
  const srv = http.createServer((q, r) => {
    const f = inside(q.url)
    if (!f) { r.writeHead(404); return r.end() }
    fs.readFile(f, (e, d) => {
      if (e) { r.writeHead(404); return r.end() }
      r.writeHead(200, { 'content-type': types[path.extname(f)] || 'application/octet-stream' })
      r.end(d)
    })
  }).listen(0, '127.0.0.1')
  return new Promise((res) => srv.on('listening', () => res({ srv, port: srv.address().port })))
}
const SEAT_DIR = (() => {
  for (const d of [path.join(SITE, 'kohako/kohako/live2d/seat'), path.join(SITE, 'kohako/live2d/seat')]) if (fs.existsSync(d)) return d
  throw Error('seat の絵が見つからない')
})()
const readPng = (f) => PNG.sync.read(fs.readFileSync(path.join(SEAT_DIR, f)))
/** 絵を描き換えた PNG（f(x, y, rgba) が返す色。null はそのまま）。 */
function paint(file, f) {
  const p = readPng(file)
  for (let y = 0; y < p.height; y++)
    for (let x = 0; x < p.width; x++) {
      const i = 4 * (y * p.width + x), c = f(x, y, p.data.subarray(i, i + 4))
      if (c) p.data.set(c, i)
    }
  return PNG.sync.write(p)
}
const { srv, port } = await serve(SITE)
const browser = await chromium.connect(process.env.PW_WS ?? 'ws://127.0.0.1:39722/')
fs.mkdirSync(OUT, { recursive: true })
const errors = []
const BG = process.env.BG ?? '#1d2233'

async function open({ replace = {}, dsf = 1, bg = BG } = {}) {
  const context = await browser.newContext({ viewport: { width: 1280, height: 800 }, deviceScaleFactor: dsf, reducedMotion: 'no-preference' }),
    page = await context.newPage()
  page.on('pageerror', (e) => errors.push(e.message))
  await context.route('**/kohako/api/v1/**', (r) => {
    const q = r.request(), p = new URL(q.url()).pathname.replace('/kohako/api/v1/', '')
    return r.fulfill({ json: p === 'me' ? { user: 'verify' } : p === 'conversation' && q.method() === 'GET' ? { enabled: true, stt: false } : {} })
  })
  for (const [file, body] of Object.entries(replace)) await context.route(`**/live2d/seat/${file}`, (r) => r.fulfill({ body, contentType: 'image/png' }))
  // 乱数は定数（変更前後で、座る時刻・ぶらぶらの振れ・まばたきをそろえる）。
  await context.addInitScript(() => { Math.random = () => 0.5 })
  // キャンバス以外は見えなくする（会話・通知・入力欄・時計を映さない）。
  await context.addInitScript((bg) => {
    addEventListener('DOMContentLoaded', () => {
      const s = document.createElement('style')
      s.textContent = `body *{visibility:hidden!important;animation:none!important;transition:none!important}#rig{visibility:visible!important}html,body{background:${bg}!important}body *{background:transparent!important;box-shadow:none!important;filter:none!important}`
      document.head.append(s)
    })
  }, bg)
  return { context, page, url: `http://127.0.0.1:${port}/kohako/home.html` }
}
async function paused({ page, url }) {
  await page.clock.install({ time: new Date('2026-11-12T12:00:00+09:00') })
  await page.goto(url)
  for (let i = 0; i < 600 && !(await page.evaluate(() => window.__kohakoHome?.report.loaded && window.__kohakoHome.state !== 'offline')); i++) await page.clock.runFor(100)
  for (let i = 0; i < 300 && (await page.evaluate(() => window.__kohakoHome.stage?.report().seat?.textures)) === 'loading'; i++) await new Promise((r) => setTimeout(r, 100))
  for (let i = 0; i < 300 && (await page.evaluate(() => window.__kohakoHome.stage?.report().parts?.textures)) === 'loading'; i++) await new Promise((r) => setTimeout(r, 100))
  await page.clock.pauseAt((await page.evaluate(() => Date.now())) + 3000)
  await page.clock.runFor(8000)
}
const state = (page) => page.evaluate(() => { const h = window.__kohakoHome; h.player.draw(); return { ...(h.report.seat ?? {}), stage: h.stage.report().seat } })
/** モデル座標の矩形 [x0, y0, x1, y1] を、ページの CSS px の矩形へ。 */
const clipOf = (page, box) => page.evaluate((box) => {
  const p = window.__kohakoHome.player, l = p.layout(), r = document.querySelector('#rig').getBoundingClientRect()
  return { x: Math.round(r.left + box[0] * l.scale + l.left), y: Math.round(r.top + box[1] * l.scale + l.top), width: Math.round((box[2] - box[0]) * l.scale), height: Math.round((box[3] - box[1]) * l.scale) }
}, box)
const layoutOf = (page) => page.evaluate(() => { const l = window.__kohakoHome.player.layout(), r = document.querySelector('#rig').getBoundingClientRect(); return { scale: l.scale, left: r.left + l.left, top: r.top + l.top } })
// 全身（上下の余白を少し）と、膝の拡大（太ももの中ほど〜足首）。モデル座標。
const AVATAR = [130, 120, 1013, 2040], KNEE = [380, 960, 766, 1640]

if (MODE === 'frames') {
  const SLOW = Number(process.env.SLOW ?? 1), o = await open({ dsf: 2 }), { page } = o
  await paused(o)
  const clips = { avatar: await clipOf(page, AVATAR), knee: await clipOf(page, KNEE) }
  const dir = { avatar: path.join(OUT, 'avatar'), knee: path.join(OUT, 'knee') }
  for (const d of Object.values(dir)) fs.mkdirSync(d, { recursive: true })
  const rows = []
  let n = 0
  const shot = async (phase) => {
    const s = await state(page)
    for (const k of ['avatar', 'knee']) await page.screenshot({ path: path.join(dir[k], `${String(n).padStart(5, '0')}.png`), clip: clips[k] })
    rows.push({ n, phase, level: s.level, chair: s.chair, swingL: s.stage?.swingLeft, swingR: s.stage?.swingRight })
    n++
  }
  const step = async (ms, phase, count) => { for (let i = 0; i < count; i++) { await page.clock.runFor(ms); await shot(phase) } }
  const slow = 1000 / 30 / SLOW
  await step(1000 / 30, 'standing', SLOW > 1 ? 6 : 15)
  await page.evaluate(() => window.__kohakoHome.playSeat('sit'))
  // 椅子が出るのを待つ間（座り具合 0）は通常の速さ、座り具合が動いている間だけ slow。
  for (let i = 0, lv = 0; i < 3000; i++) { await page.clock.runFor(lv > 0.001 ? slow : 1000 / 30); await shot('sit'); const s = await state(page); lv = s.level; if (s.phase === 'seated') break }
  // 座り切った後: 1.5 秒写し、足のぶらぶらが始まるまで SKIP ミリ秒（既定 7 秒）を写さずに進め、ぶらぶらを 4.5 秒写す（乱数を定数にしているので変更前後で同じ時刻に振れる）。
  const HOLD = Number(process.env.HOLD ?? 1.5), SWING = Number(process.env.SWING ?? 4.5)
  await step(slow, 'seated', Math.round(30 * HOLD * SLOW))
  if (SWING > 0) {
    for (let t = 0; t < Number(process.env.SKIP ?? 7000); t += 50) await page.clock.runFor(50)
    rows.push({ n, phase: 'skip', ms: Number(process.env.SKIP ?? 7000) })
    await step(slow, 'seated', Math.round(30 * SWING * SLOW))
  }
  if (process.env.STAND === 'urgent') await page.emulateMedia({ reducedMotion: 'reduce' })
  else await page.evaluate(() => window.__kohakoHome.playSeat('stand'))
  for (let i = 0, lv = 1; i < 3000; i++) { await page.clock.runFor(lv < 0.999 ? slow : 1000 / 30); await shot('stand'); const s = await state(page); lv = s.level; if (s.phase === 'standing') break }
  await step(slow, 'standing', SLOW > 1 ? 10 : 15)
  fs.writeFileSync(path.join(OUT, 'frames.json'), JSON.stringify({ label: LABEL, slow: SLOW, stand: process.env.STAND ?? 'self', clips, rows, errors }, null, 1))
  console.log(LABEL, 'frames', n, 'errors', errors.length)
}

if (MODE === 'mark') {
  // 太ももの絵のひざの裏打ち（モデル y ≥ 1078 = 絵の y ≥ 258）の不透明な画素を真緑、ひざから下の絵を真っ赤に。
  const shins = [[readPng('seat-shin-left.png'), 421, 1078], [readPng('seat-shin-right.png'), 577, 1078]]
  const behindShin = (mx, my) => shins.some(([p, bx, by]) => { const x = mx - bx, y = my - by; return x >= 0 && y >= 0 && x < p.width && y < p.height && p.data[4 * (y * p.width + x) + 3] >= 250 })
  const replace = {
    // 裏打ち = 太ももの絵のうち、座り切った時にひざから下の絵（不透明）の後ろに隠れる画素。
    'seat-hips-thighs.png': paint('seat-hips-thighs.png', (x, y, c) => (c[3] > 0 && behindShin(243 + x, 820 + y) ? [0, 255, 0, c[3]] : null)),
    'seat-shin-left.png': paint('seat-shin-left.png', (x, y, c) => (c[3] > 0 ? [255, 0, 0, c[3]] : null)),
    'seat-shin-right.png': paint('seat-shin-right.png', (x, y, c) => (c[3] > 0 ? [255, 0, 0, c[3]] : null)),
  }
  const o = await open({ replace, bg: '#000000' }), { page } = o
  await paused(o)
  const clip = await clipOf(page, KNEE)
  const green = async () => {
    const p = PNG.sync.read(await page.screenshot({ clip }))
    let g = 0
    // 「緑が見える」: 緑が強く、赤・青が弱い（半透明の重なりも数える）。
    for (let i = 0; i < p.data.length; i += 4) if (p.data[i + 1] > 90 && p.data[i + 1] > p.data[i] * 2 + 30 && p.data[i + 1] > p.data[i + 2] * 2 + 30) g++
    return g
  }
  const rows = []
  const rec = async (phase) => { const s = await state(page); rows.push({ phase, level: +s.level.toFixed(3), swingL: s.stage?.swingLeft, swingR: s.stage?.swingRight, green: await green() }) }
  await page.evaluate(() => window.__kohakoHome.playSeat('sit'))
  for (let i = 0; i < 400; i++) { await page.clock.runFor(25); await rec('sit'); if ((await state(page)).phase === 'seated') break }
  for (let i = 0; i < Number(process.env.SEATED ?? 400); i++) { await page.clock.runFor(50); await rec('seated') }
  if (process.env.STAND === 'urgent') await page.emulateMedia({ reducedMotion: 'reduce' })
  else await page.evaluate(() => window.__kohakoHome.playSeat('stand'))
  for (let i = 0; i < 400; i++) { await page.clock.runFor(25); await rec('stand'); if ((await state(page)).phase === 'standing') break }
  const max = (ph) => Math.max(0, ...rows.filter((r) => r.phase === ph).map((r) => r.green))
  const summary = { label: LABEL, clipScale: clip, maxGreen: { sit: max('sit'), seated: max('seated'), stand: max('stand') }, framesWithGreen: rows.filter((r) => r.green > 0).length, frames: rows.length, errors }
  fs.writeFileSync(path.join(OUT, 'mark.json'), JSON.stringify({ ...summary, rows }, null, 1))
  console.log(JSON.stringify(summary))
}

if (MODE === 'measure') {
  // 座りの絵をすべて透明に（立ち姿の脚だけが見える）。背景は真緑。
  const clear = (f) => paint(f, () => [0, 0, 0, 0])
  const replace = Object.fromEntries(['seat-chair.png', 'seat-contact-shadow.png', 'seat-hips-thighs.png', 'seat-shin-left.png', 'seat-shin-right.png'].map((f) => [f, clear(f)]))
  const o = await open({ replace, bg: '#00ff00', dsf: 1 }), { page } = o
  await paused(o)
  const target = Number(process.env.LEVEL ?? 0)
  if (target > 0) {
    await page.evaluate(() => window.__kohakoHome.playSeat('sit'))
    for (let i = 0; i < 3000 && (await state(page)).level < target; i++) await page.clock.runFor(10)
  }
  const s = await state(page), l = await layoutOf(page)
  const shot = PNG.sync.read(await page.screenshot())
  const out = []
  for (let my = 1100; my <= 2000; my += 25) {
    const sy = Math.round(l.top + my * l.scale), cols = []
    for (let sx = 0; sx < shot.width; sx++) {
      const i = 4 * (sy * shot.width + sx), d = shot.data
      if (!(d[i] < 40 && d[i + 1] > 215 && d[i + 2] < 40)) cols.push((sx - l.left) / l.scale)
    }
    // 左右の脚（モデル x 573 で分ける）の中心
    const side = (f) => { const c = cols.filter(f); return c.length ? +((Math.min(...c) + Math.max(...c)) / 2).toFixed(1) : null }
    out.push({ y: my, left: side((x) => x > 380 && x < 573), right: side((x) => x >= 573 && x < 770) })
  }
  fs.writeFileSync(path.join(OUT, `measure-${target}.json`), JSON.stringify({ level: s.level, layout: l, rows: out }, null, 1))
  console.log(JSON.stringify({ level: s.level, rows: out }))
}
await browser.close()
srv.close()
