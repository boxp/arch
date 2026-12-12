// BOXP-1207: 長いプレビュー（ノートのプレビュー・盤の票の欄）の先頭・末尾へ移るボタンを実ブラウザで確かめる。
// BFF は page.route で完全にモックし、ノートは bff の合成のノート（Projects/kohako-home/verify/…）、票は合成（BOXP-9xxxx）だけ。
// 実在の票・ノート・本番は使わない。仕様: vault Projects/kohako-home/note-preview-spec.md「先頭・末尾へ移るボタン（BOXP-1207）」
// と kanban-board-spec.md の同名の節。
// 使い方: (cd bff && npm run build) && (cd web && npm run build) のあと
//   PLAYWRIGHT=<playwright の index.mjs か名前> node jump1207.mjs <出力先（vault の外）>
import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseKanbanBoard, parseKanbanTicket } from '../../bff/dist/kanban.js'
import { syntheticNote } from '../../bff/dist/notes.js'

const { chromium } = await import(process.env.PLAYWRIGHT || 'playwright')
const here = path.dirname(fileURLToPath(import.meta.url))
const out = process.argv[2] || '/tmp/jump1207',
  dist = process.env.DIST || path.join(here, '../../web/dist'),
  port = Number(process.env.PORT || 8827)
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

const V = 'Projects/kohako-home/verify/'
const A = `${V}note-preview-a.md`,
  LONG = `${V}note-preview-long.md`
const hashOf = (p) => `#note/${encodeURIComponent(p)}`
const card = (id, title) => `- [ ] [[Tickets/${id}|${id}: ${title}]] #ticket priority::medium assignee::claude-opus`
const boardText = ['## Ready', '', card('BOXP-90001', '合成の短い票'), card('BOXP-90002', '合成の長い票'), ''].join('\n')
const ticketOf = (id, title, notes) =>
  `---\nid: ${id}\nstatus: ready\npriority: medium\nassignee: claude-opus\nrepo: boxp/arch\n---\n\n# ${id}: ${title}\n\n## Summary\n\n合成の票の要約です。\n\n## Notes\n\n${notes.join('\n')}\n`
const tickets = {
  'BOXP-90001': ticketOf('BOXP-90001', '合成の短い票', ['- 合成のメモ 1', '- 合成のメモ 2']),
  'BOXP-90002': ticketOf('BOXP-90002', '合成の長い票', [
    ...Array.from({ length: 39 }, (_, i) => `- 合成のメモ ${i + 1}。長い Notes の末尾へすぐ移れるかを確かめるための行です。`),
    `- 合成のメモ 40（最新）。長いノートは [[${V}note-preview-long|合成の長いノート]]。`,
  ]),
}

const browser = await chromium.launch({ ...(process.env.CHROME ? { executablePath: process.env.CHROME } : {}), args: ['--no-sandbox', '--use-gl=swiftshader', '--enable-unsafe-swiftshader'] })
const results = {},
  failures = [],
  external = [],
  apiLog = []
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
    apiLog.push(`${req.method()} ${p}`)
    if (p === 'me') return json(200, { authenticated: true })
    if (p === 'conversation') return json(200, { enabled: true, stt: false })
    if (p === 'status') return json(200, { schema: 'kohako-home-status/v1', quota: { state: 'ok', pools: [] }, tasks: { state: 'ok', inProgress: { total: 0, complete: true, byAgent: [], conflicts: [] } } })
    if (p === 'notifications') return json(200, { items: [], unread: 0 })
    if (p === 'board') return json(200, { state: 'ok', fetchedAt: new Date().toISOString(), board: parseKanbanBoard(boardText), writable: true })
    const tm = /^board\/tickets\/(BOXP-\d+)$/.exec(p)
    if (tm && tickets[tm[1]]) return json(200, { state: 'ok', fetchedAt: new Date().toISOString(), ticket: parseKanbanTicket(tm[1], tickets[tm[1]]) })
    if (p === 'notes/status') return json(200, { enabled: true, chat: true })
    if (p === 'notes') {
      let body = null
      try {
        body = JSON.parse(req.postData() ?? '')
      } catch {}
      const n = syntheticNote(body?.path ?? '')
      return n ? json(200, { schema: 'kohako-note/v1', state: 'ok', fetchedAt: new Date().toISOString(), note: n }) : json(404, { error: 'not_found' })
    }
    return json(200, {})
  })
  return { ctx, page }
}

/** 送る所とボタンの今の様子。 */
const jumpState = (page, scroller, button) =>
  page.evaluate(
    ([s, b]) => {
      const el = document.querySelector(s),
        btn = document.querySelector(b),
        r = btn.getBoundingClientRect(),
        pr = el.closest('aside').getBoundingClientRect()
      return {
        top: el.scrollTop,
        max: el.scrollHeight - el.clientHeight,
        h: el.clientHeight,
        hidden: btn.hidden,
        visible: !btn.hidden && r.width > 0 && getComputedStyle(btn).display !== 'none',
        aria: btn.getAttribute('aria-label'),
        text: btn.textContent,
        rect: { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height },
        pane: { left: pr.left, top: pr.top, right: pr.right, bottom: pr.bottom },
        focused: document.activeElement === btn,
        hash: location.hash,
        hlen: history.length,
      }
    },
    [scroller, button],
  )
const overlap = (a, b) => a && b && a.width > 0 && b.width > 0 && a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
const rectOf = (page, sel) =>
  page.evaluate((s) => {
    const e = document.querySelector(s)
    if (!e || e.hidden || getComputedStyle(e).display === 'none') return null
    const r = e.getBoundingClientRect()
    return { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height }
  }, sel)
const waitNote = (page, title) =>
  page.waitForFunction((t) => !document.querySelector('#note-preview').hidden && document.querySelector('#note-preview-title').textContent === t && !document.querySelector('#note-preview-body').textContent.includes('読み込み中'), title, { timeout: 10000 })
const waitTicket = (page, id) => page.waitForFunction((i) => document.querySelector('#board-ticket-body .bt-id')?.textContent.startsWith(i), id, { timeout: 10000 })
const settle = (page) => page.waitForTimeout(250)
const NB = ['#note-preview-body', '#note-preview-jump'],
  TB = ['#board-ticket-body', '#board-ticket-jump']

for (const [device, viewport, mobile] of [
  ['pc', { width: 1280, height: 800 }, false],
  ['phone', { width: 390, height: 844 }, true],
]) {
  const checks = (results[device] = {})
  const check = (name, ok, detail) => {
    checks[name] = ok ? 'PASS' : `FAIL ${JSON.stringify(detail ?? '')}`
    if (!ok) failures.push(`${device}: ${name}`)
  }
  const shot = async (page, name) => {
    await page.waitForTimeout(300)
    await page.screenshot({ path: path.join(out, `${device}-${name}.png`) })
  }
  const { ctx, page } = await newPage(viewport, mobile)
  try {
    // 1: 長いノートを開く → 末尾へ → 先頭へ（J1〜J3・J6）
    await page.goto(`${base}${hashOf(LONG)}`)
    await waitNote(page, 'note-preview-long')
    await settle(page)
    let s = await jumpState(page, ...NB)
    check('note-1-shows-end', s.visible && s.top === 0 && s.max >= s.h && s.aria === '末尾へ移動' && s.text.includes('末尾'), s)
    const api0 = apiLog.length,
      h0 = s.hlen,
      hash0 = s.hash
    await shot(page, 'note-1-top')
    await page.click('#note-preview-jump')
    await settle(page)
    s = await jumpState(page, ...NB)
    check('note-1-press-end', Math.abs(s.top - s.max) <= 1 && s.aria === '先頭へ移動' && s.text.includes('先頭'), s)
    if (!mobile) check('note-1-focus-stays', s.focused, s)
    // 末尾まで送った時、最後の行がボタンに隠れない（J の余白）。
    const lastLine = await page.evaluate(() => {
      const ps = document.querySelectorAll('#note-preview-body .np-md p'),
        r = ps[ps.length - 1].getBoundingClientRect()
      return { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height }
    })
    const tocR = await rectOf(page, '#note-preview-toc-open')
    check('note-1-last-line-not-covered', !overlap(lastLine, s.rect) && (!mobile || !overlap(lastLine, tocR)), { lastLine, btn: s.rect, tocR })
    await shot(page, 'note-1-end')
    await page.click('#note-preview-jump')
    await settle(page)
    s = await jumpState(page, ...NB)
    check('note-1-press-start', s.top === 0 && s.aria === '末尾へ移動', s)
    check('note-1-no-url-history-bff', s.hash === hash0 && s.hlen === h0 && apiLog.length === api0, { s, api: apiLog.slice(api0) })
    // J2 の境目: 真ん中の少し前は末尾へ、真ん中からは先頭へ。
    const mid = await page.evaluate(() => {
      const el = document.querySelector('#note-preview-body'),
        half = Math.ceil((el.scrollHeight - el.clientHeight) / 2)
      return half
    })
    await page.evaluate((v) => (document.querySelector('#note-preview-body').scrollTop = v), mid - 2)
    await settle(page)
    const beforeMid = await jumpState(page, ...NB)
    await page.evaluate((v) => (document.querySelector('#note-preview-body').scrollTop = v), mid + 1)
    await settle(page)
    const afterMid = await jumpState(page, ...NB)
    check('note-J2-midpoint', beforeMid.aria === '末尾へ移動' && afterMid.aria === '先頭へ移動', { beforeMid, afterMid })
    // キーボード（Enter）で押せる。
    await page.focus('#note-preview-jump')
    await page.keyboard.press('Enter')
    await settle(page)
    s = await jumpState(page, ...NB)
    check('note-keyboard-enter', s.top === 0 && s.aria === '末尾へ移動', s)

    // 2: J4 末尾の合わせ直し（押した後に本文が伸びる）と、触ったらやめる
    await page.click('#note-preview-jump')
    await page.evaluate(() => {
      const d = document.createElement('div')
      d.style.height = '400px'
      d.className = 'grow-test'
      document.querySelector('#note-preview-body .np-md').append(d)
    })
    await settle(page)
    s = await jumpState(page, ...NB)
    check('note-J4-realign', Math.abs(s.top - s.max) <= 1, s)
    await page.click('#note-preview-jump') // 先頭へ
    await page.click('#note-preview-jump') // 末尾へ
    await page.mouse.move(viewport.width / 2, viewport.height / 2)
    await page.evaluate(() => {
      const el = document.querySelector('#note-preview-body')
      el.dispatchEvent(new WheelEvent('wheel', { deltaY: -200, bubbles: true }))
      el.scrollTop = el.scrollTop - 300
    })
    const afterTouch = (await jumpState(page, ...NB)).top
    await page.evaluate(() => {
      const d = document.createElement('div')
      d.style.height = '400px'
      document.querySelector('#note-preview-body .np-md').append(d)
    })
    await settle(page)
    s = await jumpState(page, ...NB)
    check('note-J4-stop-on-touch', Math.abs(s.top - afterTouch) <= 1 && s.top < s.max - 100, { s, afterTouch })
    // 2 秒たった後に伸びた → 合わせ直さない
    await page.evaluate(() => (document.querySelector('#note-preview-body').scrollTop = 0))
    await settle(page)
    await page.click('#note-preview-jump')
    await page.waitForTimeout(2300)
    await page.evaluate(() => {
      const d = document.createElement('div')
      d.style.height = '400px'
      document.querySelector('#note-preview-body .np-md').append(d)
    })
    await settle(page)
    s = await jumpState(page, ...NB)
    check('note-J4-stop-after-2s', s.top < s.max - 100, s)
    await page.evaluate(() => (document.querySelector('#note-preview-body').scrollTop = 0))

    // 3: スマホの重なり（目次・コハコに相談・選んだ所を聞く）、目次の一覧、相談の欄
    if (mobile) {
      await settle(page)
      const jr = (await jumpState(page, ...NB)).rect,
        toc = await rectOf(page, '#note-preview-toc-open'),
        nc = await rectOf(page, '#nc-open')
      check('phone-stack-above-toc', toc && Math.abs(viewport.height - jr.bottom - 88) <= 2 && toc.top - jr.bottom >= 11 && Math.abs(jr.right - toc.right) <= 1 && Math.round(jr.width) === 56, { jr, toc })
      check('phone-no-overlap-consult-entry', !overlap(jr, nc) && !overlap(jr, toc), { jr, nc, toc })
      // 選んだ所を聞く（本文の文を選ぶと下の中央に出る）
      await page.evaluate(() => {
        const p = document.querySelector('#note-preview-body .np-md p'),
          r = document.createRange()
        r.selectNodeContents(p)
        const sel = getSelection()
        sel.removeAllRanges()
        sel.addRange(r)
        document.dispatchEvent(new Event('selectionchange'))
      })
      await page.waitForTimeout(500)
      const ncSel = await rectOf(page, '#nc-sel')
      check('phone-no-overlap-ask-selection', !overlap(jr, ncSel), { jr, ncSel })
      await page.evaluate(() => getSelection().removeAllRanges())
      await page.click('#note-preview-toc-open')
      await settle(page)
      s = await jumpState(page, ...NB)
      check('phone-hidden-while-toc-list', !s.visible, s)
      await shot(page, 'note-3-toc-list')
      await page.click('#note-preview-toc-open')
      await settle(page)
      s = await jumpState(page, ...NB)
      check('phone-back-after-toc-list', s.visible, s)
      await page.click('#nc-open')
      await page.waitForSelector('#nc-panel:not([hidden])', { timeout: 5000 })
      await settle(page)
      s = await jumpState(page, ...NB)
      const panel = await rectOf(page, '#nc-panel')
      check('phone-above-consult-panel', s.visible && panel && Math.abs(panel.top - s.rect.bottom - 12) <= 2, { rect: s.rect, panel })
      await shot(page, 'note-3-consult')
      await page.click('#note-preview-jump')
      await settle(page)
      s = await jumpState(page, ...NB)
      check('phone-press-while-consult', Math.abs(s.top - s.max) <= 1, s)
      // 末尾の最後の行が相談の欄・ボタンに隠れない
      const last = await page.evaluate(() => {
        const ps = document.querySelectorAll('#note-preview-body .np-md p'),
          r = ps[ps.length - 1].getBoundingClientRect()
        return { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height }
      })
      check('phone-consult-last-line-visible', last.bottom <= s.rect.top, { last, btn: s.rect })
      await page.click('.nc-close')
      await settle(page)
    } else {
      // PC: 相談の欄を開くとノートの本文の右下（相談の欄の左隣）
      await page.click('#nc-open')
      await page.waitForSelector('#nc-panel:not([hidden])', { timeout: 5000 })
      await settle(page)
      s = await jumpState(page, ...NB)
      const panel = await rectOf(page, '#nc-panel')
      check('pc-left-of-consult-panel', s.visible && panel && Math.abs(panel.left - s.rect.right - 16) <= 2 && Math.abs(s.pane.bottom - s.rect.bottom - 16) <= 2, { rect: s.rect, panel, pane: s.pane })
      await shot(page, 'note-3-consult')
      await page.click('.nc-close')
      await settle(page)
      s = await jumpState(page, ...NB)
      check('pc-note-bottom-right', Math.abs(s.pane.right - s.rect.right - 16) <= 2 && Math.abs(s.pane.bottom - s.rect.bottom - 16) <= 2 && s.rect.height >= 36, s)
    }

    // 4: 短いノートでは出ない
    await page.evaluate((h) => (location.hash = h), hashOf(A))
    await waitNote(page, 'note-preview-a')
    await settle(page)
    s = await jumpState(page, ...NB)
    check('note-short-hidden', !s.visible && s.hidden, s)
    // 4b: 長い本文（ボタンと余白あり）から、余白を足すと 2 倍を超えるが本文だけでは 2 倍に満たない本文へ替える → 出ない（J1 は足す前の本文の高さで見る）
    const boundary = await page.evaluate(async () => {
      const el = document.querySelector('#note-preview-body'),
        btn = document.querySelector('#note-preview-jump'),
        frame = () => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))),
        block = (px) => Object.assign(document.createElement('div'), { style: `height:${px}px` })
      // 本文だけの高さ（ボタンを出さない 1〜2 倍の間で測る。見える高さより短いと scrollHeight が切り上がるため）
      const h = el.clientHeight
      el.replaceChildren(block(h * 1.2))
      await frame()
      const base = el.scrollHeight - h * 1.2
      el.replaceChildren(block(h * 3))
      await frame()
      const longShown = !btn.hidden
      el.replaceChildren(block(2 * h - base - 20))
      await frame()
      return { h, base, longShown, natural: 2 * h - 20, sh: el.scrollHeight, hidden: btn.hidden }
    })
    check('note-boundary-after-long-hidden', boundary.longShown && boundary.hidden, boundary)
    await page.click('#note-preview-close')
    await page.waitForFunction(() => document.querySelector('#note-preview').hidden)

    // 5: 盤の票の欄（長い票）
    await page.click('#board-open')
    await page.waitForSelector('.bcard.ticket[data-id="BOXP-90002"]', { timeout: 10000 })
    await page.click('.bcard.ticket[data-id="BOXP-90001"]')
    await waitTicket(page, 'BOXP-90001')
    await settle(page)
    s = await jumpState(page, ...TB)
    check('ticket-short-hidden', !s.visible, s)
    if (mobile) await page.click('#board-ticket-close')
    await page.waitForSelector('.bcard.ticket[data-id="BOXP-90002"]', { state: 'visible', timeout: 5000 })
    await page.click('.bcard.ticket[data-id="BOXP-90002"]')
    await waitTicket(page, 'BOXP-90002')
    await settle(page)
    s = await jumpState(page, ...TB)
    check('ticket-shows-end', s.visible && s.top === 0 && s.aria === '末尾へ移動', s)
    if (!mobile) check('ticket-pc-bottom-right', Math.abs(s.pane.right - s.rect.right - 16) <= 2 && Math.abs(s.pane.bottom - s.rect.bottom - 16) <= 2, s)
    else check('ticket-phone-bottom-20', Math.abs(viewport.height - s.rect.bottom - 20) <= 2 && Math.abs(viewport.width - s.rect.right - 16) <= 2 && Math.round(s.rect.width) === 56, s)
    const th0 = s.hlen,
      thash = s.hash,
      tapi = apiLog.length
    await shot(page, 'ticket-5-top')
    await page.click('#board-ticket-jump')
    await settle(page)
    s = await jumpState(page, ...TB)
    check('ticket-press-end', Math.abs(s.top - s.max) <= 1 && s.aria === '先頭へ移動', s)
    check('ticket-no-url-history-bff', s.hash === thash && s.hlen === th0 && apiLog.filter((l, i) => i >= tapi && !l.endsWith('board')).length === 0, { s, api: apiLog.slice(tapi) })
    // 末尾のメモと「メモを足す」がボタンに隠れず押せる
    const addNote = await page.evaluate(() => {
      const b = [...document.querySelectorAll('#board-ticket-body .bt-note button')].at(-1),
        r = b?.getBoundingClientRect()
      return r ? { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height, text: b.textContent } : null
    })
    const lastMemo = await page.evaluate(() => {
      const li = [...document.querySelectorAll('#board-ticket-body .bt-section[data-section="Notes"] li')].at(-1),
        r = li.getBoundingClientRect()
      return { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height, text: li.textContent.slice(0, 20) }
    })
    const hit = addNote ? await page.evaluate(([x, y]) => document.elementFromPoint(x, y)?.closest('.bt-note') !== null, [(addNote.left + addNote.right) / 2, (addNote.top + addNote.bottom) / 2]) : false
    check('ticket-end-add-note-not-covered', addNote && !overlap(addNote, s.rect) && hit && addNote.bottom <= viewport.height, { addNote, btn: s.rect, hit })
    check('ticket-end-last-memo-visible', lastMemo.text.includes('40') && lastMemo.bottom <= s.pane.bottom, lastMemo)
    await shot(page, 'ticket-5-end')
    if (!mobile) {
      // 広げる → 右下のまま
      await page.click('#board-ticket-wide')
      await settle(page)
      s = await jumpState(page, ...TB)
      check('ticket-pc-wide-bottom-right', s.visible && Math.abs(s.pane.right - s.rect.right - 16) <= 2 && Math.abs(s.pane.bottom - s.rect.bottom - 16) <= 2 && s.pane.right - s.pane.left > 1000, s)
      await shot(page, 'ticket-5-wide')
      await page.click('#board-ticket-wide')
      await settle(page)
    }
    // 6: 票の末尾のリンクで長いノートへ → 戻る → 送り位置と向きが合っている
    const topBefore = (await jumpState(page, ...TB)).top
    await page.locator('#board-ticket-body a.home-link.home-note', { hasText: '合成の長いノート' }).click()
    await waitNote(page, 'note-preview-long')
    await settle(page)
    s = await jumpState(page, ...NB)
    check('nav-new-note-starts-top', s.visible && s.top === 0 && s.aria === '末尾へ移動', s)
    await page.click('#note-preview-back')
    await page.waitForFunction(() => document.querySelector('#note-preview').hidden && !document.querySelector('#board-ticket').hidden, null, { timeout: 5000 })
    await settle(page)
    s = await jumpState(page, ...TB)
    check('nav-back-restores-and-direction', Math.abs(s.top - topBefore) <= 2 && s.aria === '先頭へ移動', { s, topBefore })
    // 7: 長い票で末尾から「先頭へ」を押す
    await page.click('#board-ticket-jump')
    await settle(page)
    s = await jumpState(page, ...TB)
    check('ticket-press-start', s.top === 0 && s.aria === '末尾へ移動', s)
    check('no-storage', await page.evaluate(() => !Object.keys(localStorage).some((k) => /jump|末尾|先頭/.test(k))))
  } catch (e) {
    failures.push(`${device}: exception ${e.message}`)
    await page.screenshot({ path: path.join(out, `${device}-exception.png`) }).catch(() => {})
  } finally {
    await ctx.close()
  }
}
await browser.close()
server.close()
const result = { results, failures, external }
fs.writeFileSync(path.join(out, 'result.json'), JSON.stringify(result, null, 2))
console.log(JSON.stringify(result, null, 2))
process.exit(failures.length ? 1 : 0)
