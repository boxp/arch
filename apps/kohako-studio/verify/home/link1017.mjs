// BOXP-1017 段 1（段 2 の形に更新）: 票と盤のリンクを家の中で開き、戻る・×で開く前の画面へ戻ることを実ブラウザで確かめる。
// BFF は page.route で完全にモックし、盤と票は合成（番号は BOXP-9xxxx だけ）を bff の解析器で返す。実在の票・本番は使わない。
// 使い方: (cd bff && npm run build) && (cd web && npm run build) のあと
//   SITE=<web/dist の親で kohako/ を含む所> node link1017.mjs <出力先（vault の外）>
import { chromium } from 'playwright'
import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseKanbanBoard, parseKanbanTicket } from '../../bff/dist/kanban.js'

const here = path.dirname(fileURLToPath(import.meta.url))
const out = process.argv[2] || '/tmp/link1017',
  dist = process.env.DIST || path.join(here, '../../web/dist'),
  port = Number(process.env.PORT || 8817)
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

const card = (id, title, extra = '') => `- [ ] [[Tickets/${id}|${id}: ${title}]] #ticket priority::medium assignee::claude-opus${extra}`
const boardText = [
  '## Ready', '', card('BOXP-90001', '受信箱から開く合成の票'), card('BOXP-90002', '票の欄から進む合成の票'), '',
  '## Done', '', '', '***', '', '## Archive', '', card('BOXP-90900', 'アーカイブの列にだけある合成の票'), '',
].join('\n')
const ticketText = (id, status, body) =>
  `---\nid: ${id}\nstatus: ${status}\npriority: medium\nassignee: claude-opus\nrepo: boxp/arch\n---\n\n# ${id}: 合成の票\n\n## Summary\n\n${body}\n\n## Notes\n\n${Array.from({ length: 30 }, (_, i) => `- 合成のメモ ${i + 1}`).join('\n')}\n`
const tickets = {
  'BOXP-90001': ticketText('BOXP-90001', 'ready', '次の票は BOXP-90002 です。設計は [[Projects/kohako-home/ticket-link-note-preview-993|設計案]]。'),
  'BOXP-90002': ticketText('BOXP-90002', 'ready', '前の票は BOXP-90001。'),
  'BOXP-90900': ticketText('BOXP-90900', 'done', 'アーカイブの列にだけある。'),
  'BOXP-99001': ticketText('BOXP-99001', 'done', '盤から退避された完了票。'),
  'BOXP-99002': ticketText('BOXP-99002', 'in-progress', '盤にカードが無い票。'),
}
const notice = {
  eventId: 'event-1017-A',
  source: 'task-board-report',
  title: '合成の通知（BOXP-1017 検証）',
  body: [
    '票 BOXP-90001 を見てください。',
    '退避済み: [[BOXP-99001|退避済みの票]]、アーカイブ: BOXP-90900、カード無し: BOXP-99002。',
    'ノート: [[Projects/kohako-home/ticket-link-note-preview-993|設計案]]。盤: [[Boards/Task Board]]。',
    ...Array.from({ length: 25 }, (_, i) => `- 本文の行 ${i + 1}`),
  ].join('\n\n'),
  receivedAt: new Date(Date.now() - 60000).toISOString(),
}

const browser = await chromium.launch({ ...(process.env.CHROME ? { executablePath: process.env.CHROME } : {}), args: ['--no-sandbox', '--use-gl=swiftshader', '--enable-unsafe-swiftshader'] })
const results = {},
  failures = [],
  external = []
const base = `http://localhost:${port}/kohako/home.html?acting=0&face=static&daypart=day`
async function newPage(viewport, mobile, { boardDisabled = false } = {}) {
  const ctx = await browser.newContext({ viewport, isMobile: mobile, hasTouch: mobile, serviceWorkers: 'block' }),
    page = await ctx.newPage()
  page.on('request', (req) => {
    const u = new URL(req.url())
    if (u.hostname !== 'localhost') external.push(req.url())
  })
  await page.route(/^https?:\/\/(?!localhost)/, (route) => route.abort())
  await page.route('**/kohako/api/v1/**', async (route) => {
    const p = new URL(route.request().url()).pathname.split('/v1/')[1],
      json = (status, data) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(data) })
    if (p === 'me') return json(200, { authenticated: true })
    if (p === 'conversation') return json(200, { enabled: true, stt: false })
    if (p === 'status') return json(200, { schema: 'kohako-home-status/v1', quota: { state: 'ok', pools: [] }, tasks: { state: 'ok', inProgress: { total: 0, complete: true, byAgent: [], conflicts: [] } } })
    if (p === 'notifications') return json(200, { items: [notice], unread: 1 })
    if (p === 'notes/status') return json(200, { enabled: true })
    if (p === 'board') {
      if (boardDisabled) return json(503, { error: 'board_disabled' })
      return json(200, { state: 'ok', fetchedAt: new Date().toISOString(), board: parseKanbanBoard(boardText), writable: false })
    }
    const t = /^board\/tickets\/(BOXP-\d+)$/.exec(p)
    if (t) {
      if (boardDisabled) return json(503, { error: 'board_disabled' })
      if (!tickets[t[1]]) return json(404, { error: 'not_found' })
      return json(200, { state: 'ok', fetchedAt: new Date().toISOString(), ticket: parseKanbanTicket(t[1], tickets[t[1]]) })
    }
    return json(200, {})
  })
  return { ctx, page }
}
const state = (page) =>
  page.evaluate(() => ({
    hash: location.hash,
    board: !document.querySelector('#board').hidden,
    pane: !document.querySelector('#board-ticket').hidden,
    inbox: !document.querySelector('#inbox').hidden,
    id: document.querySelector('#board-ticket-body .bt-id')?.textContent ?? null,
    back: document.querySelector('#board-ticket-back').hidden ? null : document.querySelector('#board-ticket-back').textContent,
    obsidian: document.querySelector('#board-ticket-obsidian').hidden ? null : document.querySelector('#board-ticket-obsidian').getAttribute('href'),
    detail: document.querySelector('#inbox-detail .detail-title')?.textContent ?? null,
    draft: document.querySelector('#inbox-detail textarea')?.value ?? null,
    scroll: document.querySelector('#inbox').scrollTop,
    col: [...document.querySelectorAll('#board-ticket-body .bt-fields dt')].find((d) => d.textContent === '列')?.nextElementSibling?.textContent ?? null,
    note: document.querySelector('#board-ticket-body .bt-note')?.textContent ?? null,
    paneScroll: document.querySelector('#board-ticket-body').scrollTop,
  }))
const waitTicket = (page, id) => page.waitForFunction((x) => document.querySelector('#board-ticket-body .bt-id')?.textContent.startsWith(x), id, { timeout: 10000 })

for (const [device, viewport, mobile] of [['pc', { width: 1440, height: 900 }, false], ['phone', { width: 390, height: 844 }, true]]) {
  const checks = (results[device] = {})
  const check = (name, ok, detail) => {
    checks[name] = ok ? 'PASS' : `FAIL ${JSON.stringify(detail ?? '')}`
    if (!ok) failures.push(`${device}: ${name}`)
  }
  const shot = async (page, name) => {
    await page.waitForTimeout(400) // 盤の出る動き（0.26 秒）が終わってから撮る
    await page.screenshot({ path: path.join(out, `${device}-${name}.png`) })
  }
  const { ctx, page } = await newPage(viewport, mobile)
  try {
    await page.goto(base)
    await page.waitForFunction(() => !document.querySelector('#inbox-open').hidden && !document.querySelector('#board-open').hidden, null, { timeout: 30000 })
    await page.click('#inbox-open')
    await page.locator('#inbox-list .inbox-row').first().click()
    await page.waitForFunction(() => document.querySelectorAll('#inbox-detail a.home-link').length >= 4, null, { timeout: 10000 })
    // リンクの形
    const links = await page.locator('#inbox-detail .note-link').evaluateAll((ws) => ws.map((w) => [...w.children].map((a) => ({ cls: a.className, href: a.getAttribute('href'), text: a.textContent, target: a.target }))))
    const t1 = links.find((l) => l[0].href === '#board/BOXP-90001')
    check('ticket-link-2-parts', t1?.length === 2 && t1[0].cls === 'home-link home-ticket' && t1[0].text === 'BOXP-90001' && t1[1].cls === 'note-alt' && t1[1].text === 'Obsidianで開く' && t1[1].href === 'obsidian://open?vault=BOXP&file=Tickets%2FBOXP-90001.md' && !t1[1].target, t1)
    check('no-github-on-tickets', links.filter((l) => l[0].cls.startsWith('home-link')).every((l) => !l.some((a) => a.href.includes('github.com'))), links)
    // 段 2: ノートのリンクも家の中（プレビュー）＋ Obsidianで開く。GitHub は無い。
    const note = links.find((l) => l[0].cls === 'home-link home-note')
    check('note-link-stage2-form', note?.length === 2 && note[0].href.startsWith('#note/') && note[1].href.startsWith('obsidian://') && !links.flat().some((a) => a.href.includes('github.com')), note)
    check('board-link', links.some((l) => l[0].href === '#board' && l[0].text === 'Task Board'), links.map((l) => l[0]))
    // 返信を書きかけ、受信箱を送る
    await page.fill('#inbox-detail textarea', 'A の見えるフォルダで')
    await page.evaluate(() => (document.querySelector('#inbox').scrollTop = 140))
    const before = await state(page)
    await shot(page, '0-inbox')
    // 1: 通知の中の票
    const len0 = await page.evaluate(() => history.length)
    await page.locator('#inbox-detail a.home-link[href="#board/BOXP-90001"]').click()
    await waitTicket(page, 'BOXP-90001')
    let s = await state(page)
    check('1-opens-ticket-in-board', s.hash === '#board/BOXP-90001' && s.board && s.pane && !s.inbox, s)
    check('1-head', s.back === '受信箱へ戻る' && s.obsidian === 'obsidian://open?vault=BOXP&file=Tickets%2FBOXP-90001.md', s)
    check('1-pushes-one-entry', (await page.evaluate(() => history.length)) === len0 + 1)
    check('1-no-ticket-link-row', (await page.locator('#board-ticket-body > .note-link').count()) === 0)
    check('1-selected-card', (await page.locator('.bcard.selected').count()) === 1)
    await shot(page, '1-ticket')
    // 2: 票の欄の本文の票
    await page.evaluate(() => (document.querySelector('#board-ticket-body').scrollTop = 60))
    await page.locator('#board-ticket-body a.home-link[href="#board/BOXP-90002"]').scrollIntoViewIfNeeded()
    const paneBefore = await page.evaluate(() => document.querySelector('#board-ticket-body').scrollTop)
    await page.locator('#board-ticket-body a.home-link[href="#board/BOXP-90002"]').click()
    await waitTicket(page, 'BOXP-90002')
    s = await state(page)
    check('2-back-label-ticket', s.back === 'BOXP-90001 へ戻る' && s.hash === '#board/BOXP-90002', s)
    await shot(page, '2-ticket2')
    // 3: ブラウザーの戻る
    await page.goBack()
    await waitTicket(page, 'BOXP-90001')
    await page.waitForTimeout(200)
    s = await state(page)
    check('3-browser-back', s.back === '受信箱へ戻る' && s.hash === '#board/BOXP-90001' && s.board, s)
    check('3-pane-scroll-restored', Math.abs(s.paneScroll - paneBefore) <= 2, { paneBefore, after: s.paneScroll })
    // 4: ‹ 受信箱へ戻る
    await page.click('#board-ticket-back')
    await page.waitForFunction(() => document.querySelector('#board').hidden && !document.querySelector('#inbox').hidden, null, { timeout: 5000 })
    s = await state(page)
    check('4-back-to-inbox', !s.board && s.inbox && s.hash === '' && s.detail === before.detail && s.draft === 'A の見えるフォルダで', s)
    check('4-inbox-scroll-restored', Math.abs(s.scroll - before.scroll) <= 2, { before: before.scroll, after: s.scroll })
    await shot(page, '4-back-inbox')
    // × は 2 段先からでも受信箱へ
    await page.locator('#inbox-detail a.home-link[href="#board/BOXP-90001"]').click()
    await waitTicket(page, 'BOXP-90001')
    await page.locator('#board-ticket-body a.home-link[href="#board/BOXP-90002"]').click()
    await waitTicket(page, 'BOXP-90002')
    await page.click('#board-ticket-close')
    await page.waitForFunction(() => document.querySelector('#board').hidden && !document.querySelector('#inbox').hidden, null, { timeout: 5000 })
    s = await state(page)
    check('x-returns-to-before-link', !s.board && s.inbox && s.draft === 'A の見えるフォルダで' && s.hash === '', s)
    // Esc も同じ
    await page.locator('#inbox-detail a.home-link[href="#board/BOXP-90001"]').click()
    await waitTicket(page, 'BOXP-90001')
    await page.keyboard.press('Escape')
    await page.waitForFunction(() => document.querySelector('#board').hidden && !document.querySelector('#inbox').hidden, null, { timeout: 5000 })
    check('esc-returns-to-before-link', true)
    // 盤の外の票の場所
    for (const [id, col, noteText] of [
      ['BOXP-99001', '盤の外（完了済み）', '完了から日数がたったカードは盤から退避されます。票はそのまま読めます'],
      ['BOXP-90900', 'アーカイブ', null],
      ['BOXP-99002', '盤にカードがありません', null],
    ]) {
      await page.locator(`#inbox-detail a.home-link[href="#board/${id}"]`).click()
      await waitTicket(page, id)
      s = await state(page)
      check(`place-${id}`, s.col === col && s.id === `${id} · ${col}` && s.note === noteText && (await page.locator('.bcard.selected').count()) === 0, s)
      if (id === 'BOXP-99001') await shot(page, '5-archived-done')
      await page.click('#board-ticket-close')
      await page.waitForFunction(() => document.querySelector('#board').hidden, null, { timeout: 5000 })
    }
    // 盤のリンク → 盤、Esc で受信箱へ
    await page.locator('#inbox-detail a.home-link[href="#board"]').click()
    await page.waitForFunction(() => !document.querySelector('#board').hidden, null, { timeout: 5000 })
    await page.keyboard.press('Escape')
    await page.waitForFunction(() => document.querySelector('#board').hidden && !document.querySelector('#inbox').hidden, null, { timeout: 5000 })
    check('board-link-and-back', true)
    // 部屋へ: 積んだ分を戻り、引き出しは開き直さない
    await page.locator('#inbox-detail a.home-link[href="#board/BOXP-90001"]').click()
    await waitTicket(page, 'BOXP-90001')
    if (mobile) {
      // BOXP-1025: スマホでは票を開いている間は盤の頭（部屋へ）を隠し票の欄を全面にする。×で開く前（受信箱）へ戻る
      check('phone-head-hidden-while-ticket', !(await page.locator('#board-close').isVisible()))
      await page.click('#board-ticket-close')
      await page.waitForFunction(() => document.querySelector('#board').hidden, null, { timeout: 5000 })
    } else {
      await page.click('#board-close')
      await page.waitForFunction(() => document.querySelector('#board').hidden, null, { timeout: 5000 })
      await page.waitForTimeout(200)
      s = await state(page)
      check('room-button-goes-to-room', !s.board && !s.inbox && s.hash === '', s)
    }
    // 狭い画面で頭の 3 部品が 1 行
    if (mobile) {
      await page.setViewportSize({ width: 320, height: 700 })
      await page.goto(`${base}#board/BOXP-90001`)
      await waitTicket(page, 'BOXP-90001')
      await page.evaluate(() => {
        const b = document.querySelector('#board-ticket-back')
        b.hidden = false
        b.textContent = 'BOXP-90001 へ戻る'
      })
      const boxes = await page.evaluate(() => ['#board-ticket-back', '#board-ticket-obsidian', '#board-ticket-close'].map((q) => { const r = document.querySelector(q).getBoundingClientRect(); return { top: Math.round(r.top), bottom: Math.round(r.bottom), left: Math.round(r.left), right: Math.round(r.right) } }))
      // 1 行: 縦の範囲が重なり、左から順に並び、右端が画面内
      check('320px-head-one-line', boxes.every((b) => b.top < boxes[0].bottom && b.bottom > boxes[0].top) && boxes[0].right <= boxes[1].left && boxes[1].right <= boxes[2].left && boxes[2].right <= 320 && boxes[0].bottom - boxes[0].top <= 48, boxes)
      await shot(page, '6-320px')
      await page.setViewportSize(viewport)
    }
  } catch (e) {
    failures.push(`${device}: error ${e.message}`)
    await shot(page, 'error').catch(() => {})
  }
  await ctx.close()
  // 直接開いた時: ‹ なし、× で票の欄だけ閉じる
  {
    const { ctx, page } = await newPage(viewport, mobile)
    await page.goto(`${base}#board/BOXP-90001`)
    await waitTicket(page, 'BOXP-90001')
    let s = await state(page)
    check('direct-no-back', s.back === null && s.obsidian?.endsWith('BOXP-90001.md'), s)
    await page.click('#board-ticket-close')
    await page.waitForTimeout(200)
    s = await state(page)
    check('direct-x-closes-pane-only', s.board && !s.pane && s.hash === '#board', s)
    await ctx.close()
  }
  // 盤が未設定: 票リンクは今の形
  {
    const { ctx, page } = await newPage(viewport, mobile, { boardDisabled: true })
    await page.goto(base)
    await page.waitForFunction(() => !document.querySelector('#inbox-open').hidden, null, { timeout: 30000 })
    await page.waitForTimeout(500)
    await page.click('#inbox-open')
    await page.locator('#inbox-list .inbox-row').first().click()
    await page.waitForFunction(() => document.querySelectorAll('#inbox-detail .note-link').length >= 4, null, { timeout: 10000 })
    const n = await page.locator('#inbox-detail a.home-link.home-ticket').count(),
      first = await page.locator('#inbox-detail .note-link').first().evaluate((w) => [...w.children].map((a) => a.getAttribute('href')))
    // 盤が使えない間、票の名前は Obsidian、横は段 2 以前の今の GitHubで見る（閲覧手段を先に消さない）
    check('board-disabled-ticket-obsidian-github', n === 0 && first.length === 2 && first[0].startsWith('obsidian://') && first[1].startsWith('https://github.com/boxp/obsidian-vault/blob/main/Tickets/'), { n, first })
    await shot(page, '7-board-disabled')
    await ctx.close()
  }
}
await browser.close()
server.close()
const summary = { results, failures, external: [...new Set(external)] }
fs.writeFileSync(path.join(out, 'result.json'), JSON.stringify(summary, null, 2))
console.log(JSON.stringify(summary, null, 2))
process.exit(failures.length ? 1 : 0)
