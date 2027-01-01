// BOXP-1568: 頼まれた時刻の声かけの出方を実ブラウザで確かめる（仕様 vault Projects/kohako-home-koekake/spec.md 決まり 11〜13・15）。
// 使い方: SITE=<web/dist を kohako/ に置いた根> node koekake1568.mjs <出力先>。BFF はモック、外への通信は遮断。
import fs from 'node:fs'
import http from 'node:http'
import path from 'node:path'
import { chromium } from 'playwright'

const out = process.argv[2],
  site = process.env.SITE,
  port = Number(process.env.PORT || 8868)
fs.mkdirSync(out, { recursive: true })
const types = {
  '.html': 'text/html',
  '.js': 'text/javascript',
  '.css': 'text/css',
  '.json': 'application/json',
  '.png': 'image/png',
  '.wasm': 'application/wasm',
  '.webp': 'image/webp',
}
const server = http
  .createServer((req, res) => {
    const p = decodeURIComponent(new URL(req.url, 'http://localhost').pathname)
    fs.readFile(path.join(site, p), (err, data) => {
      if (err) {
        res.writeHead(404)
        return res.end()
      }
      res.writeHead(200, { 'content-type': types[path.extname(p)] || 'application/octet-stream' })
      res.end(data)
    })
  })
  .listen(port)
const TALK = 'ご主人さま、お約束の時間です。「歯医者」の件で、声をかけに来ました。'
const browser = await chromium.launch({ args: ['--use-gl=swiftshader', '--enable-unsafe-swiftshader'] })
const checks = {},
  failures = [],
  external = [],
  calls = [],
  sent = []
const check = (name, ok, detail) => {
  checks[name] = ok ? 'PASS' : `FAIL: ${detail ?? ''}`
  if (!ok) failures.push(name)
}
async function open(viewport, allow = true) {
  let ready = { id: 'koe-1568' }
  const ctx = await browser.newContext({ viewport, serviceWorkers: 'block' })
  await ctx.addInitScript(() => {
    window.__spoken = []
    const synth = {
      speaking: false,
      pending: false,
      paused: false,
      speak(u) {
        window.__spoken.push(u.text)
        setTimeout(() => {
          u.onstart?.(new Event('start'))
          u.onend?.(new Event('end'))
        }, 30)
      },
      cancel() {},
      pause() {},
      resume() {},
      getVoices: () => [],
      addEventListener() {},
      removeEventListener() {},
    }
    Object.defineProperty(window, 'speechSynthesis', { value: synth, configurable: true })
  })
  const page = await ctx.newPage()
  page.on('request', (req) => {
    if (new URL(req.url()).hostname !== 'localhost') external.push(req.url())
  })
  await page.route(/^https?:\/\/(?!localhost)/, (route) => route.abort())
  await page.route('**/kohako/api/v1/**', async (route) => {
    const req = route.request(),
      p = new URL(req.url()).pathname.split('/v1/')[1],
      json = (status, data) =>
        route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(data) })
    if (p.startsWith('koekake')) calls.push(p)
    if (p === 'me') return json(200, { authenticated: true })
    if (p === 'conversation') return json(200, { enabled: true, stt: false })
    if (p === 'notifications') return json(200, { items: [], unread: 0 })
    if (p === 'koekake') return json(200, { ready })
    if (p === 'koekake/claim') {
      const koekake = ready ? { id: ready.id, text: TALK } : null
      ready = null
      return json(200, { koekake })
    }
    if (p === 'koekake/confirm') return json(200, { ok: allow })
    if (p === 'messages') {
      const body = req.postDataJSON()
      sent.push(body)
      return json(202, { requestId: body.requestId, status: 'pending' })
    }
    if (p.startsWith('requests/'))
      return json(200, { status: 'done', reply: { text: '歯医者の話の続きです。', at: Date.now() } })
    return json(200, {})
  })
  await page.goto(`http://localhost:${port}/kohako/home.html?daypart=day`)
  await page.waitForFunction(() => !document.querySelector('#send').disabled, null, { timeout: 60000 })
  return { ctx, page }
}
const bubble = (page) => page.evaluate(() => document.querySelector('#reply')?.textContent ?? '')
const rows = (page) =>
  page.evaluate(() =>
    [...document.querySelectorAll('#history-list li')].map((li) => [
      li.dataset.who,
      li.querySelector('.md')?.textContent ?? '',
    ]),
  )
const arrive = (page) =>
  page.waitForFunction((t) => document.querySelector('#reply')?.textContent?.includes(t), TALK, { timeout: 130000 })
try {
  const { ctx, page } = await open({ width: 1440, height: 900 })
  await page.evaluate(() => {
    const s = document.querySelector('#pref-voice')
    s.value = 'browser'
    s.dispatchEvent(new Event('change'))
    const c = document.querySelector('#speech')
    if (!c.checked) c.click()
  })
  await page.fill('#message', '今日の予定は')
  await page.waitForTimeout(25000)
  check('入力中は聞きにも行かない', !calls.length && !(await bubble(page)).includes(TALK), calls.join())
  await page.fill('#message', '')
  await arrive(page)
  check('吹き出しは声かけの文だけ', (await bubble(page)).trim() === TALK, await bubble(page))
  check('履歴はコハコの発言', JSON.stringify((await rows(page)).at(-1)) === JSON.stringify(['コハコ', TALK]))
  const buttons = await page.evaluate(() =>
    [...document.querySelectorAll('#notice-actions button')].map((b) => b.textContent),
  )
  check('ボタンは付けない', !buttons.length || (await page.evaluate(() => document.querySelector('#notice-actions').hidden)), buttons.join())
  check('くつろぎ中でも吹き出しが見える', await page.locator('#reply').isVisible())
  await page.waitForTimeout(1000)
  const spoken = await page.evaluate(() => window.__spoken.join(''))
  check('読み上げ ON なら声で読む', spoken.includes('お約束の時間です'), spoken)
  await page.screenshot({ path: path.join(out, '1-koekake-pc.png') })
  // 読み上げが終わってから、いつもの入力欄で返事をする。
  await page.fill('#message', 'まだちょっと')
  await page.click('#send')
  await page.waitForFunction(() => document.querySelector('#reply')?.textContent?.includes('歯医者の話の続き'), null, {
    timeout: 20000,
  })
  check('返事はいつもの発言として送る', sent.length === 1 && sent[0].text === 'まだちょっと', JSON.stringify(sent))
  check(
    '履歴: 声かけ → 返事 → 続き',
    (await rows(page))
      .slice(-3)
      .map((r) => r[0])
      .join() === 'コハコ,あなた,コハコ',
  )
  await page.screenshot({ path: path.join(out, '2-reply-pc.png') })
  await page.waitForTimeout(45000)
  check('1 回だけ受け取る', calls.filter((c) => c === 'koekake/claim').length === 1, calls.join())
  await ctx.close()
  const sp = await open({ width: 390, height: 844 })
  await arrive(sp.page)
  await sp.page.waitForTimeout(800)
  await sp.page.screenshot({ path: path.join(out, '3-koekake-phone.png') })
  check('スマホ幅でも吹き出しが見える', await sp.page.locator('#reply').isVisible())
  await sp.ctx.close()
  const no = await open({ width: 390, height: 844 }, false)
  await no.page.waitForTimeout(45000)
  check('出す直前の確認に通らなければ出さない', !(await bubble(no.page)).includes(TALK) && calls.at(-1) !== 'koekake/claim')
  await no.ctx.close()
} catch (e) {
  failures.push(`exception: ${e.message}`)
}
check('外への通信 0 件', !external.length, external.slice(0, 3).join())
const result = { checks, failures }
fs.writeFileSync(path.join(out, 'result.json'), JSON.stringify(result, null, 2))
console.log(JSON.stringify(result, null, 2))
await browser.close()
server.close()
process.exit(failures.length ? 1 : 0)
