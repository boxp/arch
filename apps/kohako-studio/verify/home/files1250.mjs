import assert from 'node:assert/strict'
import { existsSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { resolve, sep } from 'node:path'
const dist = resolve(process.env.DIST || fileURLToPath(new URL('../../web/dist', import.meta.url)))
const assets = fileURLToPath(new URL('../../web/public', import.meta.url))
const { chromium } = await import(process.env.PLAYWRIGHT || 'playwright')
const browser = await chromium.launch({ executablePath: process.env.CHROMIUM })
try {
  for (const width of [1280, 390, 320, 721]) {
    const page = await browser.newPage({
      viewport: { width, height: 844 },
      isMobile: width < 500,
      hasTouch: width < 500,
      reducedMotion: 'reduce',
      serviceWorkers: 'block',
    })
    page.setDefaultTimeout(6000)
    let changed = false
    const origin = 'http://localhost'
    const file = (name, mtimeMs) => ({ name, kind: 'markdown', mtimeMs })
    const folder = (name) => ({ name, kind: 'folder' })
    const entries = () => [
      file('A.md'),
      file('10.md', 20),
      file('2.md', 20),
      file('B.md', changed ? 40 : 10),
      file('Z.md', 30),
    ]
    await page.route('**/*', async (route) => {
      const req = route.request(),
        u = new URL(req.url())
      if (u.origin !== origin) return route.abort()
      const api = u.pathname.split('/api/v1/')[1]
      if (api === 'notes/files')
        return route.fulfill({
          json: {
            state: 'ok',
            entries: req.postDataJSON().path === '' ? [folder('D10'), ...entries(), folder('D2')] : entries(),
          },
        })
      if (api)
        return route.fulfill({
          json:
            {
              me: { authenticated: true },
              conversation: { enabled: true, stt: false },
              notifications: { items: [], unread: 0 },
              'notes/status': { enabled: true, chat: true, files: 'owner' },
              notes: {
                schema: 'kohako-note/v1',
                state: 'ok',
                fetchedAt: new Date().toISOString(),
                note: {
                  path: api === 'notes' ? req.postDataJSON()?.path : '',
                  title: '合成',
                  text: '本文',
                  version: 'a'.repeat(64),
                },
              },
            }[api] || {},
        })
      assert.equal(req.method(), 'GET')
      const p = u.pathname.replace(/^\/kohako\//, '/')
      for (const root of [dist, assets]) {
        const path = resolve(root, '.' + p)
        if (path.startsWith(root + sep) && existsSync(path)) return route.fulfill({ path })
      }
      return route.fulfill({ status: 404 })
    })
    await page.goto(origin + '/kohako/home.html?acting=0&face=static')
    await page.click('#files-open')
    const row = (path) => page.locator('#files-tree [data-path="' + path + '"]')
    await row('D2').click()
    await row('D2/Z.md').waitFor()
    async function check(files) {
      for (const parent of ['', 'D2'])
        assert.deepEqual(
          await page.locator('#files-tree [data-parent="' + parent + '"]').evaluateAll((bs) => bs.map((b) => b.title)),
          parent ? files : ['D2', 'D10', ...files],
        )
    }
    await check(['Z.md', '2.md', '10.md', 'B.md', 'A.md'])
    for (const name of ['Z.md', '2.md']) {
      await row('D2/' + name).click()
      await page.waitForSelector('.np-md')
      await page.click('#note-preview-close')
      await row('D2/' + name).waitFor()
      await page.waitForURL((url) => url.hash === '#files')
      await page.evaluate(() => new Promise((done) => requestAnimationFrame(() => requestAnimationFrame(() => done()))))
      assert.equal(await page.evaluate(() => document.activeElement.dataset.path), 'D2/' + name)
      assert(await row('D2/' + name).isVisible())
      await check(['Z.md', '2.md', '10.md', 'B.md', 'A.md'])
    }
    changed = true
    await page.click('#files-reload')
    await page.waitForFunction(() =>
      ['', 'D2'].every(
        (p) => document.querySelector('#files-tree [data-parent="' + p + '"][title$=".md"]')?.title === 'B.md',
      ),
    )
    await check(['B.md', 'Z.md', '2.md', '10.md', 'A.md'])
    assert.deepEqual(await page.locator('#files-history button').allTextContents(), ['D2/2.md', 'D2/Z.md'])
    console.log(width, 'OK: initial, nested, return focus x2, refresh both levels, recent')
    await page.close()
  }
} finally {
  await browser.close()
}
