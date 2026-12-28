// BOXP-1263。合成資料だけを使い、Chromium が保存したファイルを読み戻す。
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { existsSync, readFileSync } from 'node:fs'
import { resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'

const { chromium } = await import(process.env.PLAYWRIGHT || 'playwright')
const dist = resolve(process.env.DIST || fileURLToPath(new URL('../../web/dist', import.meta.url)))
const assets = fileURLToPath(new URL('../../web/public', import.meta.url))
const origin = 'http://localhost'
const md = '議事録 ①.MD'
const image = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=', 'base64')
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
const pdf = slides()
const browser = await chromium.launch({ executablePath: process.env.CHROMIUM })
try {
  for (const width of [1280, 390, 320]) {
    const mobile = width < 500
    const page = await browser.newPage({ viewport: { width, height: 844 }, isMobile: mobile, hasTouch: mobile,
      acceptDownloads: true, reducedMotion: 'reduce', serviceWorkers: 'block' })
    page.setDefaultTimeout(6000)
    const body = page.locator('#note-preview-body')
    const save = page.locator('#note-preview').getByText('ダウンロード', { exact: true })
    let raw = '---\r\ntitle: 原稿\r\n---\r\n# 先頭\r\n\r\n' + '段落です。\r\n\r\n'.repeat(90) + '## 最後\r\n'
    let reads = 0
    let refuse = false
    const delayed = Promise.withResolvers()
    const started = Promise.withResolvers()
    const external = []
    await page.route('**/*', async route => {
      const req = route.request(), url = new URL(req.url())
      if (url.origin !== origin) {
        external.push(url.origin)
        return route.abort()
      }
      const api = url.pathname.split('/api/v1/')[1]
      if (['notes', 'notes/pdf', 'notes/image'].includes(api)) {
        reads++
        assert.equal(req.method(), 'POST')
        const { path } = req.postDataJSON()
        if (path.startsWith('Reviews/')) return route.fulfill({ status: 404 })
        if (path === '遅延.md') {
          started.resolve()
          await delayed.promise
        }
        if (refuse || path === '権限外.md') return route.fulfill({ status: 403 })
        if (api === 'notes/pdf') return route.fulfill({ contentType: 'application/pdf', body: path === '破損.pdf' ? 'broken' : pdf })
        if (api === 'notes/image') return route.fulfill({ contentType: 'image/png', body: image })
        const text = path === md ? raw : path === '置換.md' ? 'a�\n' : '古い応答'
        return route.fulfill({ json: { state: 'ok', note: { path, text, title: '表示名',
          ...(path === '置換.md' ? { originalBase64: 'Yf8K' } : {}), version: createHash('sha256').update(text).digest('hex') } } })
      }
      if (api === 'messages') return route.fulfill({ status: 202, json: { status: 'accepted' } })
      if (api?.startsWith('requests/')) return route.fulfill({ json: {
        status: 'done', reply: { text: '[[資料/会話.md|会話の資料]]' },
      } })
      if (api) return route.fulfill({ json: {
        me: { authenticated: true }, conversation: { enabled: true, stt: false },
        notifications: { items: [], unread: 0 }, 'notes/status': { enabled: true, files: 'owner' },
        'notes/files': { state: 'ok', entries: [{ name: md, kind: 'markdown' }] },
      }[api] || {} })
      for (const root of [dist, assets]) {
        const path = resolve(root, '.' + decodeURIComponent(url.pathname.replace(/^\/kohako\//, '/')))
        if (path.startsWith(root + sep) && existsSync(path)) return route.fulfill({ path })
      }
      return route.fulfill({ status: 404 })
    })
    async function check(name, bytes) {
      await save.waitFor()
      const before = await body.evaluate(el => el.scrollTop)
      const current = page.url()
      const count = reads
      const bounds = await save.boundingBox()
      assert(bounds.x >= 0 && bounds.x + bounds.width <= width + 1)
      const [file] = await Promise.all([page.waitForEvent('download'), mobile ? save.tap() : save.click()])
      assert.equal(file.suggestedFilename(), name)
      assert.deepEqual(readFileSync(await file.path()), Buffer.from(bytes))
      await file.delete()
      assert.equal(page.url(), current)
      assert(await body.isVisible())
      assert.equal(await body.evaluate(el => el.scrollTop), before)
      assert.equal(reads, count)
    }
    const open = path => page.evaluate(p => { location.hash = '#note/' + encodeURIComponent(p) }, path)
    await page.goto(origin + '/kohako/home.html?acting=0&face=static')
    await page.waitForFunction(() => !document.querySelector('#send').disabled)
    await page.locator('#speech').uncheck({ force: true })
    await page.fill('#message', '資料を見せて')
    await page.click('#send')
    await page.locator('#reply a.home-note').first().click()
    await body.locator('.np-md').waitFor()
    await check('会話.md', '古い応答')
    await page.click('#note-preview-close')
    await page.locator('#note-preview').waitFor({ state: 'hidden' })
    await page.click('#files-open')
    await page.locator('#files-tree [data-path="' + md + '"]').click()
    await page.waitForSelector('.np-md')
    await page.click('#note-preview-wide')
    await page.getByRole('button', { name: 'コメント', exact: true }).first().click()
    await page.getByRole('button', { name: '付ける', exact: true }).first().click()
    await page.locator('.np-md p').nth(15).click()
    const draft = page.locator('.rv-panel textarea')
    await draft.fill('未保存の指摘')
    await body.evaluate(el => { el.scrollTop = 320 })
    await check(md, raw)
    assert.equal(await draft.inputValue(), '未保存の指摘')
    assert.equal(await page.textContent('#note-preview-wide'), '元に戻す')
    await draft.fill('')
    await page.getByRole('button', { name: 'やめる', exact: true }).first().click()
    refuse = true
    const denied = page.waitForResponse(r => r.url().endsWith('/notes') && r.status() === 403)
    await page.click('#note-preview-reload')
    await denied
    await check(md, raw)
    refuse = false
    raw = '更新版\n'
    await page.click('#note-preview-reload')
    await body.getByText('更新版').waitFor()
    await check(md, raw)
    await open('置換.md')
    await body.getByText('a�').waitFor()
    await check('置換.md', [97, 255, 10])
    await open('遅延.md')
    await started.promise
    assert(await save.isHidden() || await save.isDisabled())
    await open('資料/写真.png')
    await body.locator('img').waitFor()
    const late = page.waitForResponse(r => r.url().endsWith('/notes') && r.request().postDataJSON().path === '遅延.md')
    delayed.resolve()
    await late
    await check('写真.png', image)
    await open('資料/原本.pdf')
    await body.locator('canvas[data-ready]').first().waitFor()
    await check('原本.pdf', pdf)
    for (const path of ['権限外.md', '破損.pdf']) {
      await open(path)
      await body.locator('.np-error').waitFor()
      assert(await save.isHidden() || await save.isDisabled())
    }
    await open('対象外.exe')
    await page.locator('#note-preview').waitFor({ state: 'hidden' })
    assert.deepEqual(external, [])
    console.log(width, 'OK: filenames, bytes, draft, scroll, width, refresh, stale response, refusal')
    await page.close()
  }
} finally {
  await browser.close()
}
