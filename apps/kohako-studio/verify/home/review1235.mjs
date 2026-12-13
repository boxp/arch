// BOXP-1235: 合成資料とメモリ上の応答だけを使う。実サービスへ接続しない。
import assert from 'node:assert/strict'
import { existsSync } from 'node:fs'
import { resolve, sep, extname } from 'node:path'
import { createHash } from 'node:crypto'
const { chromium } = await import(process.env.PLAYWRIGHT || 'playwright')
const dist = resolve(process.env.DIST)
const browser = await chromium.launch({ executablePath: process.env.CHROMIUM })
const text = '# 合成資料\n\n確認する段落。'
const sha = createHash('sha256').update(text).digest('hex')
const calls = []
const rows = [
  { id: 1, rev: 1, state: 'draft', text: 'コメント一', anchor: { kind: 'md', sha, index: 0 } },
  { id: 2, rev: 2, state: 'requested', request: 4, text: 'コメント二', anchor: { kind: 'md', sha, index: 0 } },
]
let requests = [
  { id: 4, phase: 'sent', sha: 'a'.repeat(64), ticket: 'BOXP-90001', text: '前の版', digest: 'old', mode: 'fix' },
]
const pdfPage = await browser.newPage()
await pdfPage.setContent('<h1>Synthetic document</h1><p>Sample page</p>')
const pdfBytes = await pdfPage.pdf()
const page = await browser.newPage({
  viewport: { width: Number(process.env.WIDTH || 390), height: 844 },
  serviceWorkers: 'block',
})
page.on('pageerror', (e) => {
  throw e
})
await page.route('**/*', async (route) => {
  const req = route.request(),
    u = new URL(req.url())
  assert.equal(u.origin, 'http://localhost')
  const api = u.pathname.split('/api/v1/')[1]
  if (api === 'board')
    return route.fulfill({
      json: {
        state: 'ok',
        board: { columns: [{ kind: 'lane', name: 'Done', items: [{ type: 'ticket', id: 'BOXP-90001' }] }] },
      },
    })
  if (api === 'notes') {
    const path = req.postDataJSON().path
    return route.fulfill({
      json: {
        state: 'ok',
        note: {
          path,
          title: '資料',
          text: path.startsWith('Reviews/')
            ? [...rows.map(JSON.stringify), ...requests.map((r) => 'R ' + JSON.stringify(r))].join('\n')
            : text,
          version: sha,
        },
      },
    })
  }
  if (api === 'notes/pdf')
    return route.fulfill({ body: pdfBytes, contentType: 'application/pdf', headers: { 'x-note-version': sha } })
  if (api === 'board/review') {
    const data = req.postDataJSON()
    calls.push(data)
    if (data.op === 'preview')
      return route.fulfill({ json: { id: 5, digest: 'digest', text: '依頼全文\n資料の文: 引用' } })
    if (data.op === 'send' && data.mode === 'consult')
      return route.fulfill({ json: { result: 'applied' } })
    if (data.op === 'send') {
      requests = [{ id: 5, phase: 'pending', text: '依頼全文\n資料の文: 引用', digest: 'digest', mode: data.mode }]
      return route.fulfill({ status: 503, json: { error: 'unavailable' } })
    }
    if (data.op === 'recover') {
      requests[0].phase = 'sent'
      return route.fulfill({ json: { result: 'applied' } })
    }
    if (data.op === 'cancel') {
      requests[0].phase = 'cancelled'
      return route.fulfill({ json: { result: 'applied' } })
    }
    if (data.op === 'retry') {
      requests[0].phase = 'sent'
      return route.fulfill({ json: { result: 'applied' } })
    }
    return route.fulfill({ json: { result: 'applied' } })
  }
  if (api)
    return route.fulfill({
      json:
        {
          me: { authenticated: true },
          'notes/status': { enabled: true, chat: true },
          conversation: { enabled: true, stt: false },
          notifications: { items: [], unread: 0 },
        }[api] || {},
    })
  const file = resolve(dist, decodeURIComponent(u.pathname.slice('/kohako/'.length)))
  if (!file.startsWith(dist + sep) || !existsSync(file)) return route.fulfill({ status: 404 })
  return route.fulfill({
    path: file,
    contentType: { '.js': 'text/javascript', '.css': 'text/css', '.html': 'text/html' }[extname(file)],
  })
})
const click = (name) => page.getByRole('button', { name, exact: true }).first().click()
try {
  await page.goto(
    'http://localhost/kohako/home.html?acting=0&face=static#note/' +
      encodeURIComponent('Projects/sample.md') +
      '?comment=C-2',
  )
  await page.locator('.rv-card[data-comment="2"]').waitFor()
  assert.equal(await page.locator('.rv-panel').isVisible(), true)
  await click('下書き 1 件をまとめて頼む…')
  await page.getByText('R-4 の BOXP-90001 は 完了').waitFor({ state: 'attached' })
  await page.getByText(/依頼 R-4 の後に/).waitFor({ state: 'attached' })
  await page.locator('.rv-overlay').click({ position: { x: 2, y: 2 } })
  assert.equal(calls.length, 0)
  await click('下書き 1 件をまとめて頼む…')
  const checks = page.locator('.rv-dialog input[type=checkbox]')
  assert.equal(await checks.nth(0).isChecked(), true)
  assert.equal(await checks.nth(1).isChecked(), false)
  await click('渡る文を確認')
  assert.equal(calls.filter((x) => x.op === 'preview').length, 1)
  assert.deepEqual(calls[0].items, [{ id: 1, rev: 1 }])
  assert.equal(await page.locator('.rv-request-text').textContent(), '依頼全文\n資料の文: 引用')
  await click('やめる')
  assert.equal(calls.filter((x) => x.op === 'send').length, 0)
  await click('下書き 1 件をまとめて頼む…')
  await page.getByLabel('宛先').selectOption('fix')
  await checks.nth(1).check()
  await click('渡る文を確認')
  await click('この内容で頼む')
  await page.getByText(/届いていません/).waitFor()
  const sent = calls.find((x) => x.op === 'send')
  assert.deepEqual(sent.items, [
    { id: 1, rev: 1 },
    { id: 2, rev: 2 },
  ])
  assert.equal(sent.digest, 'digest')
  assert.equal('text' in sent, false)
  await click('全文を確認')
  assert.equal(await page.locator('.rv-request-text').textContent(), '依頼全文\n資料の文: 引用')
  await click('この内容でもう一度送る')
  await page.getByText('依頼の状態を更新しました。').waitFor()
  assert.deepEqual(calls.at(-1), { op: 'retry', path: 'Projects/sample.md', id: 5, digest: 'digest' })
  requests = [{ id: 6, phase: 'sending', text: '照合する全文', digest: 'six', mode: 'fix' }]
  await page.reload()
  await page.getByText(/到達を確認してください/).waitFor()
  assert.equal(await page.getByRole('button', { name: 'この内容でもう一度送る' }).count(), 0)
  await click('到達を照合')
  await page.getByText('依頼の状態を更新しました。').waitFor()
  assert.deepEqual(calls.at(-1), { op: 'recover', path: 'Projects/sample.md', id: 6, digest: 'six' })
  requests = [{ id: 7, phase: 'pending', text: '取消の全文', digest: 'seven', mode: 'consult' }]
  await page.reload()
  await click('全文を確認')
  await click('依頼を取り消す')
  await page.getByText('依頼の状態を更新しました。').waitFor()
  assert.deepEqual(calls.at(-1), { op: 'cancel', path: 'Projects/sample.md', id: 7, digest: 'seven' })
  rows.splice(0, rows.length, {
    id: 1,
    rev: 1,
    state: 'draft',
    text: 'PDF コメント',
    anchor: { kind: 'pdf', sha, index: 1 },
  })
  requests = []
  await page.goto(
    'http://localhost/kohako/home.html?acting=0&face=static#note/' + encodeURIComponent('Projects/sample.pdf'),
  )
  await page.locator('canvas[data-ready]').first().waitFor()
  await click('コメント')
  await click('下書き 1 件をまとめて頼む…')
  await click('渡る文を確認')
  assert.equal(calls.at(-1).path, 'Projects/sample.pdf')
  await page.getByRole('button', { name: 'この内容で頼む', exact: true }).waitFor()
  await page.keyboard.press('Escape')
  assert.equal(await page.locator('.rv-dialog').count(), 0)
  rows.splice(0, rows.length, {
    id: 1,
    rev: 1,
    state: 'draft',
    text: '通知からのコメント',
    anchor: { kind: 'md', sha, index: 0 },
  })
  await page.evaluate(() => {
    const wrap = document.createElement('div')
    wrap.dataset.reviewTicket = 'BOXP-1235'
    const a = document.createElement('a')
    a.className = 'home-link'
    a.href = '#note/Projects%2Fsample.md'
    a.textContent = '資料'
    wrap.append(a)
    document.querySelector('#inbox').append(wrap)
    a.click()
  })
  await page.locator('.rv-card[data-comment="1"]').waitFor({ state: 'attached' })
  await click('コメント')
  await click('下書き 1 件をまとめて頼む…')
  assert.equal(await page.getByLabel('票番号').inputValue(), 'BOXP-1235')
  await page.getByText(/相談だけでは票を動かしません/).waitFor()
  await page.getByLabel('ひとこと', { exact: true }).fill('レビューしたので差し戻してください')
  await page.getByLabel('票番号').fill('')
  await click('渡る文を確認')
  assert.equal(calls.at(-1).ticket, '')
  await click('この内容で頼む')
  await page.getByText(/コハコの会話に届きました/).waitFor()
  assert.equal(calls.at(-1).mode, 'consult')
  assert.equal(calls.at(-1).message, 'レビューしたので差し戻してください')
  console.log('Markdown/PDF・番号補完・コメント指定・中止・全文確認・未達再送・取消・送信中照合 OK')
} finally {
  await browser.close()
}
