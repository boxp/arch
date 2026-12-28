// BOXP-1485: 資料（ノートのプレビュー）の 13 枚の画像（うち 8 枚が 5 MiB 超）が、本番と同じ nginx 設定 → 家の BFF → Hermes の plugin →
// ファイルの順で全部出ることを、PC・スマホ相当の実ブラウザで確かめる。画面の道は notes・vault-image だけ本物を通し、ほかはモック。
// 仕様: vault Projects/kohako-home/note-preview-spec.md「資料の画像は 1 枚 30 MiB まで」。使い方: docs/noteimage1485.md
// VAULT と NOTE_PATH を渡すと実際のノートで同じ確認をする。結果にパス・名前・本文は出さない（件数・大きさ・状態だけ）。
import { chromium } from 'playwright'
import { spawn } from 'node:child_process'
import { createHash, randomFillSync } from 'node:crypto'
import fs from 'node:fs'
import http from 'node:http'
import path from 'node:path'
import zlib from 'node:zlib'
import { fileURLToPath } from 'node:url'

const here = path.dirname(fileURLToPath(import.meta.url)),
  self = fileURLToPath(import.meta.url),
  HERMES = 18642,
  READER = 18091
if (process.argv[2] === 'bff') {
  const { createApp } = await import(`${here}/../../bff/dist/app.js`),
    { createHermes } = await import(`${here}/../../bff/dist/hermes.js`),
    { createNotes } = await import(`${here}/../../bff/dist/notes.js`),
    { createMediaReader } = await import(`${here}/../../bff/dist/media.js`)
  http
    .createServer(
      createApp({
        authenticate: async () => 'owner',
        hermes: createHermes({ url: `http://127.0.0.1:${HERMES}`, key: 'k', fetch }),
        notes: createNotes({ base: `http://127.0.0.1:${READER}`, fetch, now: Date.now }),
        media: createMediaReader({ base: `http://127.0.0.1:${READER}`, fetch }),
      }),
    )
    .listen(8787, '127.0.0.1')
} else await main()

function png(w, h, size) {
  const table = Array.from({ length: 256 }, (_, n) => {
    for (let k = 0; k < 8; k++) n = n & 1 ? 0xedb88320 ^ (n >>> 1) : n >>> 1
    return n >>> 0
  })
  const chunk = (type, data) => {
    const td = Buffer.concat([Buffer.from(type), data]),
      len = Buffer.alloc(4),
      sum = Buffer.alloc(4)
    let c = 0xffffffff
    for (const b of td) c = table[(c ^ b) & 0xff] ^ (c >>> 8)
    len.writeUInt32BE(data.length)
    sum.writeUInt32BE((c ^ 0xffffffff) >>> 0)
    return Buffer.concat([len, td, sum])
  }
  const ihdr = Buffer.alloc(13)
  ihdr.writeUInt32BE(w, 0)
  ihdr.writeUInt32BE(h, 4)
  ihdr.set([8, 2, 0, 0, 0], 8)
  const base = [Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]), chunk('IHDR', ihdr)],
    end = [chunk('IDAT', zlib.deflateSync(Buffer.alloc((w * 3 + 1) * h, 90))), chunk('IEND', Buffer.alloc(0))],
    // 補助チャンクで大きさをちょうど size にする（デコード結果には影響しない）。
    rest = size - [...base, ...end].reduce((n, b) => n + b.length, 0) - 12
  return Buffer.concat([...base, chunk('vpAd', randomFillSync(Buffer.alloc(rest))), ...end])
}
function synthetic() {
  const vault = fs.mkdtempSync('/tmp/vault1485-'),
    note = '合成/設定/n.md',
    sizes = [200_000, 190_000, 960_000, 1_850_000, 2_190_000, 5_242_881, 5_600_000, 5_800_000, 6_100_000, 6_400_000, 6_750_000, 12_000_000, 31_457_280]
  fs.mkdirSync(`${vault}/attachments`, { recursive: true })
  fs.mkdirSync(`${vault}/合成/設定/attachments`, { recursive: true })
  const body = sizes.map((size, i) => {
    const near = i % 3 === 0
    fs.writeFileSync(`${vault}/${near ? '合成/設定/' : ''}attachments/i${i}.png`, png(2000, 1500, size))
    return `## 絵 ${i}\n\n![](${near ? '' : '../../'}attachments/i${i}.png)\n\n説明の文。\n`
  })
  fs.writeFileSync(`${vault}/${note}`, `# 合成\n\n${body.join('\n')}`)
  return { vault, note }
}
async function main() {
  const out = process.argv[2] || '/tmp/noteimage1485'
  fs.mkdirSync(out, { recursive: true })
  const { vault, note } = process.env.VAULT ? { vault: process.env.VAULT, note: process.env.NOTE_PATH } : synthetic(),
    text = fs.readFileSync(`${vault}/${note}`, 'utf8'),
    expected = [...text.matchAll(/!\[[^\]]*\]\((?!https?:)([^)\s]+)\)/g)].map((m) => {
      const file = path.join(vault, path.dirname(note), decodeURIComponent(m[1]))
      return createHash('sha256').update(fs.readFileSync(file)).digest('hex')
    })
  const reader = http
    .createServer((req, res) => {
      const u = new URL(req.url, 'http://x')
      if (u.pathname === '/notes' && u.searchParams.get('path') === note)
        return res.writeHead(200, { 'content-type': 'application/octet-stream' }).end(text)
      res.writeHead(404).end()
    })
    .listen(READER, '127.0.0.1')
  const children = [
    spawn(process.env.PYTHON || 'python3', [`${here}/noteimage1485-hermes.py`, process.env.PLUGIN, String(HERMES)], {
      env: { ...process.env, OBSIDIAN_VAULT_PATH: vault },
      stdio: 'inherit',
    }),
    spawn(process.execPath, [self, 'bff'], { stdio: 'inherit' }),
  ]
  const rss = (key) =>
    children.map((c) => Math.round(Number(new RegExp(`${key}:\\s+(\\d+)`).exec(fs.readFileSync(`/proc/${c.pid}/status`, 'utf8'))[1]) / 1024))
  const api = `${process.env.HOME_URL || 'http://localhost:8080'}/kohako`,
    result = {}
  let failed = false
  const browser = await chromium.launch({ args: ['--no-sandbox'] })
  try {
    for (let i = 0; i < 50 && !(await fetch(`${api}/api/v1/vault-image?path=x.png&for=note`).then((r) => r.status === 404, () => false)); i++)
      await new Promise((r) => setTimeout(r, 200))
    result.rssMiBBefore = rss('VmRSS')
    for (const [device, viewport, mobile] of [
      ['pc', { width: 1440, height: 900 }, false],
      ['phone', { width: 390, height: 844 }, true],
    ]) {
      const ctx = await browser.newContext({ viewport, isMobile: mobile, hasTouch: mobile, deviceScaleFactor: mobile ? 3 : 1, serviceWorkers: 'block' }),
        page = await ctx.newPage(),
        got = [],
        decodeMs = []
      page.on('response', (r) => r.url().includes('/vault-image?') && got.push({ status: r.status(), bytes: Number(r.headers()['content-length']) }))
      await page.route(/\/kohako\/api\/v1\/(?!notes$|notes\/image|notes\/media|vault-image)/, (route) => {
        const p = new URL(route.request().url()).pathname.split('/v1/')[1]
        const data = { me: { authenticated: true }, conversation: { enabled: true, stt: false }, notifications: { items: [], unread: 0 }, 'notes/status': { enabled: true } }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data[p] ?? {}) })
      })
      await page.goto(`${api}/home.html?acting=0&face=static&daypart=day#note/${encodeURIComponent(note)}`)
      await page.waitForFunction((n) => document.querySelectorAll('#note-preview-body .vault-image').length === n, expected.length, { timeout: 20000 })
      await page.waitForTimeout(3000)
      const atOpen = got.length
      const start = Date.now()
      // 本人が読むのと同じように上から順に送る。
      for (let i = 0; i < expected.length; i++) {
        await page.evaluate((k) => document.querySelectorAll('#note-preview-body .vault-image')[k].scrollIntoView({ block: 'center' }), i)
        await page.waitForFunction(
          (k) => {
            const w = document.querySelectorAll('#note-preview-body .vault-image')[k],
              img = w.querySelector('img')
            return (img.complete && img.naturalWidth > 0) || w.querySelector('.np-media-error')
          },
          i,
          { timeout: 15000 },
        )
        // 読み込み済みでも展開と描画は後から終わる（decoding=async）。描けた画面を残す。
        const began = Date.now()
        await page.evaluate(async (k) => {
          const img = document.querySelectorAll('#note-preview-body .vault-image')[k].querySelector('img')
          await img.decode()
          await new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r)))
        }, i)
        decodeMs.push(Date.now() - began)
        await page.waitForTimeout(150)
        await page.screenshot({ path: `${out}/${device}-${String(i).padStart(2, '0')}.png` })
      }
      const images = await page.$$eval('#note-preview-body .vault-image', (ws) =>
        ws.map((w) => {
          const i = w.querySelector('img')
          return { src: i.src, shown: i.complete && i.naturalWidth > 0 && !i.hidden && i.getBoundingClientRect().width > 0, error: !!w.querySelector('.np-media-error') }
        }),
      )
      let equal = 0
      for (const [i, image] of images.entries()) {
        const data = Buffer.from(await (await fetch(image.src)).arrayBuffer())
        if (createHash('sha256').update(data).digest('hex') === expected[i]) equal++
      }
      const r = (result[device] = {
        images: images.length,
        shown: images.filter((i) => i.shown).length,
        errors: images.filter((i) => i.error).length,
        sameAsOriginal: equal,
        over5MiB: got.filter((g) => g.status === 200 && g.bytes > 5242880).length,
        requestedAtOpen: atOpen,
        requests: got.length,
        totalMiB: +(got.reduce((n, g) => n + (g.status === 200 ? g.bytes : 0), 0) / 1048576).toFixed(1),
        scrollMs: Date.now() - start,
        decodeMsMax: Math.max(...decodeMs),
        overflow: await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth),
      })
      if (r.shown !== expected.length || r.errors || r.sameAsOriginal !== expected.length || r.overflow || (expected.length > 6 && atOpen >= expected.length)) failed = true
      await ctx.close()
    }
    // 13 枚を同時に取っても BFF・Hermes が溜めないこと。
    const urls = [...text.matchAll(/!\[[^\]]*\]\((?!https?:)([^)\s]+)\)/g)].map((m) => path.posix.join(path.posix.dirname(note), decodeURIComponent(m[1])))
    const all = await Promise.all(urls.map((p) => fetch(`${api}/api/v1/vault-image?path=${encodeURIComponent(p)}&for=note`).then(async (r) => (await r.arrayBuffer()).byteLength && r.status)))
    result.parallel = all.filter((s) => s === 200).length
    result.rssMiBPeak = rss('VmHWM')
  } catch (e) {
    failed = true
    result.error = String(e).slice(0, 300)
  } finally {
    await browser.close()
    for (const c of children) c.kill()
    reader.close()
  }
  result.ok = !failed
  fs.writeFileSync(`${out}/result.json`, JSON.stringify(result, null, 1))
  console.log(JSON.stringify(result, null, 1))
  process.exit(failed ? 1 : 0)
}
