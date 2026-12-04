// BOXP-1025: 票の欄の読みやすさを、同じ合成の盤・票で前（main）と後の build を測って比べる。
// BFF は page.route で完全にモックし、盤と票は合成（番号は BOXP-9xxxx だけ）を bff の解析器で返す。実在の票・本番は使わない。
// 使い方: (cd bff && npm run build) && (cd web && npm run build) のあと
//   DIST=<web/dist> node ticket1025.mjs <出力先（vault の外）>
// 前の build を測る時は MODE=before と DIST に main の build を渡す（`広げる` の項目は「無し」と記録する）。後の build では `広げる` が無ければ失敗。
import { chromium } from 'playwright'
import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseKanbanBoard, parseKanbanTicket } from '../../bff/dist/kanban.js'

const here = path.dirname(fileURLToPath(import.meta.url))
const out = process.argv[2] || '/tmp/ticket1025',
  dist = process.env.DIST || path.join(here, '../../web/dist'),
  port = Number(process.env.PORT || 8825)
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

const card = (id, title, extra = '') => `- [ ] [[Tickets/${id}|${id}: ${title}]] #ticket priority::medium assignee::claude-opus repo::boxp/arch${extra} rev::r1`
const boardText = [
  '## Backlog', '', card('BOXP-90011', '合成の票 その 1'), card('BOXP-90012', '合成の票 その 2'), '',
  '## Ready', '', card('BOXP-90001', '家の盤で票の詳細を読みやすくする（合成）'), card('BOXP-90002', '票の欄から進む合成の票'), '',
  '## In Progress', '', card('BOXP-90021', '合成の票 その 3'), '',
  '## Waiting', '', card('BOXP-90031', '合成の票 その 4'), '',
  '## Blocked', '', card('BOXP-90041', '合成の票 その 5'), '',
  '## Done', '', '', '***', '', '## Archive', '',
].join('\n')
// 本文の 1 行の字数を数えるための段落（約 300 字、改行・英数字なし）。
const PARA = 'これは票の詳細の読みやすさを比べるための合成の段落です。'.repeat(1) + 'あいうえおかきくけこさしすせそたちつてとなにぬねのはひふへほまみむめもやゆよらりるれろわをん'.repeat(6)
const ticketText = (id, body) =>
  `---\nid: ${id}\nstatus: ready\npriority: medium\nassignee: claude-opus\nrepo: boxp/arch\nboard_rev: x\n---\n\n# ${id}: 家の盤で票の詳細を読みやすくする（合成）\n\n## Summary\n\n${PARA}\n\n${body}\n\n## Acceptance Criteria\n\n- [ ] PC とスマホで読める\n- [ ] 広げる・戻る・閉じるが退行しない\n\n## Context\n\n- 合成の背景\n\n## Notes\n\n${Array.from({ length: 8 }, (_, i) => `- 2026-12-0${(i % 4) + 1}: 合成のメモ ${i + 1}。${'メモの本文が長い時の折り返しを見るための文です。'.repeat(i % 3 + 1)}`).join('\n')}\n`
const tickets = {
  'BOXP-90001': ticketText('BOXP-90001', '次の票は BOXP-90002 です。'),
  'BOXP-90002': ticketText('BOXP-90002', '前の票は BOXP-90001。'),
}

const browser = await chromium.launch({ ...(process.env.CHROME ? { executablePath: process.env.CHROME } : {}), args: ['--no-sandbox', '--use-gl=swiftshader', '--enable-unsafe-swiftshader'] })
const results = {},
  failures = [],
  external = []
const base = `http://localhost:${port}/kohako/home.html?acting=0&face=static&daypart=day`
async function newPage(viewport, mobile) {
  const ctx = await browser.newContext({ viewport, isMobile: mobile, hasTouch: mobile, serviceWorkers: 'block' }),
    page = await ctx.newPage()
  page.on('request', (req) => {
    const u = new URL(req.url())
    if (/^https?:$/.test(u.protocol) && u.origin !== `http://localhost:${port}`) external.push(req.url())
  })
  await page.route((u) => /^https?:$/.test(u.protocol) && u.origin !== `http://localhost:${port}`, (route) => route.abort())
  await page.route('**/kohako/api/v1/**', async (route) => {
    const p = new URL(route.request().url()).pathname.split('/v1/')[1],
      json = (status, data) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(data) })
    if (p === 'me') return json(200, { authenticated: true })
    if (p === 'conversation') return json(200, { enabled: true, stt: false })
    if (p === 'status') return json(200, { schema: 'kohako-home-status/v1', quota: { state: 'ok', pools: [] }, tasks: { state: 'ok', inProgress: { total: 0, complete: true, byAgent: [], conflicts: [] } } })
    if (p === 'notifications') return json(200, { items: [], unread: 0 })
    if (p === 'board') return json(200, { state: 'ok', fetchedAt: new Date().toISOString(), board: parseKanbanBoard(boardText), writable: true })
    const t = /^board\/tickets\/(BOXP-\d+)$/.exec(p)
    if (t) {
      if (!tickets[t[1]]) return json(404, { error: 'not_found' })
      return json(200, { state: 'ok', fetchedAt: new Date().toISOString(), ticket: parseKanbanTicket(t[1], tickets[t[1]]) })
    }
    return json(200, {})
  })
  return { ctx, page }
}
// 測る値（px）。本文は Summary の節の中身、1 行の字数は合成の段落の字数 ÷ 行数。
const measure = (page) =>
  page.evaluate(() => {
    const q = (s) => document.querySelector(s)
    const r = (e) => (e ? e.getBoundingClientRect() : null)
    const pane = q('#board-ticket'), body = q('#board-ticket-body'), head = q('.board-head')
    const md = q('#board-ticket-body .bt-section .md'), title = q('#board-ticket-body .bt-title')
    const para = [...document.querySelectorAll('#board-ticket-body .bt-section .md p')].find((p) => p.textContent.includes('合成の段落'))
    const cs = md ? getComputedStyle(md) : null
    const lh = cs ? parseFloat(cs.lineHeight) : 0
    const lines = para && lh ? Math.round(para.getBoundingClientRect().height / lh) : 0
    const cols = q('#board-columns')
    const fieldsRect = r(q('#board-ticket-body .bt-fields'))
    return {
      paneWidth: Math.round(r(pane).width),
      textWidth: md ? Math.round(md.getBoundingClientRect().width) : null,
      fontSize: cs ? parseFloat(cs.fontSize) : null,
      lineHeight: cs && lh ? +(lh / parseFloat(cs.fontSize)).toFixed(2) : null,
      charsPerLine: para && lines ? Math.round(para.textContent.length / lines) : null,
      titleSize: title ? parseFloat(getComputedStyle(title).fontSize) : null,
      bodyTop: Math.round(r(body).top),
      bodyVisibleHeight: Math.round(Math.min(r(body).bottom, innerHeight) - r(body).top),
      boardHeadVisible: !!head && head.getClientRects().length > 0 && getComputedStyle(head).display !== 'none' && r(head).bottom > r(body).top - 60 && r(head).height > 0 && !(r(pane).top <= r(head).top && getComputedStyle(pane).position === 'fixed'),
      columnsVisible: !!cols && cols.getClientRects().length > 0 && getComputedStyle(cols).display !== 'none',
      fieldsHeight: fieldsRect ? Math.round(fieldsRect.height) : null,
      sectionTop: md ? Math.round(md.getBoundingClientRect().top) : null,
      wideBtn: q('#board-ticket-wide') ? { hidden: q('#board-ticket-wide').getClientRects().length === 0, text: q('#board-ticket-wide').textContent, pressed: q('#board-ticket-wide').getAttribute('aria-pressed') } : null,
      id: q('#board-ticket-body .bt-id')?.textContent ?? null,
    }
  })
const waitTicket = (page, id) => page.waitForFunction((x) => document.querySelector('#board-ticket-body .bt-id')?.textContent.startsWith(x) && document.querySelector('#board-ticket-body .bt-section'), id, { timeout: 10000 })

for (const [device, viewport, mobile] of [['pc', { width: 1440, height: 900 }, false], ['phone', { width: 390, height: 844 }, true]]) {
  const res = (results[device] = { checks: {} })
  const check = (name, ok, detail) => {
    res.checks[name] = ok ? 'PASS' : `FAIL ${JSON.stringify(detail ?? '')}`
    if (!ok) failures.push(`${device}: ${name}`)
  }
  const shot = async (page, name) => {
    await page.waitForTimeout(400)
    await page.screenshot({ path: path.join(out, `${device}-${name}.png`) })
  }
  const { ctx, page } = await newPage(viewport, mobile)
  try {
    await page.goto(base)
    await page.waitForFunction(() => !document.querySelector('#board-open').hidden, null, { timeout: 30000 })
    await page.click('#board-open')
    await page.waitForSelector('.bcard.ticket[data-id="BOXP-90001"]', { timeout: 10000 })
    await page.click('.bcard.ticket[data-id="BOXP-90001"]')
    await waitTicket(page, 'BOXP-90001')
    res.open = await measure(page)
    await shot(page, '1-open')
    // Notes の見え方（1 件ずつの囲み）
    await page.evaluate(() => document.querySelector('#board-ticket-body .bt-section:last-of-type')?.scrollIntoView())
    await shot(page, '1b-notes')
    await page.evaluate(() => (document.querySelector('#board-ticket-body').scrollTop = 0))
    // 編集の入口（題名・優先度・節の 編集）が残っていること
    const edit = await page.evaluate(() => ({
      titleEdit: !!document.querySelector('#board-ticket-body .bt-title-edit'),
      prio: !!document.querySelector('#board-ticket-body .bt-priority'),
      sectionEdit: document.querySelectorAll('#board-ticket-body .bt-section .bt-edit').length,
      note: !!document.querySelector('#board-ticket-body .bt-note textarea'),
      obsidian: document.querySelector('#board-ticket-obsidian').hidden ? null : document.querySelector('#board-ticket-obsidian').getAttribute('href'),
    }))
    res.edit = edit
    check('edit-entries', edit.titleEdit && edit.prio && edit.sectionEdit === 3 && edit.note, edit)
    check('obsidian-link', edit.obsidian === 'obsidian://open?vault=BOXP&file=Tickets%2FBOXP-90001.md', edit.obsidian)
    await page.locator('#board-ticket-body .bt-section .bt-edit').first().click()
    const editing = await page.evaluate(() => !!document.querySelector('#board-ticket-body .bt-section-edit textarea'))
    check('section-edit-opens', editing)
    // 広げる（PC だけ）
    if (res.open.wideBtn && !res.open.wideBtn.hidden) {
      await page.click('#board-ticket-wide')
      await page.waitForTimeout(300)
      res.wide = await measure(page)
      await shot(page, '2-wide')
      check('wide-hides-columns', !res.wide.columnsVisible && res.wide.paneWidth > res.open.paneWidth && res.wide.wideBtn.text === '元の幅へ' && res.wide.wideBtn.pressed === null, res.wide)
      check('wide-keeps-edit', await page.evaluate(() => !!document.querySelector('#board-ticket-body .bt-section-edit textarea')))
      await page.reload()
      await waitTicket(page, 'BOXP-90001')
      res.wideReload = await measure(page)
      check('wide-remembered', !res.wideReload.columnsVisible && res.wideReload.wideBtn?.text === '元の幅へ', res.wideReload)
      await page.click('#board-ticket-wide')
      await page.waitForTimeout(300)
      res.restore = await measure(page)
      check('restore', res.restore.columnsVisible && res.restore.paneWidth === res.open.paneWidth && res.restore.wideBtn.text === '広げる', res.restore)
      // キーボード: 広げた状態でカードを Enter で開くと欄へフォーカス、Esc で閉じるとカードへ戻る。
      await page.click('#board-ticket-wide')
      await page.click('#board-ticket-close')
      await page.waitForFunction(() => document.querySelector('#board-ticket').hidden, null, { timeout: 5000 })
      await page.focus('.bcard.ticket[data-id="BOXP-90001"]')
      await page.keyboard.press('Enter')
      await waitTicket(page, 'BOXP-90001')
      res.keyboard = await page.evaluate(() => ({ focusInPane: !!document.activeElement?.closest('#board-ticket'), columnsHidden: getComputedStyle(document.querySelector('#board-columns')).display === 'none' }))
      await page.keyboard.press('Escape')
      await page.waitForFunction(() => document.querySelector('#board-ticket').hidden, null, { timeout: 5000 })
      res.keyboard.focusBack = await page.evaluate(() => document.activeElement?.dataset?.id ?? document.activeElement?.tagName)
      check('wide-keyboard-focus', res.keyboard.focusInPane && res.keyboard.columnsHidden && res.keyboard.focusBack === 'BOXP-90001', res.keyboard)
      await page.click('.bcard.ticket[data-id="BOXP-90001"]')
      await waitTicket(page, 'BOXP-90001')
      await page.click('#board-ticket-wide')
      await page.waitForTimeout(300)
    } else if (!mobile && process.env.MODE !== 'before') {
      check('wide-button-present', false, res.open.wideBtn)
    } else res.wide = mobile ? 'スマホでは出さない' : '無し（前の build）'
    // Notes の囲みは一覧として読み上げられる（role="list"）
    if (process.env.MODE !== 'before') check('notes-role-list', await page.evaluate(() => document.querySelector('#board-ticket-body [data-section="Notes"] .md > ul')?.getAttribute('role') === 'list'))
    // スマホで票を開いている間は / を捕まえない（検索欄は隠れている）
    if (mobile && process.env.MODE !== 'before') {
      await page.focus('#board-ticket-close')
      res.slash = await page.evaluate(() => {
        const ev = new KeyboardEvent('keydown', { key: '/', bubbles: true, cancelable: true })
        document.activeElement.dispatchEvent(ev)
        return { prevented: ev.defaultPrevented, searchFocused: document.activeElement === document.querySelector('#board-search') }
      })
      check('phone-slash-not-captured', !res.slash.prevented && !res.slash.searchFocused, res.slash)
    }
    // 本文の票リンク → 戻る
    await page.locator('#board-ticket-body a.home-link', { hasText: 'BOXP-90002' }).first().click()
    await waitTicket(page, 'BOXP-90002')
    const back = await page.evaluate(() => (document.querySelector('#board-ticket-back').hidden ? null : document.querySelector('#board-ticket-back').textContent))
    check('link-back-label', back === 'BOXP-90001 へ戻る', back)
    await page.click('#board-ticket-back')
    await waitTicket(page, 'BOXP-90001')
    check('link-back', true)
    // × で閉じる
    await page.click('#board-ticket-close')
    await page.waitForFunction(() => document.querySelector('#board-ticket').hidden, null, { timeout: 5000 })
    res.closed = await page.evaluate(() => {
      const h = document.querySelector('.board-head')
      return { headVisible: getComputedStyle(h).display !== 'none' && h.getBoundingClientRect().height > 0, columns: getComputedStyle(document.querySelector('#board-columns')).display !== 'none', hash: location.hash }
    })
    check('close', res.closed.headVisible && res.closed.columns && res.closed.hash === '#board', res.closed)
    await shot(page, '3-closed')
  } catch (e) {
    failures.push(`${device}: ${e.message}`)
    await page.screenshot({ path: path.join(out, `${device}-error.png`) }).catch(() => {})
  } finally {
    await ctx.close()
  }
}
await browser.close()
server.close()
if (external.length) failures.push('external-requests')
const result = { dist, results, failures, external }
fs.writeFileSync(path.join(out, 'result.json'), JSON.stringify(result, null, 2))
console.log(JSON.stringify(result, null, 2))
process.exit(failures.length ? 1 : 0)
