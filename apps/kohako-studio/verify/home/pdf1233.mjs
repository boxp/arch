// BOXP-1233. 全要求をブラウザー内で処理し、入力の PDF を外へ送らない。
// 使い方は docs/pdf1233.md。20 ページのスライドを、16 ページまで移動して確認する。
import assert from 'node:assert/strict'
import { existsSync } from 'node:fs'
import { extname, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'

const { chromium } = await import(process.env.PLAYWRIGHT || 'playwright')
const dist = resolve(process.env.DIST || fileURLToPath(new URL('../../web/dist', import.meta.url)))
const pdf = process.argv[2]
assert(pdf && existsSync(pdf), '20 ページの確認用 PDF を指定してください')
const origin = 'http://localhost'
const types = { '.js': 'text/javascript', '.css': 'text/css', '.html': 'text/html', '.wasm': 'application/wasm' }
const browser = await chromium.launch()
try {
  for (const width of [1280, 390]) {
    const page = await browser.newPage({
      viewport: { width, height: 844 }, isMobile: width < 500, hasTouch: width < 500, serviceWorkers: 'block',
    })
    const external = []
    let broken = false
    await page.route('**/*', async (route) => {
      const req = route.request()
      const url = new URL(req.url())
      if (url.origin !== origin) {
        external.push(url.origin)
        return route.abort()
      }
      const api = url.pathname.split('/api/v1/')[1]
      if (api === 'notes/pdf') {
        assert.equal(req.method(), 'POST')
        assert.equal(url.search, '')
        assert.deepEqual(req.postDataJSON(), { path: 'Projects/sample/slides.pdf' })
        return route.fulfill({ contentType: 'application/pdf', ...(broken ? { body: 'broken' } : { path: pdf }) })
      }
      if (api) return route.fulfill({ json: {
        me: { authenticated: true }, 'notes/status': { enabled: true, chat: true },
        conversation: { enabled: true, stt: false }, notifications: { items: [], unread: 0 },
      }[api] || {} })
      const file = resolve(dist, decodeURIComponent(url.pathname.slice('/kohako/'.length)))
      if (!file.startsWith(dist + sep) || !existsSync(file)) return route.fulfill({ status: 404 })
      return route.fulfill({ path: file, contentType: types[extname(file)] })
    })
    page.setDefaultTimeout(12000)
    await page.goto(origin + '/kohako/home.html?acting=0&face=static#note/Projects%2Fsample%2Fslides.pdf')
    await page.waitForSelector('#note-preview-body canvas[data-ready]')
    assert.equal(await page.locator('#note-preview-toc button').count(), 20)
    await page.click('#note-preview-toc-open')
    await page.locator('#note-preview-toc button').nth(15).click()
    await page.waitForSelector('#note-preview-body section:nth-child(16) canvas[data-ready]')
    await page.waitForFunction(() => !document.querySelector('#note-preview-body section:first-child canvas'))
    const state = await page.evaluate(() => {
      const body = document.querySelector('#note-preview-body')
      const canvas = body.querySelector('section:nth-child(16) canvas')
      const pixels = canvas.getContext('2d').getImageData(0, 0, canvas.width, canvas.height)
      return { canvases: body.querySelectorAll('canvas').length, overflow: body.scrollWidth - body.clientWidth,
        colors: new Set(new Uint32Array(pixels.data.buffer)).size }
    })
    console.log(width, state)
    assert(state.canvases < 10 && state.colors > 20 && state.overflow <= 1)
    broken = true
    await page.click('#note-preview-reload')
    await page.getByText('開けない PDF です', { exact: false }).waitFor()
    await page.click('#note-preview-close')
    await page.waitForSelector('#note-preview-body canvas', { state: 'detached' })
    assert.deepEqual(external, [])
    await page.close()
  }
} finally {
  await browser.close()
}
