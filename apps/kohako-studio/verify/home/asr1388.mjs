// BOXP-1388: 設定「音声入力の認識」を実ブラウザで確かめる。説明は docs/asr1388.md。
// 画面・モデルは SITE のビルドか UPSTREAM の配備版から配り、API はこのサーバーが答える。届いた要求はすべてここで数える。
import { chromium, devices } from 'playwright'
import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'

const SITE = process.env.SITE || '/site', OUT = process.argv[2] || '/out', AUDIO = process.env.AUDIO_DIR || '/audio'
const UPSTREAM = process.env.UPSTREAM || '', PORT = Number(process.env.PORT || 8788)
const STT_BFF = process.env.STT_BFF || UPSTREAM
const TOKEN = process.env.TOKEN_FILE ? fs.readFileSync(process.env.TOKEN_FILE, 'utf8').trim() : ''
const only = process.env.ONLY?.split(',')
fs.mkdirSync(OUT, { recursive: true })
const types = { '.html': 'text/html', '.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css', '.wasm': 'application/wasm', '.png': 'image/png', '.webp': 'image/webp', '.json': 'application/json', '.svg': 'image/svg+xml' }
let hits = [], modelDown = false, sttDown = false
const MODEL = '/kohako/chibi/chibi-asr/chibi-runtime/chibi-asr-int8.gguf'
const server = http.createServer(async (q, r) => {
  const p = decodeURIComponent(new URL(q.url, 'http://x').pathname), chunks = []
  for await (const c of q) chunks.push(c)
  const body = Buffer.concat(chunks)
  hits.push({ method: q.method, path: p, bytes: body.length })
  const json = (status, data) => { r.writeHead(status, { 'content-type': 'application/json' }); r.end(JSON.stringify(data)) }
  if (p.startsWith('/kohako/api/v1/')) {
    const api = p.slice('/kohako/api/v1/'.length)
    if (api === 'me') return json(200, { user: 'verify' })
    if (api === 'conversation') return json(200, { enabled: true, stt: sttDown ? '' : 'haas', homeCaptions: !sttDown })
    if (api === 'transcriptions') {
      if (!TOKEN || !STT_BFF) return json(200, { text: 'サーバーの認識文' })
      // 合成音声だけを、配備済みの家の BFF から自宅内の Haas へ渡す。
      const res = await fetch(`${STT_BFF}${p}`, { method: 'POST', headers: { authorization: `Bearer ${TOKEN}`, 'content-type': 'application/octet-stream', 'x-kohako-transcription-id': crypto.randomUUID(), 'x-kohako-transcription-mode': 'home', ...(q.headers['x-kohako-transcription-partial'] ? { 'x-kohako-transcription-partial': '1' } : {}) }, body }).catch(() => null)
      return json(res?.status ?? 502, await res?.json().catch(() => null) ?? {})
    }
    return json(404, {})
  }
  if (p === MODEL && modelDown) return json(503, {})
  if (UPSTREAM) {
    const res = await fetch(`${UPSTREAM}${q.url}`, { redirect: 'manual' }).catch(() => null)
    r.writeHead(res?.status ?? 502, { 'content-type': res?.headers.get('content-type') ?? 'text/plain' })
    return r.end(res ? Buffer.from(await res.arrayBuffer()) : '')
  }
  fs.readFile(path.join(SITE, p.replace('/kohako/live2d/', '/kohako/kohako/live2d/')), (e, d) => { r.writeHead(e ? 404 : 200, { 'content-type': types[path.extname(p)] || 'application/octet-stream' }); r.end(e ? '' : d) })
}).listen(PORT)

const failures = [], results = {}
const count = (p) => hits.filter((h) => h.path === p).length
const transcriptions = () => count('/kohako/api/v1/transcriptions')
/** 録音らしい大きさの本文を持つ要求。 */
const uploads = () => hits.filter((h) => h.method !== 'GET' && h.bytes > 4000)
async function scene(name, { audio = 'short', device = { viewport: { width: 1280, height: 800 } }, query = '' }, run) {
  if (only && !only.includes(name)) return
  const check = (what, ok, detail) => { if (!ok) failures.push(`${name}: ${what} ${JSON.stringify(detail ?? null)}`) }
  hits = []; modelDown = false; sttDown = false
  const browser = await chromium.launch({ args: ['--use-gl=swiftshader', '--enable-unsafe-swiftshader', '--use-fake-ui-for-media-stream', '--use-fake-device-for-media-stream', `--use-file-for-fake-audio-capture=${AUDIO}/${audio}.wav%noloop`, '--autoplay-policy=no-user-gesture-required'] })
  const ctx = await browser.newContext({ ...device, permissions: ['microphone'], serviceWorkers: 'block' }), external = []
  await ctx.route((u) => u.hostname !== 'localhost' && /^https?:/.test(u.protocol), (x) => { external.push(x.request().url()); return x.abort() })
  const page = await ctx.newPage(), logs = []
  page.on('console', (m) => logs.push(m.text()))
  const open = async () => {
    await page.goto(`http://localhost:${PORT}/kohako/home.html${query}`)
    await page.waitForFunction(() => document.getElementById('connection').textContent.startsWith('接続中'), null, { timeout: 30000 })
    await page.evaluate(() => {
      document.getElementById('speech').checked = false
      const c = document.getElementById('dictation-caption')
      window.__t = { captions: [] }
      new MutationObserver(() => { if (c.textContent) window.__t.captions.push({ at: performance.now(), text: c.textContent, draft: document.getElementById('message').value }) }).observe(c, { childList: true, characterData: true, subtree: true })
      document.getElementById('message').addEventListener('input', () => { window.__t.draftAt = performance.now() })
    })
  }
  const choose = (value) => page.evaluate((v) => { const s = document.getElementById('pref-asr'); s.value = v; s.dispatchEvent(new Event('change', { bubbles: true })) }, value)
  const ready = () => page.waitForFunction(() => /準備ができました/.test(document.getElementById('asr-status').textContent), null, { timeout: 60000 })
  const start = async () => {
    await page.evaluate(() => { window.__t.captions = []; window.__t.startAt = performance.now(); document.getElementById('record').click() })
    await page.waitForFunction(() => document.getElementById('record').getAttribute('aria-pressed') === 'true', null, { timeout: 10000 })
  }
  const stop = async () => {
    await page.evaluate(() => { window.__t.stopAt = performance.now(); document.getElementById('record').click() })
    await page.waitForFunction(() => document.getElementById('record').textContent === '🎤', null, { timeout: 100000 })
    return page.evaluate(() => ({ draft: document.getElementById('message').value, error: document.getElementById('error').textContent, status: document.getElementById('record-status').textContent, firstCaptionMs: window.__t.captions[0] ? Math.round(window.__t.captions[0].at - window.__t.startAt) : null, captions: window.__t.captions.length, lastCaption: window.__t.captions.at(-1)?.text ?? '', draftTouchedByCaption: window.__t.captions.some((c) => c.draft !== window.__t.captions[0].draft), finalMs: window.__t.draftAt > window.__t.stopAt ? Math.round(window.__t.draftAt - window.__t.stopAt) : null, asr: window.__kohakoHome?.report?.asr ?? null }))
  }
  const seconds = Number(fs.readFileSync(`${AUDIO}/${audio}.sec`, 'utf8'))
  const say = async () => { await start(); await page.waitForTimeout(seconds * 1000 + 300); return stop() }
  try {
    await open()
    results[name] = (await run({ page, open, choose, ready, start, stop, say, check, ctx })) ?? {}
  } catch (e) { failures.push(`${name}: exception ${e}`) }
  check('外部への要求なし', external.length === 0, external)
  check('会話は送らない', count('/kohako/api/v1/messages') === 0)
  const heard = results[name]?.local?.draft
  if (heard) check('認識文を console に出さない', !logs.some((l) => l.includes(heard.slice(0, 6))))
  await page.screenshot({ path: `${OUT}/asr1388-${name}.png` }).catch(() => {})
  await browser.close()
}
const expected = (audio) => fs.readFileSync(`${AUDIO}/${audio}.txt`, 'utf8').trim()
/** 4 文字以上続けて合えば、その音声を読めたとみなす（精度は別に測る）。 */
const heardIt = (text, audio) => { const e = expected(audio); for (let i = 0; i + 4 <= e.length; i++) if (text.includes(e.slice(i, i + 4))) return true; return false }

for (const [label, device] of [['pc', { viewport: { width: 1280, height: 800 } }], ['android', devices['Pixel 7']]]) {
  // 既定は Haas。端末内の部品は読まない → 端末内を選ぶ → 認識・再読み込み・Haas へ戻す
  await scene(`${label}-switch`, { device }, async ({ page, open, choose, ready, say, check }) => {
    const haas = await say(), haasRequests = transcriptions()
    check('既定は Haas', haasRequests >= 1 && haas.draft !== '', haas)
    check('既定ではモデルも Worker も読まない', count(MODEL) === 0 && !hits.some((h) => /local-asr|chibi_asr/.test(h.path)))
    await page.fill('#message', '確認です'); await choose('local'); await ready()
    const firstLoad = await page.evaluate(() => window.__kohakoHome.report.asr.loads[0].ms), mark = hits.length
    const local = await say()
    check('端末内ではサーバーへ何も送らない', transcriptions() === haasRequests && !hits.slice(mark).some((h) => h.method !== 'GET' && h.bytes > 4000), hits.slice(mark))
    check('確定文だけを下書きに追記', local.draft.startsWith('確認です\n') && heardIt(local.draft, 'short') && local.draft.split('\n').length === 2, local)
    check('字幕が出て下書きに混ざらない', local.captions > 0 && !local.draftTouchedByCaption, local)
    await open(); hits = []
    check('再読み込み後も端末内', await page.evaluate(() => document.getElementById('pref-asr').value) === 'local')
    const again = await say()
    check('モデルを取り直さない・送らない', count(MODEL) === 0 && transcriptions() === 0 && heardIt(again.draft, 'short'), again)
    const workers = page.workers().length
    await choose('haas'); await page.waitForTimeout(300)
    check('Haas へ戻すと Worker を止める', page.workers().length === workers - 1, [workers, page.workers().length])
    const back = await say()
    check('Haas へ戻る', transcriptions() >= 1 && back.draft !== '', back)
    return { haas, firstLoad, local, again, back }
  })
}
// 長い話: 途中の区切りをまたいでも 1 回だけ確定する
await scene('long', { audio: 'long' }, async ({ choose, ready, say, check }) => {
  const haas = await say()
  await choose('local'); await ready(); hits = []
  const local = await say()
  const text = local.draft.slice(haas.draft.length + 1)
  check('最後まで 1 回で確定・送らない', heardIt(text.slice(-20), 'long') && !text.includes('\n') && uploads().length === 0, local)
  return { haas, local }
})
await scene('cancel', {}, async ({ page, choose, ready, start, check }) => {
  await choose('local'); await ready(); hits = []
  await start(); await page.waitForTimeout(2500); await page.click('#record-cancel'); await page.waitForTimeout(1500)
  const a = await page.evaluate(() => ({ draft: document.getElementById('message').value, caption: document.getElementById('dictation-caption').hidden }))
  await start(); await page.waitForTimeout(2500)
  await page.evaluate(() => { document.getElementById('record').click(); setTimeout(() => document.getElementById('record-cancel').click(), 20) }); await page.waitForTimeout(2500)
  const b = await page.evaluate(() => document.getElementById('message').value)
  check('録音中・確定待ちの取消で何も残らない', a.draft === '' && a.caption && b === '' && uploads().length === 0, { a, b })
})
await scene('captions-off', { query: '?captions=0' }, async ({ choose, ready, say, check }) => {
  await choose('local'); await ready()
  const r = await say(); check('字幕なしで確定', r.captions === 0 && heardIt(r.draft, 'short') && uploads().length === 0, r)
})
await scene('load-failure', {}, async ({ page, choose, start, say, check }) => {
  modelDown = true; await choose('local')
  await page.waitForFunction(() => /失敗しました/.test(document.getElementById('asr-status').textContent), null, { timeout: 30000 })
  await start().catch(() => {}); await page.waitForTimeout(2500)
  const r = await page.evaluate(() => ({ error: document.getElementById('error').textContent, record: document.getElementById('record').textContent, draft: document.getElementById('message').value }))
  check('失敗を示し、サーバーへ切り替えない', /この端末の中/.test(r.error) && r.record === '🎤' && r.draft === '' && uploads().length === 0, r)
  modelDown = false
  const retry = await say(); check('次の録音は準備からやり直す（話し始めを落とさない）', heardIt(retry.draft, 'short') && uploads().length === 0, retry)
  return { retry }
})
await scene('server-stt-down', {}, async ({ page, open, choose, ready, say, check }) => {
  sttDown = true; await open()
  check('Haas の端末では 🎤 が出ない', await page.evaluate(() => document.getElementById('record').hidden))
  await choose('local'); await ready()
  const r = await say(); check('端末内なら使え、字幕も出る', heardIt(r.draft, 'short') && r.captions > 0 && uploads().length === 0, r)
})
await scene('watch-blocked', { query: '?watch=1' }, async ({ page, choose, ready, check }) => {
  const at = () => page.evaluate(() => document.getElementById('watch').disabled)
  const before = await at(); await choose('local'); await ready(); const local = await at(); await choose('haas'); const after = await at()
  check('端末内の間だけ「画面を一緒に見る」を始められない', !before && local && !after, { before, local, after })
})
// 録音中・確定待ちに認識先を変えたら捨てる。以後の音声はどこへも送らない
await scene('switch-while-recording', {}, async ({ page, choose, ready, start, check }) => {
  const state = () => page.evaluate(() => ({ draft: document.getElementById('message').value, record: document.getElementById('record').textContent, status: document.getElementById('record-status').textContent, caption: document.getElementById('dictation-caption').hidden }))
  const dropped = (s) => s.draft === '' && s.record === '🎤' && s.caption && /破棄しました/.test(s.status)
  await start(); await page.waitForTimeout(1800)
  await choose('local'); await page.waitForTimeout(200); hits = []
  await page.waitForTimeout(2500)
  const a = await state(); check('Haas の録音中に端末内へ変えると破棄し、以後送らない', dropped(a) && transcriptions() === 0 && uploads().length === 0, { a, hits })
  await ready(); await start(); await page.waitForTimeout(1800)
  await choose('haas'); await page.waitForTimeout(2500)
  const b = await state(); check('端末内の録音中に Haas へ変えても、その録音は送らず破棄', dropped(b) && transcriptions() === 0 && uploads().length === 0, { b, hits })
})
// 同じ端末の別のタブ
await scene('two-tabs', {}, async ({ page, choose, start, check, ctx }) => {
  const other = await ctx.newPage()
  await other.goto(`http://localhost:${PORT}/kohako/home.html`)
  await other.waitForFunction(() => document.getElementById('connection').textContent.startsWith('接続中'), null, { timeout: 30000 })
  const set = (id, value) => other.evaluate(([i, v]) => { const s = document.getElementById(i); s.value = v; s.dispatchEvent(new Event('change', { bubbles: true })) }, [id, value])
  const asr = (p) => p.evaluate(() => [document.getElementById('pref-asr').value, JSON.parse(localStorage.getItem('kohako-home-prefs')).asr])
  await page.bringToFront(); await start(); await page.waitForTimeout(1800)
  await set('pref-asr', 'local'); await page.waitForTimeout(300); hits = []
  await page.waitForTimeout(2000)
  const rec = await page.evaluate(() => document.getElementById('record').textContent), a = await asr(page)
  check('別タブで端末内を選ぶと、このタブの録音を捨てて端末内になる', rec === '🎤' && a.join() === 'local,local' && transcriptions() === 0, { rec, a, hits })
  await page.evaluate(() => { const v = document.getElementById('pref-volume'); v.value = '55'; v.dispatchEvent(new Event('change', { bubbles: true })) })
  const b = await asr(page); check('ほかの設定を保存しても端末内のまま', b.join() === 'local,local', b)
  await choose('haas'); await other.waitForTimeout(300)
  const c = await asr(other); check('Haas へ戻すのも他のタブに届く', c.join() === 'haas,haas', c)
})
fs.writeFileSync(`${OUT}/asr1388.json`, JSON.stringify({ upstream: !!UPSTREAM, results, failures }, null, 1))
console.log(JSON.stringify({ scenes: Object.keys(results), failures, results }, null, 1))
server.close(); process.exit(failures.length ? 1 : 0)
