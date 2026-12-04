// BOXP-1017 段 2: ノートのリンクを家の中のプレビューで開き、戻る・×で開く前の画面へ戻ることを実ブラウザで確かめる。
// BFF は page.route で完全にモックし、ノートは bff の合成のノート（Projects/kohako-home/verify/…）、票は合成（BOXP-9xxxx）だけ。
// 実在の票・ノート・本番は使わない。仕様: vault Projects/kohako-home/note-preview-spec.md「家の画面（プレビュー）」。
// 使い方: (cd bff && npm run build) && (cd web && npm run build) のあと node note1017.mjs <出力先（vault の外）>
import { chromium } from 'playwright'
import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseKanbanBoard, parseKanbanTicket } from '../../bff/dist/kanban.js'
import { syntheticNote } from '../../bff/dist/notes.js'

const here = path.dirname(fileURLToPath(import.meta.url))
const out = process.argv[2] || '/tmp/note1017',
  dist = process.env.DIST || path.join(here, '../../web/dist'),
  port = Number(process.env.PORT || 8818)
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
  B = `${V}note-preview-b.md`,
  LONG = `${V}note-preview-long.md`
const hashOf = (p) => `#note/${encodeURIComponent(p)}`
const card = (id, title) => `- [ ] [[Tickets/${id}|${id}: ${title}]] #ticket priority::medium assignee::claude-opus`
const boardText = ['## Ready', '', card('BOXP-90001', '合成の票'), ''].join('\n')
const ticket90001 = `---\nid: BOXP-90001\nstatus: ready\npriority: medium\nassignee: claude-opus\nrepo: boxp/arch\n---\n\n# BOXP-90001: 合成の票\n\n## Summary\n\n比べた結果は [[${V}note-preview-b|合成のノート B]] にあります。\n\n## Notes\n\n${Array.from({ length: 20 }, (_, i) => `- 合成のメモ ${i + 1}`).join('\n')}\n`
const notice = {
  eventId: 'event-1017-note',
  source: 'task-board-report',
  title: '合成の通知（BOXP-1017 段 2 検証）',
  body: [
    `比べたノートは [[${V}note-preview-a|合成のノート A]]、長いノートは [[${V}note-preview-long]]。`,
    `票 BOXP-90001。無いノート [[${V}missing|無いノート]]、読めないノート [[${V}down|読めないノート]]。`,
    `図 [[${V}board.canvas]]。`,
    ...Array.from({ length: 25 }, (_, i) => `- 本文の行 ${i + 1}`),
  ].join('\n\n'),
  receivedAt: new Date(Date.now() - 60000).toISOString(),
}

const browser = await chromium.launch({ ...(process.env.CHROME ? { executablePath: process.env.CHROME } : {}), args: ['--no-sandbox', '--use-gl=swiftshader', '--enable-unsafe-swiftshader'] })
const results = {},
  failures = [],
  external = [],
  noteRequests = []
const base = `http://localhost:${port}/kohako/home.html?acting=0&face=static&daypart=day`
async function newPage(viewport, mobile, { notesEnabled = true } = {}) {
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
    if (p === 'notifications') return json(200, { items: [notice], unread: 1 })
    if (p === 'board') return json(200, { state: 'ok', fetchedAt: new Date().toISOString(), board: parseKanbanBoard(boardText), writable: false })
    if (p === 'board/tickets/BOXP-90001') return json(200, { state: 'ok', fetchedAt: new Date().toISOString(), ticket: parseKanbanTicket('BOXP-90001', ticket90001) })
    if (p === 'notes/status') return json(200, { enabled: notesEnabled })
    if (p === 'notes') {
      let body = null
      try {
        body = JSON.parse(req.postData() ?? '')
      } catch {}
      noteRequests.push({ method: req.method(), url: u.pathname + u.search, type: req.headers()['content-type'], path: body?.path })
      if (req.method() !== 'POST' || u.search) return json(400, { error: 'invalid' })
      if (body?.path === `${V}down.md`) return json(503, { error: 'note_unavailable' })
      const n = syntheticNote(body?.path ?? '')
      return n ? json(200, { schema: 'kohako-note/v1', state: 'ok', fetchedAt: new Date().toISOString(), note: n }) : json(404, { error: 'not_found' })
    }
    return json(200, {})
  })
  return { ctx, page }
}
const state = (page) =>
  page.evaluate(() => {
    const q = (s) => document.querySelector(s)
    return {
      hash: location.hash,
      preview: !q('#note-preview').hidden,
      board: !q('#board').hidden,
      pane: !q('#board-ticket').hidden,
      inbox: !q('#inbox').hidden,
      title: q('#note-preview-title').textContent,
      path: q('#note-preview-path').textContent,
      back: q('#note-preview-back').hidden ? null : q('#note-preview-back').textContent,
      ticketBack: q('#board-ticket-back').hidden ? null : q('#board-ticket-back').textContent,
      obsidian: q('#note-preview-obsidian').getAttribute('href'),
      text: q('#note-preview-body').textContent,
      alert: q('#note-preview-body [role=alert]')?.textContent ?? null,
      reload: !q('#note-preview-reload').hidden,
      toc: !q('#note-preview-toc-open').hidden,
      props: q('#note-preview-body .np-props summary')?.textContent ?? null,
      tables: document.querySelectorAll('#note-preview-body table').length,
      scroll: q('#note-preview-body').scrollTop,
      detail: q('#inbox-detail .detail-title')?.textContent ?? null,
      draft: q('#inbox-detail textarea')?.value ?? null,
      inboxScroll: q('#inbox').scrollTop,
      ticketId: q('#board-ticket-body .bt-id')?.textContent ?? null,
    }
  })
const waitNote = (page, title) =>
  page.waitForFunction((t) => !document.querySelector('#note-preview').hidden && document.querySelector('#note-preview-title').textContent === t && !document.querySelector('#note-preview-body').textContent.includes('読み込み中'), title, { timeout: 10000 })
const waitInbox = (page) => page.waitForFunction(() => document.querySelector('#note-preview').hidden && document.querySelector('#board').hidden && !document.querySelector('#inbox').hidden, null, { timeout: 5000 })

for (const [device, viewport, mobile] of [['pc', { width: 1440, height: 900 }, false], ['phone', { width: 390, height: 844 }, true]]) {
  const checks = (results[device] = {})
  const check = (name, ok, detail) => {
    checks[name] = ok ? 'PASS' : `FAIL ${JSON.stringify(detail ?? '')}`
    if (!ok) failures.push(`${device}: ${name}`)
  }
  const shot = async (page, name) => {
    await page.waitForTimeout(400)
    await page.screenshot({ path: path.join(out, `${device}-${name}.png`) })
  }
  const n0 = noteRequests.length
  const { ctx, page } = await newPage(viewport, mobile)
  const openInbox = async () => {
    await page.click('#inbox-open')
    await page.locator('#inbox-list .inbox-row').first().click()
    await page.waitForFunction(() => document.querySelectorAll('#inbox-detail a.home-link.home-note').length >= 4, null, { timeout: 10000 })
  }
  try {
    await page.goto(base)
    await page.waitForFunction(() => !document.querySelector('#inbox-open').hidden && !document.querySelector('#board-open').hidden, null, { timeout: 30000 })
    await openInbox()
    const links = await page.locator('#inbox-detail .note-link').evaluateAll((ws) => ws.map((w) => [...w.children].map((a) => ({ cls: a.className, href: a.getAttribute('href'), text: a.textContent, target: a.target, title: a.title }))))
    const la = links.find((l) => l[0].href === '#note/Projects%2Fkohako-home%2Fverify%2Fnote-preview-a.md')
    check('note-link-2-parts', la?.length === 2 && la[0].cls === 'home-link home-note' && la[0].text === '合成のノート A' && la[0].title === `家の中で開く: ${'Projects/kohako-home/verify/note-preview-a.md'}` && la[1].cls === 'note-alt' && la[1].text === 'Obsidianで開く' && la[1].href === 'obsidian://open?vault=BOXP&file=Projects%2Fkohako-home%2Fverify%2Fnote-preview-a.md' && !la[0].target && !la[1].target, la)
    const lt = links.find((l) => l[0].href === '#board/BOXP-90001')
    check('ticket-link-2-parts', lt?.length === 2 && lt[0].cls === 'home-link home-ticket' && lt[1].text === 'Obsidianで開く', lt)
    const lc = links.find((l) => l[0].text === 'board.canvas')
    check('canvas-obsidian-only', lc?.length === 1 && lc[0].cls === 'obsidian-note' && lc[0].href.startsWith('obsidian://'), lc)
    check('no-github-anywhere', !(await page.content()).includes('github.com/boxp/obsidian-vault') && !(await page.locator('text=GitHubで見る').count()))
    check('no-note-fetch-before-click', noteRequests.length === n0, noteRequests.slice(n0))
    await page.fill('#inbox-detail textarea', 'A の見えるフォルダで')
    await page.evaluate(() => (document.querySelector('#inbox').scrollTop = 140))
    const before = await state(page)
    await shot(page, '0-inbox')
    // 1: 通知の中のノート A
    const len0 = await page.evaluate(() => history.length)
    await page.locator('#inbox-detail a.home-link.home-note', { hasText: '合成のノート A' }).click()
    await waitNote(page, 'note-preview-a')
    let s = await state(page)
    check('1-opens-preview', s.preview && !s.inbox && s.hash === hashOf(A) && s.path === A, s)
    check('1-head', s.back === '受信箱へ戻る' && s.obsidian === 'obsidian://open?vault=BOXP&file=Projects%2Fkohako-home%2Fverify%2Fnote-preview-a.md', s)
    check('1-body-table-toc', s.text.includes('合成のノート A') && s.tables === 1 && s.toc && s.reload, s)
    check('1-pushes-one-entry', (await page.evaluate(() => history.length)) === len0 + 1)
    const req = noteRequests.at(-1)
    check('1-post-body-no-path-in-url', req?.method === 'POST' && req.url === '/kohako/api/v1/notes' && /^application\/json/.test(req.type) && req.path === A, req)
    check('1-not-stored', await page.evaluate(() => !JSON.stringify({ ...localStorage, ...sessionStorage }).includes('合成のノート A は') && !JSON.stringify({ ...localStorage }).includes('比べた表')))
    await shot(page, '1-note-a')
    // 2: ノートの中の票
    await page.locator('#note-preview-body a.home-link.home-ticket[href="#board/BOXP-90001"]').click()
    await page.waitForFunction(() => document.querySelector('#board-ticket-body .bt-id')?.textContent.startsWith('BOXP-90001'), null, { timeout: 10000 })
    s = await state(page)
    check('2-ticket-from-note', !s.preview && s.board && s.pane && s.ticketBack === '前のノートへ戻る' && s.hash === '#board/BOXP-90001', s)
    await shot(page, '2-ticket')
    // 3: 票の中のノート B（盤の上に重なる）
    await page.locator('#board-ticket-body a.home-link.home-note', { hasText: '合成のノート B' }).click()
    await waitNote(page, 'note-preview-b')
    s = await state(page)
    check('3-note-over-board', s.preview && s.board && s.back === 'BOXP-90001 へ戻る' && s.props === 'プロパティ 2 件', s)
    await shot(page, '3-note-b-over-board')
    // 4: ‹ BOXP-90001 へ戻る
    await page.click('#note-preview-back')
    await page.waitForFunction(() => document.querySelector('#note-preview').hidden && !document.querySelector('#board-ticket').hidden, null, { timeout: 5000 })
    s = await state(page)
    check('4-back-to-ticket', s.board && s.pane && s.ticketBack === '前のノートへ戻る' && s.hash === '#board/BOXP-90001', s)
    // 5: ブラウザーの戻る → ノート A
    await page.goBack()
    await waitNote(page, 'note-preview-a')
    s = await state(page)
    check('5-browser-back-to-note', s.preview && s.back === '受信箱へ戻る' && s.hash === hashOf(A), s)
    // 6: × → 受信箱（通知・書きかけ・送り位置そのまま）
    await page.click('#note-preview-close')
    await waitInbox(page)
    s = await state(page)
    check('6-x-returns-to-inbox', s.hash === '' && s.detail === before.detail && s.draft === 'A の見えるフォルダで' && Math.abs(s.inboxScroll - before.inboxScroll) <= 2, { s, before })
    await shot(page, '6-back-inbox')
    // 7: ノート → ノート、送り位置を戻す、Esc で受信箱
    await page.locator('#inbox-detail a.home-link.home-note', { hasText: 'note-preview-long' }).click()
    await waitNote(page, 'note-preview-long')
    // 目次で 5 番目の見出しへ
    await page.click('#note-preview-toc-open')
    await page.locator('#note-preview-toc button', { hasText: '合成の見出し 5' }).click()
    await page.waitForTimeout(200)
    const headTop = await page.evaluate(() => {
      const h = [...document.querySelectorAll('#note-preview-body h3,#note-preview-body h4')].find((x) => x.textContent === '合成の見出し 5'),
        b = document.querySelector('#note-preview-body')
      return Math.round(h.getBoundingClientRect().top - b.getBoundingClientRect().top)
    })
    s = await state(page)
    check('7-toc-jumps', s.scroll > 200 && headTop >= -2 && headTop <= 40 && (await page.locator('#note-preview-toc').isHidden()), { scroll: s.scroll, headTop })
    if (mobile) await shot(page, '7-long-toc')
    // 読み直す: 版が同じなら描き直さない（送り位置と要素がそのまま）
    await page.evaluate(() => (document.querySelector('#note-preview-body .np-md').dataset.mark = '1'))
    const scrollBefore = s.scroll
    await page.click('#note-preview-reload')
    await page.waitForTimeout(400)
    s = await state(page)
    check('7-reload-same-version-keeps', (await page.locator('#note-preview-body .np-md[data-mark="1"]').count()) === 1 && Math.abs(s.scroll - scrollBefore) <= 2, { s: s.scroll, scrollBefore })
    await page.keyboard.press('Escape')
    await waitInbox(page)
    check('7-esc-returns-to-inbox', true)
    // ノート → ノート（A の中の B）と、戻った時の送り位置
    await page.locator('#inbox-detail a.home-link.home-note', { hasText: '合成のノート A' }).click()
    await waitNote(page, 'note-preview-a')
    await page.setViewportSize({ width: viewport.width, height: 300 })
    await page.evaluate(() => (document.querySelector('#note-preview-body').scrollTop = 60))
    // 押す前に Playwright がリンクを見える所へ送るので、押した瞬間の位置を覚える。
    await page.evaluate(() => document.addEventListener('click', () => (window.__clickScroll = document.querySelector('#note-preview-body').scrollTop), { capture: true, once: true }))
    await page.locator('#note-preview-body a.home-link.home-note', { hasText: '合成のノート B' }).click()
    const aScroll = await page.evaluate(() => window.__clickScroll)
    await waitNote(page, 'note-preview-b')
    s = await state(page)
    check('8-note-to-note-back-label', s.back === '前のノートへ戻る', s)
    await page.click('#note-preview-back')
    await waitNote(page, 'note-preview-a')
    await page.waitForTimeout(300)
    s = await state(page)
    check('8-prev-note-scroll-restored', aScroll > 0 && Math.abs(s.scroll - aScroll) <= 2, { aScroll, after: s.scroll })
    await page.setViewportSize(viewport)
    await page.click('#note-preview-close')
    await waitInbox(page)
    // 失敗時の表示
    await page.locator('#inbox-detail a.home-link.home-note', { hasText: '無いノート' }).click()
    await page.waitForFunction(() => document.querySelector('#note-preview-body [role=alert]'), null, { timeout: 5000 })
    s = await state(page)
    check('9-not-found', s.alert.startsWith('ノートが見つかりませんでした') && s.text.includes('Obsidian が vault の中から探して開ける場合があります') && s.obsidian.includes('missing.md') && s.back === '受信箱へ戻る', s)
    await shot(page, '9-not-found')
    await page.click('#note-preview-close')
    await waitInbox(page)
    await page.locator('#inbox-detail a.home-link.home-note', { hasText: '読めないノート' }).click()
    await page.waitForFunction(() => document.querySelector('#note-preview-body [role=alert]'), null, { timeout: 5000 })
    s = await state(page)
    check('9-unavailable-retry', s.alert === 'ノートを取得できませんでした' && s.reload, s)
    await page.click('#note-preview-close')
    await waitInbox(page)
    // 設定を Obsidianで開く に: 名前は Obsidian、横は 家で見る
    await page.click('#inbox-close')
    await page.click('#settings-open')
    await page.selectOption('#pref-note-open', 'obsidian')
    await page.click('#settings-close')
    await page.click('#inbox-open')
    await page.waitForFunction(() => document.querySelectorAll('#inbox-detail .note-link').length >= 4, null, { timeout: 10000 })
    const swapped = await page.locator('#inbox-detail .note-link').evaluateAll((ws) => ws.map((w) => [...w.children].map((a) => ({ cls: a.className, href: a.getAttribute('href'), text: a.textContent }))))
    const sa = swapped.find((l) => l[0].text === '合成のノート A')
    check('10-setting-obsidian-swaps', sa?.length === 2 && sa[0].cls === 'obsidian-note' && sa[0].href.startsWith('obsidian://') && sa[1].cls === 'note-alt home-alt' && sa[1].text === '家で見る' && sa[1].href === hashOf(A).replace(/%2F/g, '%2F'), sa)
    await shot(page, '10-setting-obsidian')
    await page.locator('#inbox-detail a.home-alt', { hasText: '家で見る' }).first().click()
    await page.waitForFunction(() => !document.querySelector('#note-preview').hidden, null, { timeout: 5000 })
    check('10-home-button-opens', (await state(page)).back === '受信箱へ戻る')
    await page.click('#note-preview-close')
    await waitInbox(page)
    const saved = await page.evaluate(() => Object.values(localStorage).find((v) => v.includes('noteTarget')))
    check('10-saved-new-key', !!saved && JSON.parse(saved).noteTarget === 'obsidian' && !('noteOpen' in JSON.parse(saved)), saved)
    // 狭い画面: 頭の 3 部品が 1 行
    if (mobile) {
      await page.setViewportSize({ width: 320, height: 700 })
      await page.goto(`${base}${hashOf(A)}`)
      await waitNote(page, 'note-preview-a')
      await page.evaluate(() => {
        const b = document.querySelector('#note-preview-back')
        b.hidden = false
        b.textContent = 'BOXP-90001 へ戻る'
      })
      const boxes = await page.evaluate(() => ['#note-preview-back', '#note-preview-obsidian', '#note-preview-close'].map((q) => { const r = document.querySelector(q).getBoundingClientRect(); return { top: Math.round(r.top), bottom: Math.round(r.bottom), left: Math.round(r.left), right: Math.round(r.right) } }))
      check('320px-head-one-line', boxes.every((b) => b.top < boxes[0].bottom && b.bottom > boxes[0].top) && boxes[0].right <= boxes[1].left && boxes[1].right <= boxes[2].left && boxes[2].right <= 320 && boxes[0].bottom - boxes[0].top <= 48, boxes)
      const wide = await page.evaluate(() => document.documentElement.scrollWidth <= 320)
      check('320px-no-page-overflow', wide)
      await shot(page, '11-320px')
      await page.setViewportSize(viewport)
    }
  } catch (e) {
    failures.push(`${device}: error ${e.message}`)
    await shot(page, 'error').catch(() => {})
  }
  await ctx.close()
  // 直接開いた時: ‹ なし、× で部屋へ
  {
    const { ctx, page } = await newPage(viewport, mobile)
    await page.goto(`${base}${hashOf(B)}`)
    await waitNote(page, 'note-preview-b')
    let s = await state(page)
    check('direct-no-back', s.back === null && s.preview, s)
    await page.click('#note-preview-close')
    await page.waitForTimeout(200)
    s = await state(page)
    check('direct-x-to-room', !s.preview && !s.board && !s.inbox && s.hash === '' && s.text === '', s)
    // 壊れた #note/ は開かない
    await page.goto(`${base}#note/..%2Fsecret.md`)
    await page.waitForTimeout(800)
    s = await state(page)
    check('bad-hash-not-opened', !s.preview, s)
    await ctx.close()
  }
  // ノートが使えない: ノートは Obsidian だけ、票は家の中
  {
    const { ctx, page } = await newPage(viewport, mobile, { notesEnabled: false })
    await page.goto(base)
    await page.waitForFunction(() => !document.querySelector('#inbox-open').hidden && !document.querySelector('#board-open').hidden, null, { timeout: 30000 })
    await page.waitForTimeout(500)
    await page.click('#inbox-open')
    await page.locator('#inbox-list .inbox-row').first().click()
    await page.waitForFunction(() => document.querySelectorAll('#inbox-detail .note-link').length >= 4, null, { timeout: 10000 })
    const ls = await page.locator('#inbox-detail .note-link').evaluateAll((ws) => ws.map((w) => [...w.children].map((a) => ({ cls: a.className, href: a.getAttribute('href') }))))
    const na = ls.find((l) => l[0].href.includes('note-preview-a'))
    // ノートが使えない間（読み取り口が未設定など）は、段 2 以前の今の形（Obsidian ＋ GitHubで見る）を残す。票は盤が使えるので家の中（GitHub なし）
    const lt2 = ls.find((l) => l[0].href === '#board/BOXP-90001')
    check(
      'notes-disabled-keeps-github',
      na?.length === 2 && na[0].cls === 'obsidian-note' && na[1].href?.startsWith('https://github.com/boxp/obsidian-vault/blob/main/') && lt2?.length === 2 && lt2[1].href.startsWith('obsidian://'),
      ls,
    )
    await shot(page, '12-notes-disabled')
    await ctx.close()
  }
}
await browser.close()
server.close()
const summary = { results, failures, external: [...new Set(external)], noteRequests: noteRequests.map(({ method, url }) => `${method} ${url}`) }
fs.writeFileSync(path.join(out, 'result.json'), JSON.stringify(summary, null, 2))
console.log(JSON.stringify(summary, null, 2))
process.exit(failures.length ? 1 : 0)
