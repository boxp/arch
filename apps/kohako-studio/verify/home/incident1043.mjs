// BOXP-1043: 家の Incident Board（閲覧のみ）を実ブラウザーで確かめる。
// BFF は page.route で完全にモックし、障害は bff の合成（INC-90xx）、盤と票は合成（BOXP-9xxxx）だけ。実在の障害・本番は使わない。
// 期待値は vault Projects/kohako-home/incident-board-spec.md（切替・一覧・詳細・リンクの行き先・戻り方の表）から。
// 使い方: (cd bff && npm run build) && (cd web && npm run build) のあと
//   DIST=<web/dist> node incident1043.mjs <出力先（vault の外）>
import { chromium } from 'playwright'
import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseKanbanBoard, parseKanbanTicket } from '../../bff/dist/kanban.js'
import { syntheticIncidents } from '../../bff/dist/incidents.js'

const here = path.dirname(fileURLToPath(import.meta.url))
const out = process.argv[2] || '/tmp/incident1043',
  dist = process.env.DIST || path.join(here, '../../web/dist'),
  port = Number(process.env.PORT || 8843)
fs.mkdirSync(out, { recursive: true })
const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json', '.png': 'image/png', '.svg': 'image/svg+xml', '.wasm': 'application/wasm' }
const server = http
  .createServer((req, res) => {
    let p
    try {
      p = decodeURIComponent(new URL(req.url, 'http://localhost').pathname).replace(/^\/kohako\/?/, '') || 'home.html'
    } catch {
      res.writeHead(400)
      return res.end()
    }
    fs.readFile(path.join(dist, path.normalize(p).replace(/^(\.\.[/\\])+/, '')), (err, data) => {
      if (err) {
        res.writeHead(404)
        return res.end()
      }
      res.writeHead(200, { 'content-type': types[path.extname(p)] || 'application/octet-stream' })
      res.end(data)
    })
  })
  .listen(port, '127.0.0.1')

const card = (id, title) => `- [ ] [[Tickets/${id}|${id}: ${title}]] #ticket priority::medium assignee::claude-opus repo::boxp/arch`
const boardText = ['## Ready', '', card('BOXP-90011', '見本の再発防止'), card('BOXP-90001', '合成の票'), '', '## Done', '', '', '***', '', '## Archive', ''].join('\n')
const ticketText = (id, body) =>
  `---\nid: ${id}\nstatus: ready\npriority: medium\nassignee: claude-opus\nrepo: boxp/arch\n---\n\n# ${id}: 合成の票\n\n## Summary\n\n${body}\n\n## Notes\n\n- 合成のメモ\n`
const tickets = { 'BOXP-90011': ticketText('BOXP-90011', '元の障害は INC-9003 です。'), 'BOXP-90001': ticketText('BOXP-90001', '合成。') }
const notice = {
  eventId: 'event-1043-A',
  source: 'task-board-report',
  title: '合成の通知（BOXP-1043 検証）',
  body: ['障害 INC-9003 を起票しました。', '盤: [[Incidents/Incident Board]]。', ...Array.from({ length: 10 }, (_, i) => `- 本文の行 ${i + 1}`)].join('\n\n'),
  receivedAt: new Date(Date.now() - 60000).toISOString(),
}
const incidents = syntheticIncidents(Date.now)

const browser = await chromium.launch({ ...(process.env.CHROME ? { executablePath: process.env.CHROME } : {}), args: ['--no-sandbox', '--use-gl=swiftshader', '--enable-unsafe-swiftshader'] })
const results = {},
  failures = [],
  external = [],
  writes = []
const base = `http://localhost:${port}/kohako/home.html?acting=0&face=static&daypart=day`
async function newPage(viewport, mobile, { disabled = false } = {}) {
  const ctx = await browser.newContext({ viewport, isMobile: mobile, hasTouch: mobile, serviceWorkers: 'block' }),
    page = await ctx.newPage()
  page.on('request', (req) => {
    const u = new URL(req.url())
    if (/^https?:$/.test(u.protocol) && u.origin !== `http://localhost:${port}`) external.push(req.url())
  })
  await page.route((u) => /^https?:$/.test(u.protocol) && u.origin !== `http://localhost:${port}`, (route) => route.abort())
  await page.route('**/kohako/api/v1/**', async (route) => {
    const req = route.request(),
      p = new URL(req.url()).pathname.split('/v1/')[1],
      json = (status, data) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(data) })
    if (p.startsWith('incidents') && req.method() !== 'GET') writes.push(`${req.method()} ${p}`)
    if (p === 'me') return json(200, { authenticated: true })
    if (p === 'conversation') return json(200, { enabled: true, stt: false })
    if (p === 'status') return json(200, { schema: 'kohako-home-status/v1', quota: { state: 'ok', pools: [] }, tasks: { state: 'ok', inProgress: { total: 0, complete: true, byAgent: [], conflicts: [] } } })
    if (p === 'notifications') return json(200, { items: [notice], unread: 1 })
    if (p === 'notes/status') return json(200, { enabled: true })
    if (p === 'board') return json(200, { state: 'ok', fetchedAt: new Date().toISOString(), board: parseKanbanBoard(boardText), writable: false })
    const t = /^board\/tickets\/(BOXP-\d+)$/.exec(p)
    if (t) return tickets[t[1]] ? json(200, { state: 'ok', fetchedAt: new Date().toISOString(), ticket: parseKanbanTicket(t[1], tickets[t[1]]) }) : json(404, { error: 'not_found' })
    if (p === 'incidents') {
      if (disabled) return json(503, { error: 'incidents_disabled' })
      return json(200, { schema: 'kohako-incidents/v1', ...(await incidents.list()) })
    }
    const i = /^incidents\/(INC-\d+)$/.exec(p)
    if (i) {
      const r = await incidents.incident(i[1])
      return r.state === 'ok' ? json(200, { schema: 'kohako-incident/v1', ...r }) : json(404, { error: 'not_found' })
    }
    return json(200, {})
  })
  return { ctx, page }
}
const state = (page) =>
  page.evaluate(() => {
    const q = (s) => document.querySelector(s)
    const vis = (s) => !!q(s) && q(s).getClientRects().length > 0
    return {
      hash: location.hash,
      board: !q('#board').hidden,
      incident: !q('#incident').hidden,
      inbox: !q('#inbox').hidden,
      pane: vis('#board-ticket'),
      detail: vis('#incident-detail'),
      list: vis('#incident-list'),
      head: vis('#incident .board-head'),
      incBack: vis('#incident-back') ? q('#incident-back').textContent : null,
      boardBack: vis('#board-ticket-back') ? q('#board-ticket-back').textContent : null,
      obsidian: vis('#incident-obsidian') ? q('#incident-obsidian').getAttribute('href') : null,
      detailId: q('#incident-detail-body .ihead')?.textContent ?? null,
      detailScroll: q('#incident-detail-body')?.scrollTop ?? 0,
      ticketId: q('#board-ticket-body .bt-id')?.textContent ?? null,
      hist: history.length,
      boardOpen: document.body.classList.contains('board-open'),
      entryExpanded: q('#board-open').getAttribute('aria-expanded'),
    }
  })
const waitDetail = (page, id) => page.waitForFunction((x) => document.querySelector('#incident-detail-body .ihead')?.textContent.startsWith(x) && document.querySelector('#incident-detail-body .bt-section'), id, { timeout: 10000 })
const waitTicket = (page, id) => page.waitForFunction((x) => document.querySelector('#board-ticket-body .bt-id')?.textContent.startsWith(x) && document.querySelector('#board-ticket-body .bt-section'), id, { timeout: 10000 })

for (const [device, viewport, mobile] of [['pc', { width: 1440, height: 900 }, false], ['phone', { width: 390, height: 844 }, true]]) {
  const res = (results[device] = { checks: {} })
  const check = (name, ok, detail) => {
    res.checks[name] = ok ? 'PASS' : `FAIL ${JSON.stringify(detail ?? '')}`
    if (!ok) failures.push(`${device}: ${name}`)
  }
  const shot = async (page, name) => {
    await page.waitForTimeout(350)
    await page.screenshot({ path: path.join(out, `${device}-${name}.png`) })
  }
  const { ctx, page } = await newPage(viewport, mobile)
  try {
    await page.goto(base)
    await page.waitForFunction(() => !document.querySelector('#board-open').hidden, null, { timeout: 30000 })
    // 入口: 盤は今までどおり Task Board。切替と件数
    await page.click('#board-open')
    await page.waitForSelector('.bcard.ticket[data-id="BOXP-90011"]', { timeout: 10000 })
    await page.waitForFunction(() => !document.querySelector('#board .board-switch').hidden && document.querySelector('#board .bs-count').textContent === '1', null, { timeout: 10000 })
    const sw = await page.evaluate(() => {
      const s = document.querySelector('#board .board-switch'),
        vis = (e) => e.getClientRects().length > 0 && getComputedStyle(e).display !== 'none'
      return { labels: [...s.querySelectorAll('button')].map((b) => [...b.querySelectorAll('span')].filter(vis).map((x) => x.textContent).join(' ').trim()), pressed: [...s.querySelectorAll('button')].map((b) => b.getAttribute('aria-pressed')) }
    })
    check('entry-task-board-first', (await state(page)).hash === '#board' && sw.pressed[0] === 'true', sw)
    check('switch-labels', mobile ? sw.labels[0] === 'Task' && sw.labels[1] === 'Incident 1' : sw.labels[0] === 'Task Board' && sw.labels[1] === 'Incident Board 1', sw)
    await shot(page, '0-task')
    // 切替（積まない）
    let s0 = await state(page)
    await page.click('#board [data-board-switch="incident"]')
    await page.waitForSelector('#incident .irow', { timeout: 10000 })
    let s = await state(page)
    check('switch-to-incident', s.hash === '#incident' && s.incident && !s.board && s.hist === s0.hist, s)
    const listInfo = await page.evaluate(() => ({
      groups: [...document.querySelectorAll('#incident-list .igroup')].map((g) => [g.querySelector('h3').firstChild.textContent.trim(), [...g.querySelectorAll('.irow')].map((r) => r.dataset.id)]),
      more: document.querySelector('#incident-list .bcol-more')?.textContent ?? null,
      followMeta: document.querySelector('.irow[data-id="INC-9002"] .irow-meta')?.textContent ?? null,
      writeControls: document.querySelectorAll('#incident textarea, #incident form, #incident select').length,
      readonly: document.querySelector('#incident .btag.readonly')?.textContent ?? null,
    }))
    check('list-groups-order', JSON.stringify(listInfo.groups) === JSON.stringify([['対応中', ['INC-9003']], ['Follow-up', ['INC-9002']], ['Resolved', ['INC-9001', 'INC-9004']]]), listInfo.groups)
    check('resolved-more', listInfo.more === 'さらに 1 件表示', listInfo.more)
    check('followup-meta', listInfo.followMeta?.includes('影響の解消を確認 11/30 10:00') && listInfo.followMeta.includes('再発防止 残り 1 件 · 次の期限 12/10'), listInfo.followMeta)
    check('read-only', listInfo.writeControls === 0 && listInfo.readonly === '閲覧のみ', listInfo)
    await shot(page, '1-list')
    // 一覧の行 → 詳細
    s0 = await state(page)
    await page.click('.irow[data-id="INC-9003"]')
    await waitDetail(page, 'INC-9003')
    s = await state(page)
    check('row-opens-detail', s.hash === '#incident/INC-9003' && s.detail && s.obsidian === 'obsidian://open?vault=BOXP&file=Incidents%2FTickets%2FINC-9003.md', s)
    if (mobile) check('phone-row-pushes-and-back-to-list', s.hist === s0.hist + 1 && s.incBack === '一覧へ戻る' && !s.list && !s.head, s)
    else check('pc-row-no-push-no-back', s.hist === s0.hist && s.incBack === null && s.list, s)
    const det = await page.evaluate(() => ({
      current: !!document.querySelector('#incident-detail-body .icurrent'),
      times: [...document.querySelectorAll('#incident-detail-body .itimes dt')].map((d) => d.textContent),
      toc: [...document.querySelectorAll('#incident-toc li button')].map((b) => b.textContent),
      width: Math.round(document.querySelector('#incident-detail').getBoundingClientRect().width),
      text: Math.round(document.querySelector('#incident-detail-body .bt-section .md').getBoundingClientRect().width),
      font: getComputedStyle(document.querySelector('#incident-detail-body .bt-section .md')).fontSize,
      checkboxesEnabled: [...document.querySelectorAll('#incident-detail-body input[type=checkbox]')].filter((c) => !c.disabled).length,
    }))
    res.detail = det
    check('detail-current-status-and-times', det.current && det.times.join(',') === '開始,検知,緩和,影響の解消を確認,解決,担当', det)
    check('detail-toc', det.toc.includes('Timeline') && det.toc.some((t) => t.startsWith('Notes（30）')), det.toc)
    check('detail-wide', mobile ? det.width >= 350 : det.width >= 900 && det.text <= 700, det)
    check('checkboxes-not-clickable', det.checkboxesEnabled === 0, det)
    await shot(page, '2-detail')
    // 節へ飛ぶ
    if (mobile) {
      await page.click('#incident-toc-open')
      await shot(page, '3-toc')
    }
    await page.locator('#incident-toc li button', { hasText: 'Follow-up Tasks' }).click()
    await page.waitForTimeout(300)
    const scrolled = (await state(page)).detailScroll
    check('toc-jumps', scrolled > 0 && (!mobile || !(await page.evaluate(() => document.querySelector('#incident-detail').classList.contains('toc-open')))), scrolled)
    // 障害 → 票（INC-9003 へ戻る）
    s0 = await state(page)
    await page.locator('#incident-detail-body a.home-link[href="#board/BOXP-90011"]').click()
    await waitTicket(page, 'BOXP-90011')
    s = await state(page)
    check('incident-to-ticket', s.hash === '#board/BOXP-90011' && s.board && !s.incident && s.boardBack === 'INC-9003 へ戻る' && s.hist === s0.hist + 1, s)
    await shot(page, '4-ticket')
    // 票 → 障害（BOXP-90011 へ戻る）→ 戻る操作
    await page.locator('#board-ticket-body a.home-link[href="#incident/INC-9003"]').click()
    await waitDetail(page, 'INC-9003')
    s = await state(page)
    check('ticket-to-incident', s.hash === '#incident/INC-9003' && s.incBack === 'BOXP-90011 へ戻る', s)
    await page.goBack()
    await waitTicket(page, 'BOXP-90011')
    s = await state(page)
    check('browser-back-to-ticket', s.hash === '#board/BOXP-90011' && s.boardBack === 'INC-9003 へ戻る', s)
    // ‹ INC-9003 へ戻る（同じ送り位置）
    await page.click('#board-ticket-back')
    await waitDetail(page, 'INC-9003')
    await page.waitForTimeout(300)
    s = await state(page)
    check('back-to-incident-same-scroll', s.hash === '#incident/INC-9003' && Math.abs(s.detailScroll - scrolled) <= 2 && s.incBack === (mobile ? '一覧へ戻る' : null), { s, scrolled })
    if (mobile) {
      await page.click('#incident-back')
      await page.waitForFunction(() => location.hash === '#incident' && document.querySelector('#incident-detail').hidden, null, { timeout: 5000 })
      s = await state(page)
      check('phone-back-to-list', s.list && !s.detail && s.head, s)
    } else {
      await page.click('#incident-detail-close')
      await page.waitForFunction(() => location.hash === '#incident' && document.querySelector('#incident-detail').hidden, null, { timeout: 5000 })
      check('pc-x-closes-to-list', (await state(page)).list)
    }
    // 切替で Task Board へ（積まない）
    s0 = await state(page)
    await page.click('#incident [data-board-switch="task"]')
    await page.waitForFunction(() => location.hash === '#board' && !document.querySelector('#board').hidden, null, { timeout: 5000 })
    s = await state(page)
    check('switch-back-to-task', !s.incident && s.hist === s0.hist, s)
    // 部屋へ
    await page.click('#board-close')
    await page.waitForFunction(() => document.querySelector('#board').hidden && document.querySelector('#incident').hidden, null, { timeout: 5000 })
    // 通知の INC リンク → 障害の詳細（受信箱へ戻る）→ × で受信箱
    await page.click('#inbox-open')
    await page.locator('#inbox-list .inbox-row').first().click()
    await page.waitForSelector('#inbox-detail a.home-link[href="#incident/INC-9003"]', { timeout: 10000 })
    const nl = await page.evaluate(() => ({
      inc: [...document.querySelectorAll('#inbox-detail a.home-link')].map((a) => a.getAttribute('href')),
    }))
    check('notice-links', nl.inc.includes('#incident/INC-9003') && nl.inc.includes('#incident'), nl)
    await page.fill('#inbox-detail textarea', '書きかけ')
    await page.locator('#inbox-detail a.home-link[href="#incident/INC-9003"]').click()
    await waitDetail(page, 'INC-9003')
    s = await state(page)
    check('notice-opens-incident', s.incBack === '受信箱へ戻る' && !s.inbox && s.incident, s)
    await shot(page, '5-from-notice')
    await page.click('#incident-detail-close')
    await page.waitForFunction(() => document.querySelector('#incident').hidden && !document.querySelector('#inbox').hidden, null, { timeout: 5000 })
    s = await state(page)
    check('x-back-to-inbox-with-draft', s.hash === '' && (await page.inputValue('#inbox-detail textarea')) === '書きかけ', s)
    check('x-back-clears-open-state', !s.boardOpen && s.entryExpanded === 'false', s)
    if (!mobile) {
      // PC: 通知の盤リンク → 一覧の行 → × は一覧へ（受信箱まで戻らない）
      await page.locator('#inbox-detail a.home-link[href="#incident"]').click()
      await page.waitForSelector('#incident-list .irow[data-id="INC-9002"]', { timeout: 10000 })
      await page.click('#incident-list .irow[data-id="INC-9002"]')
      await waitDetail(page, 'INC-9002')
      await page.click('#incident-detail-close')
      await page.waitForFunction(() => document.querySelector('#incident-detail').hidden, null, { timeout: 5000 })
      s = await state(page)
      check('pc-notice-list-row-x-to-list', s.hash === '#incident' && s.incident && s.list && !s.inbox, s)
      await page.click('#incident-close')
      await page.waitForFunction(() => document.querySelector('#incident').hidden, null, { timeout: 5000 })
      s = await state(page)
      check('pc-notice-list-close-to-inbox', s.hash === '' && !s.boardOpen && s.entryExpanded === 'false', s)
    }
    // 直接開く（再読み込み）: ‹ なし、× で一覧。見つからない
    await page.goto('about:blank')
    await page.goto(`${base}#incident/INC-9002`)
    await waitDetail(page, 'INC-9002')
    s = await state(page)
    check('direct-open', s.incBack === null && s.incident, s)
    await page.keyboard.press('Escape')
    await page.waitForFunction(() => location.hash === '#incident' && document.querySelector('#incident-detail').hidden, null, { timeout: 5000 })
    check('esc-closes-to-list', (await state(page)).list)
    await page.goto(`${base}#incident/INC-9999`)
    await page.waitForFunction(() => document.querySelector('#incident-detail-body')?.textContent.includes('障害の記録が見つかりませんでした'), null, { timeout: 10000 })
    check('not-found', true)
    await shot(page, '6-notfound')
  } catch (e) {
    failures.push(`${device}: exception ${e.message.split('\n')[0]}`)
    await page.screenshot({ path: path.join(out, `${device}-error.png`) }).catch(() => {})
  } finally {
    await ctx.close()
  }
}
// 使えない（読み取り口が未設定）: 切替を出さず、障害のリンクは今までどおりノートのプレビュー。
{
  const res = (results.disabled = { checks: {} })
  const { ctx, page } = await newPage({ width: 1440, height: 900 }, false, { disabled: true })
  try {
    await page.goto(base)
    await page.waitForFunction(() => !document.querySelector('#board-open').hidden, null, { timeout: 30000 })
    await page.click('#board-open')
    await page.waitForSelector('.bcard.ticket[data-id="BOXP-90011"]', { timeout: 10000 })
    await page.waitForTimeout(500)
    const hidden = await page.evaluate(() => document.querySelector('#board .board-switch').hidden)
    res.checks['switch-hidden'] = hidden ? 'PASS' : 'FAIL'
    if (!hidden) failures.push('disabled: switch-hidden')
    await page.click('#board-close')
    await page.click('#inbox-open')
    await page.locator('#inbox-list .inbox-row').first().click()
    await page.waitForSelector('#inbox-detail .note-link', { timeout: 10000 })
    const hrefs = await page.evaluate(() => [...document.querySelectorAll('#inbox-detail a.home-link')].map((a) => a.getAttribute('href')))
    const ok = hrefs.includes('#note/Incidents%2FTickets%2FINC-9003.md') && !hrefs.some((h) => h.startsWith('#incident'))
    res.checks['links-fallback-to-note'] = ok ? 'PASS' : `FAIL ${JSON.stringify(hrefs)}`
    if (!ok) failures.push('disabled: links-fallback-to-note')
  } catch (e) {
    failures.push(`disabled: exception ${e.message.split('\n')[0]}`)
  } finally {
    await ctx.close()
  }
}
await browser.close()
server.close()
const summary = { results, external, writes, failures }
fs.writeFileSync(path.join(out, 'result.json'), JSON.stringify(summary, null, 2))
console.log(JSON.stringify(summary, null, 2))
if (failures.length || external.length || writes.length) process.exitCode = 1
