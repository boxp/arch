// BOXP-1236. web と bff を build 後、PLAYWRIGHT=…/index.mjs node wide1236.mjs で実行。
// すべて合成資料。通信はブラウザ内で完結し、画像や PDF は保存しない。
import assert from 'node:assert/strict'
import { existsSync } from 'node:fs'
import { resolve, sep } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const { chromium } = await import(process.env.PLAYWRIGHT || 'playwright')
const dist = resolve(process.env.DIST || fileURLToPath(new URL('../../web/dist', import.meta.url)))
const bff = process.env.BFF_DIST ? pathToFileURL(resolve(process.env.BFF_DIST) + sep) : new URL('../../bff/dist/', import.meta.url)
const { parseKanbanBoard, parseKanbanTicket } = await import(new URL('kanban.js', bff))
const { syntheticIncidents } = await import(new URL('incidents.js', bff))
const incidents = syntheticIncidents(Date.now)
const origin = 'http://localhost'
const base = origin + '/kohako/home.html?acting=0&face=static'
const path = 'Projects/sample/slides.pdf'
const link = '[[Projects/sample/slides.pdf|合成PDF]]'
const id = 'BOXP-90001'
const text = Array.from({ length: 60 }, (_, i) => '段落' + i + '。' + '横幅を変えても同じ位置を読む。'.repeat(8)).join('\n\n')
const board = parseKanbanBoard('## Ready\n\n- [ ] [[Tickets/BOXP-90001|BOXP-90001: 合成]] #ticket priority::medium assignee::claude-opus rev::r1\n')
const ticket = parseKanbanTicket(id, '---\nid: BOXP-90001\nstatus: ready\nboard_rev: r1\n---\n# BOXP-90001: 合成\n\n## Summary\n\n' + link + '\n\n' + text + '\n\n## Notes\n\n- 合成\n')

// ページの中央に色を付けて、幅変更後に描画完了まで確認する。
function slides() {
  const stream = '0.2 0.5 0.7 rg 20 20 560 360 re f\n'
  const pages = Array(20).fill('<< /Type /Page /Parent 2 0 R /MediaBox [0 0 600 400] /Resources << >> /Contents 3 0 R >>')
  const objects = ['<< /Type /Catalog /Pages 2 0 R >>',
    '<< /Type /Pages /Kids [' + pages.map((_, i) => (i + 4) + ' 0 R').join(' ') + '] /Count 20 >>',
    '<< /Length ' + stream.length + ' >>\nstream\n' + stream + 'endstream', ...pages]
  let body = '%PDF-1.4\n'
  const offsets = objects.map((obj, i) => {
    const offset = body.length
    body += (i + 1) + ' 0 obj\n' + obj + '\nendobj\n'
    return String(offset).padStart(10, '0') + ' 00000 n \n'
  })
  const size = objects.length + 1
  return Buffer.from(body + 'xref\n0 ' + size + '\n0000000000 65535 f \n' + offsets.join('') +
    'trailer\n<< /Size ' + size + ' /Root 1 0 R >>\nstartxref\n' + body.length + '\n%%EOF\n')
}

async function check(page, kind, target, width) {
  const body = page.locator('#' + (kind === 'incident' ? 'incident-detail' : kind) + '-body')
  const button = page.locator('#' + kind + '-wide')
  const hash = page.url()
  const marker = body.locator(target).first()
  await marker.waitFor()
  await marker.evaluate(el => {
    const parent = el.closest('[id$="-body"]')
    parent.scrollTop += el.getBoundingClientRect().top - parent.getBoundingClientRect().top + el.offsetHeight * 0.25
  })
  const measure = async () => {
    const state = await marker.evaluate(el => {
      const body = el.closest('[id$="-body"]')
      const rect = el.getBoundingClientRect()
      const head = body.closest('aside').firstElementChild
      const canvas = el.querySelector('canvas[data-ready]')
      return { width: rect.width, fraction: (body.getBoundingClientRect().top - rect.top) / rect.height,
        overflow: Math.max(body.scrollWidth - body.clientWidth, head.scrollWidth - head.clientWidth),
        right: head.getBoundingClientRect().right, pixels: canvas?.width,
        blue: canvas?.getContext('2d').getImageData(canvas.width / 2, canvas.height / 2, 1, 1).data[2] }
    })
    assert(state.overflow <= 1 && state.right <= width + 1, JSON.stringify(state))
    assert.equal(page.url(), hash)
    return state
  }
  const before = await measure()
  assert.equal(await button.textContent(), '広げる')
  for (const wide of [true, false]) {
    await button.click()
    assert.equal(await button.textContent(), wide ? '元に戻す' : '広げる')
    if (before.pixels) await page.waitForFunction(({ wide, size }) => {
      const canvas = document.querySelector('#note-preview-body section:nth-child(16) canvas[data-ready]')
      return canvas && (wide ? canvas.width > size : canvas.width === size)
    }, { wide, size: before.pixels })
    const after = await measure()
    console.log(width, kind, target, wide, before.width, after.width, after.fraction.toFixed(2))
    assert(wide ? after.width > before.width : after.width === before.width)
    if (before.pixels) assert.equal(after.blue, 178)
    assert(Math.abs(after.fraction - before.fraction) < 0.06)
  }
}

const browser = await chromium.launch(process.env.CHROMIUM ? { executablePath: process.env.CHROMIUM } : {})
try {
  for (const width of [1280, 721, 390, 320]) {
    const page = await browser.newPage({ viewport: { width, height: 844 }, isMobile: width < 500,
      hasTouch: width < 500, reducedMotion: 'reduce', serviceWorkers: 'block' })
    page.setDefaultTimeout(6000)
    const external = []
    let reads = 0, scope = "owner"
    await page.route('**/*', async route => {
      const req = route.request()
      const url = new URL(req.url())
      if (url.origin !== origin) {
        external.push(url.origin)
        return route.abort()
      }
      const api = url.pathname.split('/api/v1/')[1]
      if (api === 'notes/files') {
        const folder = req.postDataJSON().path
        const entries = {
          '': [{ name: 'Projects', kind: 'folder' }, { name: 'Tickets', kind: 'folder' }],
          Projects: [{ name: 'sample', kind: 'folder' }],
          Tickets: [{ name: id + '.md', kind: 'markdown' }],
          'Projects/sample': [
            ...Array.from({ length: 80 }, (_, i) => ({ name: i + '.md', kind: 'markdown' })),
            { name: 'design.md', kind: 'markdown' }, { name: 'image.png', kind: 'image' }, { name: 'slides.pdf', kind: 'pdf' },
          ],
        }[folder]
        assert(entries)
        return route.fulfill({ json: { entries } })
      }
      if (api === 'notes/image') {
        assert.equal(req.postDataJSON().path, 'Projects/sample/image.png')
        return route.fulfill({ contentType: 'image/png', body: Buffer.from(
          'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aXNcAAAAASUVORK5CYII=', 'base64') })
      }
      if (api === 'notes/pdf') {
        assert.deepEqual(req.postDataJSON(), { path })
        reads++
        return route.fulfill({ contentType: 'application/pdf', body: slides() })
      }
      if (api === 'incidents') return route.fulfill({ json: { schema: 'kohako-incidents/v1', ...await incidents.list() } })
      if (api === 'incidents/INC-9003') return route.fulfill({ json: { schema: 'kohako-incident/v1', ...await incidents.incident('INC-9003') } })
      const now = new Date().toISOString()
      if (api) return route.fulfill({ json: {
        me: { authenticated: true }, conversation: { enabled: true, stt: false },
        notifications: { items: [{ eventId: 'wide1236', source: 'task-board-report', title: '合成', body: link, receivedAt: now }], unread: 1 },
        'notes/status': { enabled: true, chat: true, files: scope },
        notes: { schema: 'kohako-note/v1', state: 'ok', fetchedAt: now, note: { path: 'Projects/sample.md', title: '合成', text, version: 'a'.repeat(64) } },
        board: { state: 'ok', fetchedAt: now, board, writable: true },
        ['board/tickets/' + id]: { state: 'ok', fetchedAt: now, ticket },
      }[api] || {} })
      const file = resolve(dist, decodeURIComponent(url.pathname.slice('/kohako/'.length)))
      if (!file.startsWith(dist + sep) || !existsSync(file)) return route.fulfill({ status: 404 })
      return route.fulfill({ path: file })
    })
    await page.goto(base + '#note/Projects%2Fsample.md')
    await check(page, 'note-preview', '.np-md p:nth-child(30)', width)
    await page.click('#nc-open')
    await page.fill('.nc-input', '書きかけ')
    const paragraph = page.locator('.np-md p').first()
    const normal = (await paragraph.boundingBox()).width
    await page.click('#note-preview-wide')
    assert.equal(await page.inputValue('.nc-input'), '書きかけ')
    assert((await paragraph.boundingBox()).width > normal)
    await page.click('#note-preview-wide')
    await page.click('.nc-close')
    await page.click('#note-preview-close')
    await page.goto(base + '#incident/INC-9003')
    await check(page, 'incident', '.bt-section', width)
    await page.goto(base + '#board/BOXP-90001')
    await page.fill('.bt-note textarea', '書きかけ')
    await check(page, 'board-ticket', '.bt-section .md p:nth-child(30)', width)
    assert.equal(await page.inputValue('.bt-note textarea'), '書きかけ')
    for (const via of ['ticket', 'notice', 'direct']) {
      if (via === 'ticket') await page.click('#board-ticket-body a.home-note')
      if (via === 'notice') {
        await page.goto(base)
        await page.click('#inbox-open')
        await page.locator('#inbox-list .inbox-row').first().click()
        await page.click('#inbox-detail a.home-note')
      }
      if (via === 'direct') {
        await page.goto('about:blank')
        await page.goto(base + '#note/' + encodeURIComponent(path))
      }
      await page.click('#note-preview-toc-open')
      await page.locator('#note-preview-toc button').nth(15).click()
      await page.waitForSelector('#note-preview-body section:nth-child(16) canvas[data-ready]')
      await check(page, 'note-preview', 'section:nth-child(16) > div', width)
      await page.click('#note-preview-close')
    }
    assert.equal(reads, 3)
    // BOXP-1238 木を残し、選び直しても戻る一回で同じ行に戻る。
    await page.goto('about:blank')
    await page.goto(base)
    await page.click('#files-open')
    const row = name => page.locator('#files-tree [title="' + name + '"]')
    await row('Projects').click()
    await row('sample').click()
    await row('design.md').click()
    await page.waitForSelector('.np-md')
    const position = () => page.locator('#files-tree').evaluate(el => el.scrollTop)
    const top = await position()
    assert(top > 0)
    await page.getByRole('button', { name: 'コメント', exact: true }).first().click()
    await page.locator('.rv-panel').getByRole('button', { name: '欄を閉じる' }).click()
    assert.equal(await position(), top)
    if (width > 720) {
      await page.click('#note-preview-wide')
      await page.click('#note-preview-wide')
      await row('slides.pdf').click()
    } else {
      await page.click('#note-preview-close')
      await page.waitForURL(url => url.hash === '#files')
      assert.equal(await position(), top)
      await row('slides.pdf').click()
    }
    await page.waitForSelector('#note-preview-body canvas[data-ready]')
    await page.goBack()
    await page.waitForURL(url => url.hash === '#files')
    assert.equal(await position(), top)
    await row('image.png').click()
    await page.waitForSelector('#note-preview-body img')
    await page.click('#note-preview-back')
    await page.waitForURL(url => url.hash === '#files')
    assert.equal(await position(), top)
    await page.click('#files-recent summary')
    assert.deepEqual(await page.locator('#files-history button').allTextContents(),
      ['Projects/sample/image.png', path, 'Projects/sample/design.md', 'Projects/sample.md'])
    await page.click('#files-clear')
    await row('Tickets').click()
    await row(id + '.md').click()
    await page.click('#board-ticket-back')
    await page.waitForURL(url => url.hash === '#files')
    await row('design.md').waitFor()
    await page.fill('#files-filter', 'DESIGN')
    await page.click('#files-close')
    await page.click('#files-open')
    assert.equal(await page.inputValue('#files-filter'), 'DESIGN')
    await row('design.md').waitFor()
    await page.click('#board-open')
    assert.equal(await page.isVisible('#files'), false)
    await page.click('#files-open')
    assert.equal(await page.isVisible('#board'), false)
    // 同じ端末でも検証用の身元には本人の履歴を出さない。
    await row('design.md').click()
    await page.waitForSelector('.np-md')
    await page.click('#note-preview-close')
    await page.waitForURL(url => url.hash === '#files')
    scope = 'fixture'
    await page.reload()
    await page.waitForSelector('#files-tree [role=treeitem]')
    assert.equal(await page.locator('#files-history button').count(), 0)
    console.log('資料 OK', width, top)
    assert.deepEqual(external, [])
    await page.close()
  }
} finally {
  await browser.close()
}
