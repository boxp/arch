// BOXP-1045: 票の欄とノートのプレビューで、vault の中の埋め込み画像（![[画像]]・![](attachments/…)）が本文の位置に出て、
// 出せない・対応外でも本文が読めることを実ブラウザで確かめる。BFF は page.route で完全にモックし、ノート・票・画像は合成だけ
// （画像はこのスクリプトがその場で作る PNG。vault に確認用画像を足さない）。実在の票・ノート・本番は使わない。
// 仕様: vault Projects/kohako-home/note-preview-spec.md「埋め込み画像（BOXP-1045）」。
// 使い方: (cd bff && npm run build) && (cd web && npm run build) のあと node embed1045.mjs <出力先（vault の外）>
import { chromium } from 'playwright'
import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'
import zlib from 'node:zlib'
import { fileURLToPath } from 'node:url'
import { parseKanbanBoard, parseKanbanTicket } from '../../bff/dist/kanban.js'

const here = path.dirname(fileURLToPath(import.meta.url))
const out = process.argv[2] || '/tmp/embed1045',
  dist = process.env.DIST || path.join(here, '../../web/dist'),
  port = Number(process.env.PORT || 8819)
fs.mkdirSync(out, { recursive: true })
const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json', '.png': 'image/png', '.svg': 'image/svg+xml', '.wasm': 'application/wasm' }
const server = http
  .createServer((req, res) => {
    const p = decodeURIComponent(new URL(req.url, 'http://localhost').pathname).replace(/^\/kohako\/?/, '') || 'home.html'
    fs.readFile(path.join(dist, path.normalize(p).replace(/^(\.\.[/\\])+/, '')), (err, data) => {
      if (err) {
        res.writeHead(404)
        return res.end()
      }
      res.writeHead(200, { 'content-type': types[path.extname(p)] || 'application/octet-stream' })
      res.end(data)
    })
  })
  .listen(port)

// 合成の PNG（単色・横縞）を作る。
const crcTable = Array.from({ length: 256 }, (_, n) => {
  let c = n
  for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1
  return c >>> 0
})
const crc = (buf) => {
  let c = 0xffffffff
  for (const b of buf) c = crcTable[(c ^ b) & 0xff] ^ (c >>> 8)
  return (c ^ 0xffffffff) >>> 0
}
const chunk = (type, data) => {
  const len = Buffer.alloc(4),
    sum = Buffer.alloc(4),
    td = Buffer.concat([Buffer.from(type), data])
  len.writeUInt32BE(data.length)
  sum.writeUInt32BE(crc(td))
  return Buffer.concat([len, td, sum])
}
function png(w, h, [r, g, b]) {
  const ihdr = Buffer.alloc(13)
  ihdr.writeUInt32BE(w, 0)
  ihdr.writeUInt32BE(h, 4)
  ihdr.set([8, 2, 0, 0, 0], 8)
  const raw = Buffer.alloc((w * 3 + 1) * h)
  for (let y = 0; y < h; y++) {
    const stripe = Math.floor(y / 20) % 2 ? 0.75 : 1
    for (let x = 0; x < w; x++) raw.set([r * stripe, g * stripe, b * stripe], y * (w * 3 + 1) + 1 + x * 3)
  }
  return Buffer.concat([Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]), chunk('IHDR', ihdr), chunk('IDAT', zlib.deflateSync(raw)), chunk('IEND', Buffer.alloc(0))])
}

const V = 'Projects/kohako-home/verify/'
const NOTE = `${V}embed-1045.md`
// 「在る」画像（合成）。ほかのパスは 404。
const images = {
  [`${V}attachments/合成図.png`]: png(1200, 600, [180, 140, 220]),
  [`${V}attachments/合成 写真.png`]: png(640, 480, [240, 190, 200]),
  'attachments/合成の幅.png': png(800, 400, [150, 200, 170]),
  'Tickets/attachments/Pasted image 90002.png': png(1000, 700, [200, 200, 140]),
}
const noteText = [
  '# 合成の埋め込みノート',
  '',
  '名前だけの埋め込み（ノートのフォルダーの attachments/ にある）:',
  '',
  '![[合成図.png]]',
  '',
  '標準の画像記法（空白を %20 で書く）: ![合成の写真](attachments/合成%20写真.png) の後ろの文。',
  '',
  '幅つき: ![[attachments/合成の幅.png|120]]',
  '',
  '参照切れ: ![[消えた図.png]] の後ろの文も読める。',
  '',
  '対応外: ![[合成の図.svg]]　外部: ![外の猫](https://example.com/cat.png)　ノートの埋め込み: ![[合成の別ノート]]',
  '',
  'vault の外: ![](../../../../outside.png)',
  '',
  '最後の段落。',
  '',
].join('\n')
const note = { path: NOTE, title: 'embed-1045', text: noteText, version: 'v1' }
const boardText = ['## Ready', '', '- [ ] [[Tickets/BOXP-90002|BOXP-90002: 合成の画像つき票]] #ticket priority::medium assignee::claude-opus', ''].join('\n')
const ticketText = `---\nid: BOXP-90002\nstatus: ready\npriority: medium\nassignee: claude-opus\nrepo: boxp/arch\n---\n\n# BOXP-90002: 合成の画像つき票\n\n## Summary\n\n合成の票。貼り付けた画像:\n\n![[Pasted image 90002.png]]\n\n画像の後の文。\n\n## Notes\n\n- 参照切れ ![](attachments/no-such.png) の行\n- 外部 ![外](https://example.com/x.png) の行\n- 最後の行\n`

const browser = await chromium.launch({ ...(process.env.CHROME ? { executablePath: process.env.CHROME } : {}), args: ['--no-sandbox'] })
const results = {},
  failures = [],
  external = [],
  imageRequests = []
const base = `http://localhost:${port}/kohako/home.html?acting=0&face=static&daypart=day`
async function newPage(viewport, mobile) {
  const ctx = await browser.newContext({ viewport, isMobile: mobile, hasTouch: mobile, serviceWorkers: 'block' }),
    page = await ctx.newPage()
  page.on('request', (req) => {
    const u = new URL(req.url())
    if (u.hostname !== 'localhost') external.push(req.url())
  })
  await page.route(/^https?:\/\/(?!localhost)/, (route) => route.abort())
  await page.route('**/kohako/api/v1/**', async (route) => {
    const req = route.request(),
      u = new URL(req.url()),
      p = u.pathname.split('/v1/')[1],
      json = (status, data) => route.fulfill({ status, contentType: 'application/json', headers: { 'cache-control': 'private, no-store' }, body: JSON.stringify(data) })
    if (p === 'me') return json(200, { authenticated: true })
    if (p === 'conversation') return json(200, { enabled: true, stt: false })
    if (p === 'status') return json(200, { schema: 'kohako-home-status/v1', quota: { state: 'ok', pools: [] }, tasks: { state: 'ok', inProgress: { total: 0, complete: true, byAgent: [], conflicts: [] } } })
    if (p === 'notifications') return json(200, { items: [], unread: 0 })
    if (p === 'board')
      return json(200, { state: 'ok', fetchedAt: new Date().toISOString(), board: parseKanbanBoard(boardText), writable: false })
    if (p === 'board/tickets/BOXP-90002') return json(200, { state: 'ok', fetchedAt: new Date().toISOString(), ticket: parseKanbanTicket('BOXP-90002', ticketText) })
    if (p === 'notes/status') return json(200, { enabled: true })
    if (p === 'notes') return json(200, { schema: 'kohako-note/v1', state: 'ok', fetchedAt: new Date().toISOString(), note })
    // BOXP-1441: vault に無い画像は素材置き場も探す。
    if (p === 'notes/media') return json(404, { error: 'not_found' })
    if (p === 'vault-image') {
      const want = u.searchParams.get('path')
      imageRequests.push(want)
      const data = images[want]
      return data ? route.fulfill({ status: 200, contentType: 'image/png', headers: { 'cache-control': 'private, no-store' }, body: data }) : json(404, { error: 'image_unavailable' })
    }
    return json(200, {})
  })
  return { ctx, page }
}
const imgs = (page, root) =>
  page.$$eval(`${root} .vault-image`, (ws) =>
    ws.map((w) => {
      const i = w.querySelector('img'),
        r = i.getBoundingClientRect()
      return { src: decodeURIComponent(new URL(i.src).searchParams.get('path') ?? ''), loaded: i.complete && i.naturalWidth > 0, hidden: i.hidden, w: Math.round(r.width), msg: w.querySelector('span')?.textContent ?? null }
    }),
  )
const settle = (page, root, n) =>
  page.waitForFunction(
    ([root, n]) => {
      const ws = [...document.querySelectorAll(`${root} .vault-image`)]
      return ws.length === n && ws.every((w) => (w.querySelector('img').complete && w.querySelector('img').naturalWidth > 0) || w.querySelector('span'))
    },
    [root, n],
    { timeout: 15000 },
  )

for (const [device, viewport, mobile] of [
  ['pc', { width: 1440, height: 900 }, false],
  ['phone', { width: 390, height: 844 }, true],
  ['phone320', { width: 320, height: 640 }, true],
]) {
  const checks = (results[device] = {})
  const check = (name, ok, detail) => {
    checks[name] = ok ? 'PASS' : `FAIL ${JSON.stringify(detail ?? '')}`
    if (!ok) failures.push(`${device}: ${name}`)
  }
  const { ctx, page } = await newPage(viewport, mobile)
  try {
    imageRequests.length = 0
    // ノートのプレビュー
    await page.goto(`${base}#note/${encodeURIComponent(NOTE)}`)
    await page.waitForFunction(() => !document.querySelector('#note-preview').hidden && document.querySelector('#note-preview-body').textContent.includes('最後の段落'), null, { timeout: 30000 })
    await settle(page, '#note-preview-body', 4)
    let list = await imgs(page, '#note-preview-body')
    const width = await page.$eval('#note-preview-body', (b) => b.clientWidth)
    check('np-name-only-embed-from-attachments', list[0].loaded && list[0].src === `${V}attachments/合成図.png` && list[0].w <= width, list[0])
    check('np-name-only-tried-in-order', JSON.stringify(imageRequests.filter((p) => p.endsWith("合成図.png"))) === JSON.stringify([`${V}合成図.png`, `${V}attachments/合成図.png`]), imageRequests)
    check('np-markdown-image-percent', list[1].loaded && list[1].src === `${V}attachments/合成 写真.png`, list[1])
    check('np-width-120', list[2].loaded && list[2].w === 120 && list[2].src === 'attachments/合成の幅.png', list[2])
    check('np-missing-shows-reason', list[3].hidden && list[3].msg === '表示できません（消えた図.png）: 素材が見つかりません。vault にも家の素材置き場にもありません。', list[3])
    check('np-missing-tried-4', imageRequests.filter((p) => p.endsWith('消えた図.png')).length === 4, imageRequests)
    const text = await page.$eval('#note-preview-body', (b) => b.textContent)
    check('np-text-continues', ['の後ろの文。', 'の後ろの文も読める。', '最後の段落。'].every((s) => text.includes(s)), text)
    check('np-unsupported-text', text.includes('添付: 合成の図.svg（家では表示できない形式）'))
    check('np-external-is-link-not-fetched', (await page.$$eval('#note-preview-body a[href="https://example.com/cat.png"]', (as) => as.map((a) => a.textContent))).join() === '画像: 外の猫' && !external.length, external)
    check('np-note-embed-is-link', (await page.$$eval('#note-preview-body a.home-link.home-note', (as) => as.map((a) => a.textContent))).includes('合成の別ノート') && !text.includes('!合成の別ノート'))
    check('np-outside-vault-not-fetched', !imageRequests.some((p) => p.includes('outside')) && text.includes('画像: '), imageRequests)
    check('np-no-page-overflow', await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth))
    await page.$eval('#note-preview-body .vault-image', (e) => e.scrollIntoView())
    await page.waitForTimeout(300)
    await page.screenshot({ path: path.join(out, `${device}-note.png`) })
    await page.$eval('#note-preview-body', (b) => (b.scrollTop = b.scrollHeight))
    await page.waitForTimeout(300)
    await page.screenshot({ path: path.join(out, `${device}-note-end.png`) })
    // 票の欄
    imageRequests.length = 0
    await page.goto(`${base}#board/BOXP-90002`)
    await page.waitForFunction(() => document.querySelector('#board-ticket-body')?.textContent.includes('最後の行'), null, { timeout: 30000 })
    await settle(page, '#board-ticket-body', 2)
    list = await imgs(page, '#board-ticket-body')
    const tw = await page.$eval('#board-ticket-body', (b) => b.clientWidth)
    check('ticket-pasted-image', list[0].loaded && list[0].src === 'Tickets/attachments/Pasted image 90002.png' && list[0].w <= tw, list[0])
    check('ticket-tried-in-order', JSON.stringify(imageRequests.filter((p) => p.includes('90002'))) === JSON.stringify(['Tickets/Pasted image 90002.png', 'Tickets/attachments/Pasted image 90002.png']), imageRequests)
    check('ticket-missing-reason', list[1].hidden && list[1].msg?.startsWith('画像を表示できません（no-such.png）'), list[1])
    const ttext = await page.$eval('#board-ticket-body', (b) => b.textContent)
    check('ticket-text-continues', ['画像の後の文。', 'の行', '最後の行'].every((s) => ttext.includes(s)), ttext)
    check('ticket-external-not-fetched', !external.length, external)
    check('ticket-no-page-overflow', await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth))
    await page.$eval('#board-ticket-body .vault-image', (e) => e.scrollIntoView())
    await page.waitForTimeout(300)
    await page.screenshot({ path: path.join(out, `${device}-ticket.png`) })
  } catch (e) {
    check('no-exception', false, String(e))
    await page.screenshot({ path: path.join(out, `${device}-error.png`) }).catch(() => {})
  } finally {
    await ctx.close()
  }
}
await browser.close()
server.close()
fs.writeFileSync(path.join(out, 'result.json'), JSON.stringify({ results, failures, external }, null, 2))
console.log(JSON.stringify({ results, failures }, null, 2))
process.exit(failures.length ? 1 : 0)
