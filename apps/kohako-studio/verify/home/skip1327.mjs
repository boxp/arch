// BOXP-1327: 「読み上げをスキップ」で今の発言の残りだけを飛ばし、送信待ちが順に 1 回ずつ読まれるかを実ブラウザで確かめる。
// 期待値は vault の Projects/kohako-home/read-aloud-skip-spec.md から取る。会話の API は全部モック（実会話は送らない）。説明は docs/skip1327.md。
import { chromium } from 'playwright'
import fs from 'node:fs'
import path from 'node:path'
const out = process.argv[2] || '/out', origin = process.env.ORIGIN || 'http://localhost:8857'
const voices = (process.env.VOICES || 'kohaku,kohaku-html,chibi-mio,browser').split(',')
const bff = process.env.TTS_BFF, token = process.env.TOKEN_FILE ? fs.readFileSync(process.env.TOKEN_FILE, 'utf8').trim() : ''
fs.mkdirSync(out, { recursive: true })
// 区切りごとに長さ（＝バイト数）が違う無音の wav。長さから、どの文の音かを見分ける。
let serial = 0
const wav = () => { const rate = 8000, n = rate * 0.9 + 2 * ++serial, b = Buffer.alloc(44 + n); b.write('RIFF', 0); b.writeUInt32LE(36 + n, 4); b.write('WAVEfmt ', 8); b.writeUInt32LE(16, 16); b.writeUInt16LE(1, 20); b.writeUInt16LE(1, 22); b.writeUInt32LE(rate, 24); b.writeUInt32LE(rate, 28); b.writeUInt16LE(1, 32); b.writeUInt16LE(8, 34); b.write('data', 36); b.writeUInt32LE(n, 40); b.fill(128, 44); return b }
const REPLIES = {
  'あ': '赤い花が咲いています。朝の庭はとても静かで、鳥の声だけが聞こえてきますので、ゆっくり歩きながら季節の移り変わりを楽しむことができますね。赤い屋根の家まで行きましょう。',
  'い': '犬が走っています。楽しそうですね。', 'う': '海が見えます。波は穏やかです。',
}
const browser = await chromium.launch({ args: ['--use-gl=swiftshader', '--enable-unsafe-swiftshader', '--autoplay-policy=no-user-gesture-required', '--use-fake-device-for-media-stream', '--use-fake-ui-for-media-stream', ...(process.env.HOST_MAP ? [`--host-resolver-rules=MAP ${process.env.HOST_MAP}`, `--unsafely-treat-insecure-origin-as-secure=${origin}`] : [])] })
const results = {}, failures = []
/** 鳴らした音を「どの文か」つきで記録する。 */
function instrument({ fakeSpeech }) {
  const heard = (window.heard = []), bySize = new Map(), byUrl = new Map(), tag = new WeakMap()
  const name = (size) => bySize.get(size) ?? `?${size}`
  const begin = (text, seconds) => { const h = { text, at: performance.now(), seconds, end: null }; heard.push(h); return h }
  window.fetch = new Proxy(window.fetch, { apply: async (f, self, args) => {
    const r = await Reflect.apply(f, self, args)
    if (String(args[0]).endsWith('/v1/tts') && args[1]?.method === 'POST') { const size = (await r.clone().blob()).size; bySize.set(size, JSON.parse(args[1].body).text) }
    return r
  } })
  const post = Worker.prototype.postMessage, seen = new WeakSet(), asked = new Map()
  Worker.prototype.postMessage = function (m, ...rest) {
    if (m?.voice) { asked.set(m.id, m.text); (window.synth ??= []).push({ text: m.text, at: performance.now() }); if (!seen.has(this)) { seen.add(this); this.addEventListener('message', (e) => { if (e.data.ok) bySize.set(e.data.wav.byteLength, asked.get(e.data.id)) }) } }
    return post.call(this, m, ...rest)
  }
  const decode = BaseAudioContext.prototype.decodeAudioData
  BaseAudioContext.prototype.decodeAudioData = async function (b) { const size = b.byteLength, r = await decode.call(this, b); tag.set(r, size); return r }
  const start = AudioBufferSourceNode.prototype.start, stop = AudioBufferSourceNode.prototype.stop, live = new WeakMap()
  AudioBufferSourceNode.prototype.start = function (...a) { if (tag.has(this.buffer)) { const h = begin(name(tag.get(this.buffer)), this.buffer.duration); live.set(this, h); this.addEventListener('ended', () => { h.end ??= performance.now() }) } return start.apply(this, a) }
  AudioBufferSourceNode.prototype.stop = function (...a) { const h = live.get(this); if (h && h.end === null) h.end = performance.now(); return stop.apply(this, a) }
  const create = URL.createObjectURL
  URL.createObjectURL = (b) => { const u = create.call(URL, b); byUrl.set(u, b.size); return u }
  const play = HTMLMediaElement.prototype.play, pause = HTMLMediaElement.prototype.pause
  HTMLMediaElement.prototype.play = function () {
    const size = byUrl.get(this.src)
    if (size) this.addEventListener('playing', () => { const h = begin(name(size), this.duration); this.current = h; this.addEventListener('ended', () => { h.end ??= performance.now() }, { once: true }) }, { once: true })
    return play.call(this)
  }
  HTMLMediaElement.prototype.pause = function () { if (this.current && this.current.end === null) this.current.end = performance.now(); return pause.call(this) }
  if (fakeSpeech) {
    // headless Chromium には端末の声が無いので、実物と同じく非同期に始まり、cancel で error('canceled') が遅れて届く代わりを置く。
    let now = null
    const synth = { speak(u) { const mine = (now = { u }); mine.t = setTimeout(() => { mine.h = begin(u.text, 0.9); u.onstart?.(); mine.t = setTimeout(() => { mine.h.end = performance.now(); u.onend?.() }, 900) }, 400) },
      cancel() { const c = now; now = null; if (!c) return; clearTimeout(c.t); if (c.h && c.h.end === null) c.h.end = performance.now(); setTimeout(() => { c.u.onerror?.({ error: 'canceled' }); c.u.onend?.() }, 20) } }
    Object.defineProperty(window, 'speechSynthesis', { value: synth, configurable: true })
    window.SpeechSynthesisUtterance = class { constructor(t) { this.text = t } }
  }
}
async function scenario(label, { voice, viewport = { width: 1440, height: 900 }, latency = 300 }, body) {
  const checks = {}, errors = [], external = [], log = { messages: [], cancels: 0, notices: [], gate: {} }
  const check = (name, ok, detail) => { checks[name] = ok ? 'PASS' : `FAIL: ${JSON.stringify(detail ?? null)}`; if (!ok) failures.push(`${label}: ${name}`) }
  const ctx = await browser.newContext({ viewport, serviceWorkers: 'block', permissions: ['microphone'], hasTouch: viewport.width < 600 })
  await ctx.addInitScript((p) => localStorage.setItem('kohako-home-prefs', p), JSON.stringify({ voice: voice === 'kohaku-html' ? 'kohaku' : voice, mix: voice !== 'kohaku-html' }))
  await ctx.addInitScript(instrument, { fakeSpeech: voice === 'browser' })
  await ctx.route((u) => !u.href.startsWith(origin) && /^https?:/.test(u.protocol), (r) => { external.push(r.request().url()); return r.abort() })
  const replies = {}
  await ctx.route('**/kohako/api/v1/**', async (route) => {
    const req = route.request(), p = new URL(req.url()).pathname.split('/v1/')[1], json = (status, data) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(data) })
    if (p === 'me') return json(200, { authenticated: true })
    if (p === 'conversation') return json(200, { enabled: true, stt: true })
    if (p === 'status') return json(200, { schema: 'kohako-home-status/v1', quota: { state: 'ok', pools: [] }, tasks: { state: 'ok', inProgress: { total: 0, complete: true, byAgent: [], conflicts: [] } } })
    if (p === 'transcriptions') return json(200, { text: '録音した文' })
    if (p === 'tts' && req.method() === 'GET') return json(200, { available: true })
    if (p === 'tts') {
      if (bff) { const r = await fetch(`${bff}/kohako/api/v1/tts`, { method: 'POST', headers: { 'content-type': 'application/json', 'X-Kohako-Request': '1', authorization: `Bearer ${token}` }, body: req.postData() }); return route.fulfill({ status: r.status, contentType: r.headers.get('content-type') || 'audio/wav', body: Buffer.from(await r.arrayBuffer()) }).catch(() => {}) }
      await new Promise((r) => setTimeout(r, latency)); return route.fulfill({ status: 200, contentType: 'audio/wav', body: wav() }).catch(() => {})
    }
    if (p === 'notifications') return json(200, { items: log.notices, unread: log.notices.length })
    const n = /^notifications\/([^/]+)\/(announcing|announced|read)$/.exec(p)
    if (n) { if (n[2] === 'announced') log.notices.find((i) => i.eventId === decodeURIComponent(n[1])).announcedAt = new Date().toISOString(); return json(200, { claimed: true }) }
    if (p === 'messages' && req.method() === 'POST') { const b = req.postDataJSON(), id = b.requestId; log.messages.push({ text: b.text, at: Date.now() }); replies[id] = b.text; return json(202, { requestId: id, status: 'accepted' }) }
    const m = /^requests\/([^/]+)(\/cancel)?$/.exec(p)
    if (m?.[2]) { log.cancels++; return json(202, { status: 'cancelled' }) }
    if (m && replies[m[1]]) return log.gate[replies[m[1]]] ? json(200, { requestId: m[1], status: 'pending' }) : json(200, { requestId: m[1], status: 'done', reply: { text: REPLIES[replies[m[1]]] ?? 'はい。' } })
    return json(404, { error: 'not_found' })
  })
  const page = await ctx.newPage()
  page.on('pageerror', (e) => errors.push(String(e)))
  const h = {
    page, log, check, shot: (name) => page.screenshot({ path: path.join(out, `${name}.png`) }),
    say: async (t) => { await page.fill('#message', t); await page.click('#send') },
    state: (s, timeout = 60000) => page.waitForFunction((s) => window.__kohakoHome.state === s, s, { timeout }),
    heard: () => page.evaluate(() => window.heard.map((x) => ({ ...x }))),
    ui: () => page.evaluate(() => ({ state: window.__kohakoHome.state, hush: !document.getElementById('hush').hidden, label: document.getElementById('hush').textContent, resume: !document.getElementById('resume-speech').hidden, queue: !document.getElementById('queue').hidden, speech: document.getElementById('speech').checked, prefs: localStorage.getItem('kohako-home-prefs'), reply: document.getElementById('reply').textContent, log: document.getElementById('chatlog-list').textContent })),
    /** 「あ」の返答を待たせている間に送信待ちを積み、それから返答を届ける。 */
    begin: async (queued) => { log.gate['あ'] = true; await h.say('あ'); await h.state('thinking'); await page.waitForFunction(() => !document.getElementById('stop').hidden); for (const q of queued) await h.say(q); log.gate['あ'] = false; await h.state('speaking') },
    playing: (n = 1) => page.waitForFunction((n) => window.heard.length >= n, n, { timeout: 60000 }),
    skip: () => page.evaluate(() => { const b = document.getElementById('hush'); if (b.hidden) throw Error('button hidden'); window.skippedAt = performance.now(); window.skippedWall = Date.now(); window.prefsBefore = localStorage.getItem('kohako-home-prefs'); b.click() }),
  }
  try {
    await page.goto(`${origin}/kohako/home.html?acting=0&face=static&daypart=day`)
    await page.waitForFunction(() => !document.querySelector('#send').disabled, null, { timeout: 30000 })
    await page.evaluate(() => { const s = document.getElementById('speech'); if (!s.checked) s.click() })
    await body(h)
  } catch (e) { check('例外なし', false, String(e.message)); await h.shot(`error-${label}`).catch(() => {}) }
  check('外部通信 0 件', !external.length, external); check('ページのエラー 0 件', !errors.length, errors)
  results[label] = { checks, sent: log.messages.map((m) => m.text), heard: await h.heard().catch(() => null) }
  console.log(label, Object.values(checks).every((x) => x === 'PASS') ? 'PASS' : JSON.stringify(checks))
  await ctx.close()
}
const plain = (s) => s.replace(/\s/g, '')
const joined = (hs) => plain(hs.map((x) => x.text).join(''))
/** スキップの後、「い」「う」が全文 1 回ずつ順に読まれ、「あ」は鳴らず、音が重ならないこと。 */
async function verifyQueueDrained(h, before) {
  const { page, check, log } = h
  const wall = await page.evaluate(() => window.skippedWall), at = await page.evaluate(() => window.skippedAt)
  await page.waitForFunction(() => document.getElementById('queue').hidden && window.__kohakoHome.state === 'done' && document.getElementById('reply').textContent.includes('海が見えます'), null, { timeout: 90000 }).catch(() => {})
  await page.waitForTimeout(700)
  const hs = await h.heard(), after = hs.slice(before), ui = await h.ui()
  check('送信は あ・い・う を 1 回ずつこの順', log.messages.map((m) => m.text).join('') === 'あいう', log.messages)
  check('スキップから 1 秒以内に次を送る', log.messages[1] && log.messages[1].at - wall < 1000, log.messages[1] && log.messages[1].at - wall)
  check('後続を全文 1 回ずつ順に読み、古い音は鳴らない', joined(after) === plain(REPLIES['い'] + REPLIES['う']), after.map((x) => x.text))
  check('鳴っていた音はその場で止まる', hs.slice(0, before).every((x) => x.end !== null && x.end <= at + 50), hs.slice(0, before).map((x) => [x.text.slice(0, 5), x.end - at]))
  check('音が重ならない', hs.every((x, i) => !i || (hs[i - 1].end !== null && x.at >= hs[i - 1].end - 30)), hs.map((x) => [x.at, x.end]))
  check('最後は待機へ戻り「続きから読む」を出さない', ui.state === 'done' && !ui.resume && !ui.hush, ui.state)
  check('読み上げ設定を変えない', ui.speech && !!ui.prefs && ui.prefs === (await page.evaluate(() => window.prefsBefore)), ui)
  check('会話履歴に飛ばした返答の全文が残る', plain(ui.log).includes('赤い屋根の家まで行きましょう。'), ui.log.length)
  check('処理の停止は送らない', log.cancels === 0, log.cancels)
}
for (const voice of voices) {
  await scenario(`${voice}-合成中`, { voice, latency: 900 }, async (h) => { await h.begin(['い', 'う']); const n = (await h.heard()).length; h.check('まだ鳴っていない', n === 0, n); await h.skip(); await verifyQueueDrained(h, 0) })
  await scenario(`${voice}-再生中`, { voice }, async (h) => {
    await h.begin(['い', 'う']); await h.playing(); await h.page.waitForTimeout(150)
    const ui = await h.ui(); h.check('ボタンは「読み上げをスキップ」', ui.hush && ui.label === '読み上げをスキップ', ui.label)
    if (voice === voices[0]) await h.shot('button-pc')
    const n = (await h.heard()).length; await h.skip(); await verifyQueueDrained(h, n)
  })
  await scenario(`${voice}-終了直前`, { voice }, async (h) => {
    await h.begin(['い', 'う'])
    // 「あ」の最後の区切りが鳴り終わる約 30ms 前に、ページの中から押す。
    await h.page.evaluate((end) => new Promise((resolve, reject) => { const t0 = performance.now(), tick = () => { const last = window.heard.at(-1); if (performance.now() - t0 > 60000) return reject(Error('timeout')); if (last?.text.trim().endsWith(end) && performance.now() >= last.at + last.seconds * 1000 - 30) { const b = document.getElementById('hush'); window.skippedAt = performance.now(); window.skippedWall = Date.now(); window.prefsBefore = localStorage.getItem('kohako-home-prefs'); window.wasHidden = b.hidden; b.click(); return resolve() } setTimeout(tick, 4) }; tick() }), '行きましょう。')
    h.check('押した時点でまだ読み上げ中', !(await h.page.evaluate(() => window.wasHidden)))
    const n = (await h.heard()).filter((x) => plain(REPLIES['あ']).includes(plain(x.text))).length
    await verifyQueueDrained(h, n)
  })
  await scenario(`${voice}-次がない`, { voice }, async (h) => {
    await h.begin([]); await h.playing(); const n = (await h.heard()).length; await h.skip(); await h.page.waitForTimeout(2500)
    const ui = await h.ui()
    h.check('待機へ戻り、音は鳴らず「続きから読む」を出さない', ui.state === 'done' && !ui.resume && !ui.hush && (await h.heard()).length === n, ui)
    h.check('返答の文は残る', ui.reply.includes('赤い花'), ui.reply)
    await h.say('い'); await h.playing(n + 1); await h.state('done')
    h.check('次の発言はふつうに読む', joined((await h.heard()).slice(n)) === plain(REPLIES['い']), await h.heard())
  })
}
const voice = voices[0]
await scenario('スマホ幅・連打', { voice, viewport: { width: 412, height: 915 }, latency: 50 }, async (h) => {
  await h.begin(['い', 'う']); await h.playing(); await h.shot('button-mobile')
  const n = (await h.heard()).length, box = await h.page.locator('#hush').boundingBox()
  await h.page.evaluate(() => { window.skippedAt = performance.now(); window.skippedWall = Date.now(); window.prefsBefore = localStorage.getItem('kohako-home-prefs') })
  const x = box.x + box.width / 2, y = box.y + box.height / 2
  await h.page.touchscreen.tap(x, y); await h.page.evaluate(() => { window.skippedAt = performance.now() }); await h.page.waitForTimeout(180); await h.page.touchscreen.tap(x, y)
  await verifyQueueDrained(h, n)
})
await scenario('読み上げOFF→続きから読む→スキップ', { voice }, async (h) => {
  await h.begin(['い', 'う']); await h.playing(); await h.page.evaluate(() => document.getElementById('speech').click()); await h.page.waitForTimeout(1200)
  const ui = await h.ui(); h.check('OFF は今までどおり止めて送信待ちを保留', ui.resume && ui.queue && h.log.messages.length === 1, ui)
  const m = (await h.heard()).length; await h.page.click('#resume-speech'); await h.playing(m + 1)
  const n = (await h.heard()).length; await h.skip(); await verifyQueueDrained(h, n)
})
await scenario('通知', { voice }, async (h) => {
  const notify = (id, body) => h.log.notices.push({ eventId: `event-1327-${id}`, source: 'hermes-cron', title: `通知${id}`, body, receivedAt: new Date().toISOString() })
  const refresh = () => h.page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')))
  notify('甲', '甲の本文です。'.repeat(12)); await refresh(); await h.playing(); notify('乙', '乙の本文です。'); await refresh()
  const n = (await h.heard()).length; await h.skip()
  await h.page.waitForFunction(() => document.getElementById('reply').textContent.includes('通知乙'), null, { timeout: 45000 }); await h.playing(n + 1); await h.state('done')
  const after = joined((await h.heard()).slice(n)); h.check('次の通知を全文 1 回読み、前の通知は鳴らない', after.includes('乙の本文です。') && !after.includes('甲') && after.split('乙の本文').length === 2, after)
})
await scenario('通知がすぐ始まる連打', { voice, latency: 50 }, async (h) => {
  await h.begin([]); await h.playing()
  h.log.notices.push({ eventId: 'event-1327-丙', source: 'hermes-cron', title: '通知丙', body: '丙の本文です。', receivedAt: new Date().toISOString() })
  await h.page.evaluate(() => document.dispatchEvent(new Event('visibilitychange'))); await h.page.waitForTimeout(300)
  const n = (await h.heard()).length
  // 1 回目の後、通知の読み上げが始まってボタンが出た瞬間に 2 回目を押す。
  const gap = await h.page.evaluate(() => new Promise((resolve) => { const b = document.getElementById('hush'), t0 = performance.now(); b.click(); const tick = () => { const t = performance.now() - t0; if (!b.hidden && document.getElementById('reply').textContent.includes('通知丙')) { b.click(); return resolve(t) } if (t > 45000) return resolve(null); setTimeout(tick, 4) }; tick() }))
  h.check('2 回目は連打の間隔（0.5 秒未満）で、次の読み上げに当たった', gap !== null && gap < 450, gap)
  await h.playing(n + 1).catch(() => {}); await h.state('done')
  const after = joined((await h.heard()).slice(n)); h.check('連打しても次の通知を全文 1 回読む', after.split('丙の本文です。').length === 2 && !after.includes('赤い'), after)
})
await scenario('停止と録音終了', { voice }, async (h) => {
  h.log.gate['あ'] = true; await h.say('あ'); await h.page.waitForFunction(() => !document.getElementById('stop').hidden); await h.page.click('#stop'); await h.page.waitForTimeout(300)
  h.check('「停止」は処理の停止を送る', h.log.cancels === 1, h.log.cancels)
  h.log.gate['あ'] = false; await h.state('speaking'); await h.playing(); await h.page.click('#record'); await h.page.waitForFunction(() => document.getElementById('record').textContent.includes('録音終了')); await h.page.waitForTimeout(1200)
  const ui = await h.ui(), n = (await h.heard()).length
  h.check('録音を始めると読み上げが止まり、自動で再開しない', !ui.hush && ui.resume && ui.state === 'listening', ui)
  await h.page.click('#record'); await h.page.waitForFunction(() => document.getElementById('message').value.includes('録音した文'), null, { timeout: 15000 })
  h.check('「録音終了」で文字になり、音は鳴らない', (await h.heard()).length === n)
})
fs.writeFileSync(path.join(out, 'result.json'), JSON.stringify({ origin, browser: browser.version(), results, failures }, null, 1))
console.log(JSON.stringify({ scenarios: Object.keys(results).length, checks: Object.values(results).reduce((n, r) => n + Object.keys(r.checks).length, 0), failures }, null, 1))
await browser.close()
process.exit(failures.length ? 1 : 0)
