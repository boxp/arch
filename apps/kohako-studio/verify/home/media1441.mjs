// BOXP-1441: ノートのプレビューで <figure> の画像・動画・音声と Mermaid が見え、出せない物は理由が出て、外部通信がなく、
// コメントの対象の数が変わらないことを実ブラウザで確かめる。BFF は page.route でモックし、素材だけ BFF の読み取り部品を通す。
// 仕様: vault Projects/kohako-home/note-preview-spec.md「図・動画・音声と vault 外の素材（BOXP-1441）」。使い方: docs/media1441.md
import { chromium } from 'playwright'
import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { createMediaReader, syntheticMedia } from '../../bff/dist/media.js'

const here = path.dirname(fileURLToPath(import.meta.url))
const out = process.argv[2] || '/tmp/media1441',
  dist = process.env.DIST || path.join(here, '../../web/dist'),
  port = Number(process.env.PORT || 8841)
fs.mkdirSync(out, { recursive: true })
const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json', '.png': 'image/png', '.svg': 'image/svg+xml', '.wasm': 'application/wasm' }
const server = http
  .createServer((req, res) => {
    const p = decodeURIComponent(new URL(req.url, 'http://localhost').pathname).replace(/^\/kohako\/?/, '') || 'home.html'
    fs.readFile(path.join(dist, path.normalize(p).replace(/^(\.\.[/\\])+/, '')), (err, data) => {
      if (err) return res.writeHead(404).end()
      res.writeHead(200, { 'content-type': types[path.extname(p)] || 'application/octet-stream' }).end(data)
    })
  })
  .listen(port)

// 既定は合成のノート。NOTE_FILE・NOTE_PATH・READER を渡すと、実際の原稿と読み取り口で同じ確認をする（画面は出力先だけに残る）。
const NOTE = process.env.NOTE_PATH || 'Projects/kohako-home/verify/media-1441.md'
const SYNTHETIC = `# 合成のノート

<figure>
  <img src="./media/sample.png" alt="合成の画像" />
  <figcaption>置き場にある画像の説明。</figcaption>
</figure>

\`\`\`mermaid
flowchart LR
  A["入口（家）"] --> B["読み取り口"] --> C["素材置き場"] --> D["画面"] --> E["とても長い名前の最後の部品です"] --> F["さらに続く部品"] --> G["終わり"]
  X@{ img: "https://example.com/x.png", label: "外部" } --> A
\`\`\`

<figure>
  <video controls muted src="./media/none.webm"></video>
  <figcaption>無い動画の説明。</figcaption>
</figure>

<figure><img src="https://example.com/a.png"></figure>

<figure><img src="./media/sample.png" onerror="alert(1)"></figure>

\`\`\`mermaid
flowchart LR
  A --> ・壊れた{
\`\`\`

最後の段落。
`
const text = process.env.NOTE_FILE ? fs.readFileSync(process.env.NOTE_FILE, 'utf8') : SYNTHETIC
const read = process.env.READER ? createMediaReader({ base: process.env.READER, fetch }) : async (p) => syntheticMedia(p)
const count = (re) => (text.match(re) ?? []).length
const expected = process.env.NOTE_FILE
  ? { figures: count(/^<figure>/gm), images: count(/<img /g), players: count(/<(video|audio) /g), diagrams: count(/^```mermaid/gm), notices: 0 }
  : { figures: 3, images: 1, players: 0, diagrams: 1, notices: 3 }

const browser = await chromium.launch({ ...(process.env.CHROME ? { executablePath: process.env.CHROME } : {}), args: ['--no-sandbox'] })
const results = {},
  failures = [],
  external = []
async function run([device, viewport, mobile]) {
  const checks = (results[device] = {})
  const check = (name, ok, detail) => {
    checks[name] = ok ? 'PASS' : `FAIL ${JSON.stringify(detail ?? '')}`
    if (!ok) failures.push(`${device}: ${name}`)
  }
  const ctx = await browser.newContext({ viewport, isMobile: mobile, hasTouch: mobile, serviceWorkers: 'block' }),
    page = await ctx.newPage(),
    errors = [],
    mediaUrls = []
  page.on('pageerror', (e) => errors.push(String(e)))
  page.on('dialog', (d) => (errors.push(`dialog ${d.message()}`), d.dismiss()))
  page.on('request', (req) => {
    if (/^https?:/.test(req.url()) && new URL(req.url()).hostname !== 'localhost') external.push(req.url())
  })
  await page.route(/^https?:\/\/(?!localhost)/, (route) => route.abort())
  await page.route('**/kohako/api/v1/**', async (route) => {
    const req = route.request(),
      p = new URL(req.url()).pathname.split('/v1/')[1],
      json = (status, data) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(data) })
    if (p === 'me') return json(200, { authenticated: true })
    if (p === 'conversation') return json(200, { enabled: true, stt: false })
    if (p === 'status') return json(200, { schema: 'kohako-home-status/v1', quota: { state: 'ok', pools: [] }, tasks: { state: 'ok', inProgress: { total: 0, complete: true, byAgent: [], conflicts: [] } } })
    if (p === 'notifications') return json(200, { items: [], unread: 0 })
    if (p === 'notes/status') return json(200, { enabled: true, files: 'owner' })
    if (p === 'notes') return json(200, { schema: 'kohako-note/v1', state: 'ok', fetchedAt: new Date().toISOString(), note: { path: NOTE, title: 'media-1441', text, version: 'a'.repeat(64) } })
    if (p === 'vault-image') return json(404, { error: 'not_found' })
    if (p === 'notes/media') {
      mediaUrls.push(req.url())
      const r = await read(req.postDataJSON().path)
      if (r.state === 'ok') return route.fulfill({ status: 200, contentType: r.mime, body: r.bytes })
      return json({ invalid: 400, not_found: 404, too_large: 413 }[r.state] ?? 503, { error: r.state })
    }
    return json(200, {})
  })
  await page.goto(`http://localhost:${port}/kohako/home.html?acting=0&face=static&daypart=day#note/${encodeURIComponent(NOTE)}`)
  await page.waitForSelector('#note-preview-body .np-md')
  // 端から端まで送って、近づいたら取りに行く物を全部出す。
  await page.evaluate(async () => {
    const b = document.querySelector('#note-preview-body')
    for (let y = 0; y < b.scrollHeight; y += b.clientHeight / 2) {
      b.scrollTop = y
      await new Promise((r) => setTimeout(r, 60))
    }
  })
  const state = () =>
    page.evaluate(() => {
      const b = document.querySelector('#note-preview-body'),
        all = (s) => Array.from(b.querySelectorAll(s))
      return {
        figures: all('figure').length,
        images: all('figure img').filter((i) => i.naturalWidth > 0 && i.offsetWidth > 0).length,
        players: all('video,audio').filter((v) => v.readyState >= 1 && !v.error && v.controls && v.paused && v.offsetWidth > 0).length,
        diagrams: all('.np-diagram.drawn>img').filter((i) => i.naturalWidth > 0 && i.offsetWidth > 0).length,
        notices: all('.np-media-error').length,
        noticeText: all('.np-media-error').map((e) => e.textContent),
        targets: all('.rv-target').length,
        blocks: all('.np-md > :is(p,pre,blockquote,h3,h4,h5,h6,.md-table,figure):not(.np-scroll-hint),.np-md li').length,
        overflow: all('.np-md > *').filter((e) => e.getBoundingClientRect().right > b.getBoundingClientRect().right + 1).length,
        scales: all('.np-diagram.drawn>img').map((i) => Math.round((100 * i.offsetWidth) / i.naturalWidth) / 100),
      }
    })
  let s
  for (let i = 0; i < 60; i++) {
    s = await state()
    if (Object.entries(expected).every(([k, v]) => s[k] === v)) break
    await page.waitForTimeout(250)
  }
  for (const [k, v] of Object.entries(expected)) check(`${k}=${v}`, s[k] === v, s)
  check('コメントの対象がまとまりの数と同じ', s.targets === s.blocks && s.targets > 0, s)
  check('横にはみ出さない', s.overflow === 0, s)
  check('素材のパスは URL に出ない', mediaUrls.every((u) => u.endsWith('/notes/media')), mediaUrls)
  if (!process.env.NOTE_FILE) check('理由', ['素材が見つかりません', '家では開けない場所か形式です', '図を描けませんでした'].every((t) => s.noticeText.some((n) => n.includes(t))), s.noticeText)
  const shots = await page.locator('#note-preview-body figure, #note-preview-body .np-diagram').all()
  for (const [i, el] of shots.entries()) {
    await el.scrollIntoViewIfNeeded()
    await page.waitForTimeout(120)
    await page.screenshot({ path: path.join(out, `${device}-${String(i).padStart(2, '0')}.png`) })
  }
  const large = page.getByRole('button', { name: '図を大きく' }).first()
  // 本文の幅に収まる図には出ない。
  const shrunk = s.scales.some((v) => v < 1)
  check('図を大きく の出る条件', ((await large.count()) > 0) === shrunk, s.scales)
  if (shrunk) await large.click()
  if (shrunk) check('図を大きく', await page.evaluate(() => { const i = document.querySelector('.np-diagram.large>img'); return i && i.offsetWidth === i.naturalWidth }))
  await page.screenshot({ path: path.join(out, `${device}-large.png`) })
  const source = page.getByRole('button', { name: '元の文を見る' }).first()
  await source.click()
  check('元の文を見る', await page.locator('.np-diagram.source>code').first().isVisible())
  if (expected.players) check('再生できる', await page.evaluate(async () => { const v = document.querySelector('#note-preview-body video'); await v.play(); await new Promise((r) => setTimeout(r, 700)); const t = v.currentTime; v.pause(); return t > 0 }))
  await page.click('#note-preview-close')
  check('閉じると残らない', (await page.locator('#note-preview-body *').count()) === 0)
  check('画面のエラーなし', errors.length === 0, errors)
  results[device].scales = s.scales
  await ctx.close()
}
await Promise.all([['pc', { width: 1440, height: 900 }, false], ['phone', { width: 390, height: 844 }, true]].map(run))
if (external.length) failures.push(`外部通信 ${external.join(' ')}`)
fs.writeFileSync(path.join(out, 'result.json'), JSON.stringify({ results, failures, external }, null, 2))
console.log(JSON.stringify({ results, failures }, null, 1))
await browser.close()
server.close()
process.exit(failures.length ? 1 : 0)
