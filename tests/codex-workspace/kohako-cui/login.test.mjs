import assert from 'node:assert/strict'
import nodeFs, { chmodSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, renameSync, statSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { test } from 'node:test'
import { createApi } from '../../../docker/codex-workspace/kohako-cui/src/api.mjs'
import { createApp } from '../../../docker/codex-workspace/kohako-cui/src/app.mjs'
import { createDevice, deviceFile, signedText } from '../../../docker/codex-workspace/kohako-cui/src/device.mjs'
import { fetchModels } from '../../../docker/codex-workspace/kohako-cui/src/engine.mjs'
import { createKeys } from '../../../docker/codex-workspace/kohako-cui/src/keys.mjs'
import { createLogin } from '../../../docker/codex-workspace/kohako-cui/src/login.mjs'
import { qrLines } from '../../../docker/codex-workspace/kohako-cui/src/qr.mjs'
import { createSpeech } from '../../../docker/codex-workspace/kohako-cui/src/speech.mjs'
import { width } from '../../../docker/codex-workspace/kohako-cui/src/text.mjs'
import { cliGate, createFakeAccess, ORIGIN, STORE } from './fake-access.mjs'
import { createFakeBff } from './fake-bff.mjs'
import { createFakeHome } from './fake-home.mjs'

const turn = () => new Promise((r) => setImmediate(r))
const until = async (ok) => {
  for (let i = 0; i < 2000 && !ok(); i++) await turn()
  assert.ok(ok(), '条件が成り立たないまま終わった')
}
function setup(over = {}) {
  let clock = Date.UTC(2026, 11, 26, 3, 0)
  const now = () => clock
  const access = createFakeAccess({ now })
  const opened = []
  const login = createLogin({
    origin: ORIGIN, store: STORE, fetch: access.fetch, now,
    sleep: async (ms) => { clock += ms; await turn() },
    open: (url) => opened.push(url), ...over,
  })
  return { access, login, opened, now, tick: (ms) => { clock += ms } }
}
// biome-ignore lint/suspicious/noControlCharactersInRegex: 色の指定を除く
const plain = (s) => s.replace(/\x1b\[[0-9;]*m/g, '')

test('本人がブラウザで通すと、証明が付いた要求になる。組織用の証明は残さない', async () => {
  const t = setup()
  assert.equal(await t.login.headers(), null)
  const done = t.login.start()
  await until(() => t.login.state.phase === 'waiting')
  assert.match(t.login.state.url, /^https:\/\/kohako-home\.example\/kohako\/cli\?a=(ab){32}&k=[\w-]{43}$/)
  assert.deepEqual(t.opened, [t.login.state.url])
  assert.equal(t.access.browse(t.login.state.url), 'transferred')
  const token = t.access.issued.at(-1)
  assert.equal(await done, true)
  assert.equal(t.login.state.phase, 'in')
  assert.deepEqual(await t.login.headers(), { 'cf-access-token': token })
  assert.ok(!JSON.stringify(t.login.state).includes(token), '画面用の状態に証明を入れない')
})

test('通信が切れていても、戻ったら続きから進む', async () => {
  const t = setup()
  t.access.down = 3
  const done = t.login.start()
  await until(() => t.login.state.phase === 'waiting')
  t.access.down = 3
  await turn()
  t.access.browse(t.login.state.url)
  assert.equal(await done, true)
})

test('10 分で待つのをやめる。やり直すと別の URL になる', async () => {
  const t = setup()
  const first = t.login.start()
  await until(() => t.login.state.phase === 'waiting')
  const old = t.login.state.url
  assert.equal(await first, false)
  assert.equal(t.login.state.phase, 'failed')
  const second = t.login.start()
  await until(() => t.login.state.phase === 'waiting')
  assert.notEqual(t.login.state.url, old)
  t.access.browse(t.login.state.url)
  assert.equal(await second, true)
})

test('やり直した後は、前の URL で通しても使わない', async () => {
  const t = setup()
  const first = t.login.start()
  await until(() => t.login.state.phase === 'waiting')
  const old = t.login.state.url
  const second = t.login.start()
  assert.equal(await first, false)
  await until(() => t.login.state.phase === 'waiting' && t.login.state.url !== old)
  t.access.browse(old)
  for (let i = 0; i < 20; i++) await turn()
  assert.equal(t.login.state.phase, 'waiting')
  t.access.browse(t.login.state.url)
  assert.equal(await second, true)
})

test('別のアプリの証明・期限切れの証明は使わない', async () => {
  for (const claims of [{ aud: ['cd'.repeat(32)] }, { exp: 1 }]) {
    const t = setup()
    const done = t.login.start()
    await until(() => t.login.state.phase === 'waiting')
    t.access.browse(t.login.state.url, { claims })
    assert.equal(await done, false)
    assert.equal(t.login.state.phase, 'failed')
    assert.equal(await t.login.headers(), null)
  }
})

test('24 時間で切れたら、証明を付けず「ログイン切れ」になる', async () => {
  const t = setup()
  const done = t.login.start()
  await until(() => t.login.state.phase === 'waiting')
  t.access.browse(t.login.state.url)
  await done
  t.tick(86_400_001)
  assert.equal(await t.login.headers(), null)
  let asked = 0
  const api = createApi({ base: 'https://x/', headers: t.login.headers, fetch: async () => { asked++; return new Response('{}') } })
  assert.equal((await api.transcript()).status, 401)
  assert.equal(asked, 0)
})

test('家にログイン済みのブラウザでも、未ログインのブラウザでも、証明が渡る', async () => {
  for (const signedIn of [true, false]) {
    const t = setup()
    const done = t.login.start()
    await until(() => t.login.state.phase === 'waiting')
    assert.equal(t.access.browse(t.login.state.url, { signedIn }), 'transferred')
    assert.equal(await done, true)
  }
})

test('案内口は、形の違う値を断る', () => {
  const k = 'A'.repeat(43), a = 'ab'.repeat(32), at = (q) => cliGate(`${ORIGIN}/kohako/cli?${q}`)
  assert.match(at(`a=${a}&k=${k}`), /^\/cdn-cgi\/access\/cli\?/)
  for (const q of ['', `a=${a}`, `k=${k}`, `a=${a}&k=${k}A`, `a=${a}&k=${k}%26x`, `a=${a.toUpperCase()}&k=${k}`, `a=${a}&k=https://evil.example/`]) assert.equal(at(q), null, q)
})

test('失敗の理由が分かれる: 時間切れ・別のアプリ・期限切れ・読めない応答', async () => {
  const reason = async (act) => {
    const t = setup()
    const done = t.login.start()
    await until(() => t.login.state.phase === 'waiting')
    act(t)
    assert.equal(await done, false)
    return t.login.state.reason
  }
  assert.equal(await reason(() => {}), 'timeout')
  assert.equal(await reason((t) => t.access.browse(t.login.state.url, { claims: { aud: ['cd'.repeat(32)] } })), 'other-app')
  assert.equal(await reason((t) => t.access.browse(t.login.state.url, { claims: { exp: 1 } })), 'expired')
  assert.equal(await reason((t) => { t.access.broken = true }), 'unreadable')
})

test('待つ間に受け取り口へつながらないと「切断中」と出て、戻ると進む', async () => {
  const t = screenSetup()
  t.app.signIn()
  await until(() => t.login.state.phase === 'waiting')
  t.access.down = 5
  await until(() => /切断中/.test(t.lines(30, 120)[0]))
  await until(() => /ログイン待ち/.test(t.lines(30, 120)[0]))
  t.access.browse(t.login.state.url)
  await until(() => t.login.state.phase === 'in')
})

test('ログイン待ちの画面は、家が開いただけでは終わりでないと伝える', async () => {
  const t = screenSetup()
  t.app.signIn()
  await until(() => t.login.state.phase === 'waiting')
  assert.match(t.lines(40, 120).join('').replace(/\s/g, ''), /家の画面が開いただけなら/)
  await until(() => t.login.state.phase === 'failed')
  assert.match(t.lines(26, 60).join('\n'), /10 分/)
})

function screenSetup(over = {}, onQuit) {
  const t = setup()
  const bff = createFakeBff({ now: t.now })
  bff.loggedIn = false
  const api = {
    send: async (m) => bff.receive(m), request: async (id) => bff.lookup(id),
    transcript: async () => (bff.loggedIn ? bff.transcript() : { status: 401, body: {} }),
    cancel: async () => ({ status: 202, body: {} }), recheck: async () => ({ status: 409, body: {} }), ...over,
  }
  let naps = 0
  const app = createApp({ api, login: t.login, now: t.now, onQuit, sleep: () => new Promise((r) => { if (++naps < 5000) setImmediate(r) }) })
  const keys = createKeys()
  return { ...t, bff, app, type: (s) => keys.feed(Buffer.from(s)).forEach(app.input), lines: (r, c) => app.render(r, c).lines.map(plain) }
}

test('ログイン画面: IS01 の端末（120×30）には QR と URL が入り、60×26 でも QR が入る', async () => {
  const t = screenSetup()
  t.app.signIn()
  await until(() => t.login.state.phase === 'waiting')
  for (const [rows, cols, qr] of [[30, 120, true], [30, 60, true], [26, 60, true], [25, 60, false], [10, 20, false]]) {
    const lines = t.lines(rows, cols)
    assert.equal(lines.length, rows)
    for (const l of lines) assert.ok(width(l) <= cols, `${cols} 桁を超えた: ${l}`)
    assert.equal(/[▀▄█]/.test(lines.join('')), qr, `${cols}×${rows}`)
  }
  const joined = t.lines(25, 60).join('').replace(/\s/g, '')
  assert.ok(joined.includes(t.login.state.url))
  t.login.cancel()
})

test('送信中にログインが切れても、入り直すと同じ発言が 1 回だけ届く', async () => {
  const t = screenSetup()
  t.app.signIn()
  await until(() => t.login.state.phase === 'waiting')
  t.access.browse(t.login.state.url)
  t.bff.loggedIn = true
  await until(() => t.login.state.phase === 'in')
  await until(() => /待機中/.test(t.lines(26, 60)[0]))
  t.bff.loggedIn = false
  t.type('hello\r')
  await until(() => /ログイン切れ/.test(t.lines(26, 60)[0]))
  assert.match(t.lines(26, 60).at(-1), /\^L/)
  t.type('\x0c')
  await until(() => t.login.state.phase === 'waiting')
  t.access.browse(t.login.state.url)
  t.bff.loggedIn = true
  await until(() => t.bff.runs === 1 && /待機中/.test(t.lines(26, 60)[0]))
  assert.match(t.lines(26, 60).join('\n'), /返事: hello/)
  assert.equal(t.bff.runs, 1)
})

/** 結果の分からない発言が 1 件残った画面で、^R がログイン切れで断られるところまで進める。 */
async function rejectedRecheck() {
  const requestId = 'r1'
  let ok = true, down = false, done = false
  const calls = []
  const api = {
    transcript: async () => (down ? { status: 0, body: {} } : ok ? { status: 200, body: { items: [], ...(done ? {} : { active: { requestId } }) } } : { status: 401, body: {} }),
    request: async () => { done = true; return { status: 200, body: { requestId, status: 'unknown', error: 'delivery_unconfirmed', retryable: true } } },
    recheck: async (id) => { calls.push(id); return { status: ok ? 202 : 401, body: {} } },
    send: async () => assert.fail('新しい発言は作らない'), cancel: async () => ({ status: 202, body: {} }),
  }
  const t = screenSetup(api)
  await t.app.refresh()
  await until(() => done && !t.app.sender.busy)
  ok = false
  t.type('\x12')
  await until(() => /ログイン切れ/.test(t.lines(26, 60)[0]))
  t.type('\x0c')
  await until(() => t.login.state.phase === 'waiting')
  return { ...t, calls, set: (v) => { ({ ok = ok, down = down } = v) } }
}

test('^R がログイン切れで断られても、入り直すと「ログイン切れ」が消え、もう一度 ^R できる', async () => {
  const t = await rejectedRecheck()
  t.set({ ok: true })
  t.access.browse(t.login.state.url)
  await until(() => t.login.state.phase === 'in')
  await until(() => /待機中/.test(t.lines(26, 60)[0]))
  assert.doesNotMatch(t.lines(26, 60).at(-1), /\^L/)
  t.type('\x12')
  await until(() => t.calls.length === 2)
  assert.deepEqual(t.calls, ['r1', 'r1'])
})

test('入り直した直後に通信が切れたら「ログイン切れ」ではなく「切断中」と出る', async () => {
  const t = await rejectedRecheck()
  t.set({ ok: true, down: true })
  t.access.browse(t.login.state.url)
  await until(() => t.login.state.phase === 'in')
  await until(() => /切断中/.test(t.lines(26, 60)[0]))
})

test('ログイン画面の ^C 2 回は、返事を待つ間でも停止ではなく終了', async () => {
  let cancels = 0, quits = 0
  const t = screenSetup({
    transcript: async () => ({ status: 200, body: { items: [], active: { requestId: 'r1' } } }),
    request: async () => ({ status: 200, body: { requestId: 'r1', status: 'pending' } }),
    cancel: async () => { cancels++; return { status: 202, body: {} } },
  }, () => quits++)
  await t.app.refresh()
  await until(() => t.app.sender.state.phase === 'tracking')
  t.type('\x0c')
  await until(() => t.login.state.phase === 'waiting')
  t.type('\x03')
  assert.equal(quits, 0)
  assert.match(t.lines(26, 60).join('\n'), /もう一度押すと終わります/)
  t.type('\x03')
  assert.deepEqual([quits, cancels], [1, 0])
  t.login.cancel()
})

test('ログイン画面は Esc で閉じて、書きかけに戻れる', async () => {
  const t = screenSetup()
  await t.app.refresh()
  t.type('draft')
  t.type('\x0c')
  await until(() => t.login.state.phase === 'waiting')
  t.type('x')
  t.app.input({ key: 'escape' })
  await until(() => t.login.state.phase === 'out')
  assert.match(t.lines(26, 60).join('\n'), /> draft\n/)
})

test('QR は全部の行が同じ桁数で、まわりに 2 目盛り以上の余白がある', () => {
  const lines = qrLines(`${ORIGIN}/kohako/cli?a=${'ab'.repeat(32)}&k=${'A'.repeat(43)}`).map(plain)
  assert.equal(new Set(lines.map(width)).size, 1)
  assert.ok(lines.length <= 25)
  assert.match(lines[0], /^ +$/)
  for (const l of lines) assert.match(l, /^ {2}.* {2}$/)
})

// ---- 登録した端末（BOXP-1557）。番号は vault Projects/is01/kohako-cui-trusted-device.md の決まり ----

const DAY = 86_400_000
/** 家 1 つと端末 1 台。open() は CLI を開き直すこと（メモリは空、ファイルだけが残る）。 */
function deviceSetup({ skew = 0 } = {}) {
  let clock = Date.UTC(2026, 11, 26, 3, 0)
  const now = () => clock, home = createFakeHome({ now })
  const file = join(mkdtempSync(join(tmpdir(), 'kohako-device-')), 'state', 'kohako', 'device.json')
  const own = () => clock + skew
  /** PC の既定のブラウザ。live なら、本人のログインが残っていて、開くだけで通る。 */
  const browser = { live: false, opened: 0 }
  function open({ fs, onQuit, onChange, voice = false } = {}) {
    // 家の応答の時刻で、時計のずれを知る（main.mjs の timed と同じ）。
    let naps = 0, known = 0
    const timed = async (url, init) => {
      const res = await home.fetch(url, init)
      known = -skew
      return res
    }
    const sleep = (ms) => new Promise((r) => { if (++naps < 30_000) { if (ms >= 3000) clock += ms; setImmediate(r) } })
    const login = createLogin({
      origin: ORIGIN, store: STORE, fetch: home.access.fetch, now: own, sleep,
      open: (url) => { browser.opened++; if (browser.live) home.access.browse(url) },
    })
    // 新しく作ったファイルの時刻も、試験の時計に合わせる。
    const openSync = (path, flags, mode) => {
      const fd = (fs ?? nodeFs).openSync(path, flags, mode)
      if (flags === 'wx') nodeFs.futimesSync(fd, own() / 1000, own() / 1000)
      return fd
    }
    const device = createDevice({ origin: ORIGIN, file, now: own, fs: { ...nodeFs, ...fs, openSync }, onGone: (left) => app.deviceGone(left) })
    const api = createApi({ base: `${ORIGIN}/kohako/api/v1/`, headers: login.headers, device, fetch: timed })
    const app = createApp({ api, login, device, deviceName: 'is01', now: own, serverNow: () => own() + known, onQuit, onChange, makeSpeech: voice ? (onChange) => createSpeech({ findPlayer: async () => ({}), loadEngine: () => fetchModels(api.download, [{ path: 'voice-g' }]), onChange }) : null, sleep: () => new Promise((r) => { if (++naps < 30_000) setImmediate(r) }) })
    const keys = createKeys()
    const cli = {
      app, api, login, device,
      type: (s) => keys.feed(Buffer.from(s)).forEach(app.input),
      screen: (r = 30, c = 120) => app.render(r, c).lines.map(plain).join('\n'),
      settle: async () => { for (let i = 0; i < 40; i++) await new Promise((r) => setTimeout(r, 0)) },
      /** 本人がスマホで QR を通す。 */
      async qr() {
        if (login.state.phase !== 'waiting') cli.type('\x0c')
        await until(() => login.state.phase === 'waiting')
        home.access.browse(login.state.url)
        await until(() => login.state.phase === 'in')
        await cli.settle()
      },
      async enroll(name) {
        cli.type('\x07')
        if (name) cli.type(`\x15${name}`)
        clock += 1000
        cli.type('\r')
        await cli.settle()
        // 結果を読む間。この間の Enter は、押し続けた分とみなされて効かない。
        clock += 1000
      },
    }
    app.start()
    return cli
  }
  return { home, file, browser, open, now, tick: (ms) => { clock += ms }, saved: () => JSON.parse(readFileSync(file, 'utf8')) }
}
/** QR を通して登録したところまで。 */
async function enrolled(over) {
  const t = deviceSetup(over)
  const cli = t.open()
  await cli.qr()
  await cli.enroll('IS01')
  assert.equal(t.home.devices.size, 1)
  return { ...t, first: cli }
}

test('決まり 1・2・7: QR を通して ^G → 名前 → Enter。開き直すと QR は出ず、会話が出る', async () => {
  const t = deviceSetup()
  t.home.bff.receive({ requestId: 'old', text: '昨日の話', expiresAt: t.now() + 1000 })
  const cli = t.open()
  await cli.qr()
  assert.ok(!existsSync(t.file), '登録する前にファイルを置いている')
  cli.type('\x07')
  assert.match(cli.screen(), /90 日/)
  assert.match(cli.screen(), /device\.json/)
  assert.match(cli.screen(), /名前: is01/)
  assert.equal(t.home.devices.size, 0, 'Enter の前に登録している')
  cli.type('\x15IS01\r')
  await cli.settle()
  assert.match(cli.screen(), /登録しました/)
  assert.deepEqual([...t.home.devices.values()].map((d) => d.name), ['IS01'])
  assert.equal(statSync(t.file).mode & 0o777, 0o600)
  assert.equal(statSync(dirname(t.file)).mode & 0o777, 0o700)
  assert.deepEqual(readdirSync(dirname(t.file)), ['device.json'], '書きかけのファイルを残している')
  const sent = JSON.parse(t.home.log.find((r) => r.method === 'POST' && r.route === 'cli-devices').body)
  assert.deepEqual(Object.keys(sent).sort(), ['name', 'publicKey'])
  const kept = readFileSync(t.file, 'utf8')
  for (const secret of [t.home.access.issued.at(-1), 'ORG-SECRET', '昨日の話']) assert.ok(!kept.includes(secret), '残してはいけない物がファイルにある')

  t.tick(3 * DAY)
  const again = t.open()
  await again.settle()
  assert.equal(again.login.state.phase, 'out', 'QR を出している')
  assert.match(again.screen(), /昨日の話/)
  assert.match(again.screen(), /登録端末/)
  assert.equal(t.home.log.at(-1).by, 'IS01')
})

test('決まり 21: 名前が長くても、登録できたことと、次から QR が要らないことを、小さな画面で最後まで読める', async () => {
  const t = deviceSetup(), name = 'あ'.repeat(32)
  const cli = t.open()
  await cli.qr()
  cli.type(`\x07\x15${name}`)
  t.tick(1000)
  cli.type('\r')
  await cli.settle()
  assert.ok(cli.screen(26, 60).replace(/\s/g, '').includes(`「${name}」として登録しました。次からはQRなしで開けます。`), cli.screen(26, 60))
})

test('決まり 1: QR を通していない時の ^G は、登録せずに案内だけを出す', async () => {
  const t = deviceSetup()
  const cli = t.open()
  await until(() => cli.login.state.phase === 'waiting')
  cli.app.input({ key: 'escape' })
  cli.type('\x07')
  await cli.settle()
  assert.match(cli.screen(), /\^L でログインしてから登録できます/)
  cli.type('\r')
  await cli.settle()
  assert.equal(t.home.devices.size, 0)
})

test('決まり 1: 24 時間で切れた後の ^G でも登録できない', async () => {
  const t = deviceSetup()
  const cli = t.open()
  await cli.qr()
  t.tick(DAY + 1000)
  cli.type('\x07')
  assert.match(cli.screen(), /\^L でログインしてから登録できます/)
})

test('登録しなければ、何も書かず、開き直すと今までどおり QR が出る', async () => {
  const t = deviceSetup()
  const cli = t.open()
  await cli.qr()
  cli.type('\x07')
  cli.app.input({ key: 'escape' })
  cli.type('hello\r')
  await cli.settle()
  assert.match(cli.screen(), /返事: hello/)
  assert.ok(!existsSync(dirname(t.file)))
  const again = t.open()
  await until(() => again.login.state.phase === 'waiting')
  assert.ok(t.home.log.every((r) => r.by === 'owner'))
})

test('決まり 4: 登録の応答が途中で切れても、もう一度 Enter で同じ鍵のまま 1 台だけ登録される', async () => {
  const t = deviceSetup()
  const cli = t.open()
  await cli.qr()
  t.home.lose = 'cli-devices'
  await cli.enroll('IS01')
  assert.match(cli.screen(), /もう一度 Enter/)
  assert.ok(!existsSync(t.file))
  cli.type('\r')
  await cli.settle()
  assert.equal(t.home.devices.size, 1)
  assert.equal(t.saved().id, [...t.home.devices.keys()][0])
})

test('決まり 4: 登録が生きている端末で ^G をもう一度 → 台数も番号も増えず、期限が延びる', async () => {
  const t = await enrolled()
  t.tick(20 * DAY)
  const cli = t.open()
  await cli.qr()
  const before = t.saved()
  cli.type('\x07')
  assert.match(cli.screen(), /IS01/)
  cli.type('\r')
  await cli.settle()
  assert.equal(t.home.devices.size, 1)
  assert.deepEqual([t.saved().id, t.saved().key], [before.id, before.key])
  assert.equal([...t.home.devices.values()][0].until, t.now() + 90 * DAY)
  assert.equal([...t.home.devices.values()][0].name, 'IS01')
})

test('決まり 4: 失効した後の登録し直しは、新しい鍵になる。前の鍵の写しでは入れない', async () => {
  const t = await enrolled()
  const cli = t.open()
  await cli.qr()
  const copy = t.saved()
  t.home.devices.clear()
  cli.type('\x07\r')
  await cli.settle()
  assert.match(cli.screen(), /名前: IS01[^]*この端末の登録が消されていました。もう一度 Enter/)
  assert.equal(t.home.devices.size, 0, '確かめずに登録し直している')
  assert.ok(!existsSync(t.file))
  t.tick(1000)
  cli.type('\r')
  await cli.settle()
  assert.deepEqual([...t.home.devices.values()].map((d) => d.name), ['IS01'])
  assert.notEqual(t.saved().key, copy.key)
  writeFileSync(t.file, JSON.stringify(copy))
  const thief = t.open()
  await until(() => thief.login.state.phase === 'waiting')
  assert.doesNotMatch(thief.screen(), /待機中/)
})

test('決まり 4: 期限を延ばす Enter と失効が重なっても、失効した鍵は延びない。もう一度 Enter で、新しい鍵で登録される', async () => {
  const t = await enrolled()
  const cli = t.open()
  await cli.qr()
  const copy = t.saved()
  // 家の画面での失効が、延ばす要求の処理のすぐ前に済んだ。
  t.home.before = (method, route) => {
    if (method === 'POST' && route === 'cli-devices') t.home.devices.delete(copy.id)
  }
  cli.type('\x07\r')
  await cli.settle()
  assert.equal(t.home.devices.size, 0)
  t.tick(1000)
  cli.type('\r')
  await cli.settle()
  assert.match(cli.screen(), /登録しました/)
  assert.deepEqual([...t.home.devices.keys()], [t.saved().id])
  assert.notEqual(t.saved().key, copy.key)
  assert.notEqual(t.saved().id, copy.id)
})

test('決まり 3: 2 つ開いていて片方で登録したら、もう片方の ^G は「登録済み」になり、Enter は期限を延ばすだけ', async () => {
  const t = deviceSetup()
  const [one, two] = [t.open(), t.open()]
  await one.qr()
  await two.qr()
  await one.enroll('IS01')
  const { id, key } = t.saved()
  t.tick(3_600_000)
  two.type('\x07')
  assert.match(two.screen(), /名前: IS01[^]*期限を今日から 90 日に延ばします/)
  two.type('\r')
  await two.settle()
  assert.match(two.screen(), /期限を延ばしました/)
  assert.deepEqual([...t.home.devices.keys()], [id])
  assert.deepEqual([t.saved().id, t.saved().key], [id, key])
})

test('決まり 3: 同じ名前の端末がもうあれば、家が付けた番号つきの名前になる', async () => {
  const t = deviceSetup(), cli = t.open()
  t.home.devices.set('f'.repeat(16), { name: 'IS01', publicKey: 'ほかの端末', until: t.now() + DAY })
  await cli.qr()
  await cli.enroll('IS01')
  assert.match(cli.screen(), /「IS01 \(2\)」として登録しました/)
  assert.equal(t.saved().name, 'IS01 (2)')
  cli.type('\x07')
  assert.match(cli.screen(), /名前: IS01 \(2\)/)
})

test('決まり 3: 登録の画面を開いた後や、登録の途中に、もう片方が登録しても 1 台のまま', async () => {
  const t = deviceSetup()
  const [one, two] = [t.open(), t.open()]
  await one.qr()
  await two.qr()
  two.type('\x07')
  const release = t.home.hold('cli-devices')
  await one.enroll('IS01')
  t.tick(1000)
  two.type('\r')
  await two.settle()
  assert.match(two.screen(), /ほかの kohako が登録の途中です/)
  release()
  await one.settle()
  assert.match(one.screen(), /登録しました/)
  t.tick(1000)
  two.type('\r')
  await two.settle()
  assert.match(two.screen(), /期限を延ばしました/)
  assert.deepEqual([...t.home.devices.keys()], [t.saved().id])
  assert.deepEqual(readdirSync(dirname(t.file)), ['device.json'])
})

test('決まり 21: 期限を延ばす答えを待つ間に、もう片方が登録を消したら、鍵を書き戻さない', async () => {
  const t = await enrolled(), one = t.first, two = t.open()
  await two.settle()
  const release = t.home.hold('cli-devices')
  one.type('\x07\r')
  await one.settle()
  t.home.hold('ほかは止めない')
  two.type('\x07xx')
  await two.settle()
  assert.match(two.screen(), /この端末の登録を消しました/)
  assert.ok(!existsSync(t.file))
  release()
  await one.settle()
  assert.deepEqual(readdirSync(dirname(t.file)), [], '消した鍵が戻っている')
  assert.match(one.screen(), /この端末の登録が消されていました。もう一度 Enter/)
  t.tick(1000)
  one.type('\r')
  await one.settle()
  assert.match(one.screen(), /登録しました/)
  assert.deepEqual([...t.home.devices.keys()], [t.saved().id])
})

test('決まり 4: 延ばす要求が家に届く前に、もう片方が登録を消していたら、勝手に登録し直さない', async () => {
  const t = await enrolled(), one = t.first, two = t.open(), { id } = t.saved()
  await two.settle()
  t.home.before = (method, route) => {
    if (method !== 'POST' || route !== 'cli-devices') return
    t.home.devices.delete(id)
    two.device.refused(id)
  }
  one.type('\x07\r')
  await one.settle()
  assert.equal(t.home.devices.size, 0, '消した登録が戻っている')
  assert.deepEqual(readdirSync(dirname(t.file)), [])
  assert.match(one.screen(), /この端末の登録が消されていました。もう一度 Enter/)
})

test('決まり 21: もう片方が圏外で登録を消した・その後で登録し直した時は、開いたままの方の Enter で前の鍵に戻さない', async () => {
  for (const again of [false, true]) {
    const t = await enrolled(), one = t.first, two = t.open(), { id } = t.saved()
    await two.settle()
    t.home.down = true
    two.type('\x07xx')
    await two.settle()
    t.home.down = false
    assert.ok(!existsSync(t.file))
    if (again) {
      await two.qr()
      await two.enroll('IS01')
    }
    const kept = again ? t.saved() : null, { until } = t.home.devices.get(id)
    t.tick(3_600_000)
    one.type('\x07\r')
    await one.settle()
    assert.deepEqual(existsSync(t.file) ? t.saved() : null, kept)
    assert.equal(t.home.devices.get(id).until, until, '消したつもりの登録の期限を延ばしている')
    assert.match(one.screen(), again ? /登録し直していました。もう一度 Enter/ : /消されていました。もう一度 Enter/)
    assert.doesNotMatch(one.screen(), /期限: /, '前の登録の期限を、今の登録の物として出している')
    t.tick(1000)
    one.type('\r')
    await one.settle()
    assert.match(one.screen(), again ? /期限を延ばしました/ : /登録しました/)
    assert.notEqual(t.saved().id, id)
    if (again) assert.equal(t.saved().id, kept.id)
    assert.deepEqual(readdirSync(dirname(t.file)), ['device.json'])
  }
})

test('決まり 21: 期限を延ばした鍵へ名前を替える直前に、もう片方が登録を消しても、鍵は戻らない', async () => {
  const t = await enrolled(), { id } = t.saved(), two = t.open()
  await two.settle()
  const one = t.open({ fs: { ...nodeFs, renameSync: (from, to) => {
    two.device.refused(id)
    nodeFs.renameSync(from, to)
  } } })
  await one.qr()
  one.type('\x07\r')
  await one.settle()
  assert.deepEqual(readdirSync(dirname(t.file)), [])
  assert.match(one.screen(), /この端末の登録が消されていました/)
})

test('決まり 19: 期限を延ばす答えを待つ間に断られ、鍵を消せなかった時も、その登録は使わない', async () => {
  const t = await enrolled(), { id } = t.saved()
  const rmSync = (path, how) => {
    if (path === t.file) throw Object.assign(new Error('EROFS'), { code: 'EROFS' })
    return nodeFs.rmSync(path, how)
  }
  const cli = t.open({ fs: { ...nodeFs, rmSync } })
  await cli.qr()
  const release = t.home.hold('cli-devices')
  cli.type('\x07\r')
  await cli.settle()
  cli.device.refused(id)
  release()
  await cli.settle()
  assert.equal(cli.device.ready, false)
  assert.deepEqual(readdirSync(dirname(t.file)), ['device.json'])
})

test('決まり 10: 使っている間に鍵がほかの人にも読めるようになっていたら、期限を延ばす時に自分だけの物へ書き直す', async () => {
  const t = await enrolled(), { id } = t.saved()
  chmodSync(t.file, 0o644)
  t.first.type('\x07\r')
  await t.first.settle()
  assert.match(t.first.screen(), /期限を延ばしました/)
  assert.equal(t.saved().id, id)
  assert.equal(statSync(t.file).mode & 0o777, 0o600)
})

test('決まり 3: 登録の途中で落ちた kohako の書きかけは、しばらくすると片付けて登録できる', async () => {
  const t = deviceSetup()
  const release = t.home.hold('cli-devices')
  const gone = t.open()
  await gone.qr()
  await gone.enroll('IS01')
  const next = t.open()
  await next.qr()
  await next.enroll('IS01')
  assert.match(next.screen(), /ほかの kohako が登録の途中です/)
  // 落ちた方の応答は、もう誰も受け取らない。
  t.home.devices.clear()
  t.tick(5 * 60_000)
  next.type('\r')
  release()
  await next.settle()
  assert.match(next.screen(), /登録しました/)
  assert.ok([...t.home.devices.keys()].includes(t.saved().id))
})

test('決まり 3: もう片方が書き終えたところ・取り直したところに当たっても、違う理由を出さない', async () => {
  for (const [taken, says] of [
    [1, /登録しました/],
    [2, /ほかの kohako が登録の途中です/],
  ]) {
    const t = deviceSetup()
    let left = taken
    const openSync = (path, flags, mode) => {
      if (flags === 'wx' && left-- > 0) throw Object.assign(new Error('EEXIST'), { code: 'EEXIST' })
      return nodeFs.openSync(path, flags, mode)
    }
    const cli = t.open({ fs: { ...nodeFs, openSync } })
    await cli.qr()
    await cli.enroll('IS01')
    assert.match(cli.screen(), says)
    assert.equal(t.home.devices.size, taken === 1 ? 1 : 0)
    assert.equal(existsSync(t.file), taken === 1)
  }
})

test('決まり 6: 自分だけが読める形で置けない場所では、家に頼まずにやめる', async () => {
  const t = deviceSetup()
  // 権限を持てないファイルシステム（FAT など）では、0600 で作っても 0777 に見える。
  const fs = { ...nodeFs, fstatSync: (fd) => Object.assign(nodeFs.fstatSync(fd), { mode: 0o100777 }) }
  const cli = t.open({ fs })
  await cli.qr()
  await cli.enroll('IS01')
  assert.match(cli.screen(), /登録していません/)
  assert.equal(t.home.devices.size, 0)
  assert.ok(t.home.log.every((r) => r.route !== 'cli-devices'))
  assert.deepEqual(readdirSync(dirname(t.file)), [])
})

test('決まり 6: 鍵のフォルダがほかの人の物か、ほかの人も書ける形で先にあれば、登録しない。フォルダの権限は変えない', async () => {
  const foreign = (path, how) => Object.assign(nodeFs.statSync(path, how), { uid: process.getuid() + 1 })
  for (const [mode, statSync_, registered] of [
    [0o777, nodeFs.statSync, false],
    [0o770, nodeFs.statSync, false],
    [0o755, foreign, false],
    [0o755, nodeFs.statSync, true],
  ]) {
    const t = deviceSetup(), dir = dirname(t.file), shared = join(dirname(dir), 'shared')
    mkdirSync(shared, { recursive: true })
    chmodSync(shared, mode)
    symlinkSync(shared, dir)
    const cli = t.open({ fs: { ...nodeFs, statSync: statSync_ } })
    await cli.qr()
    await cli.enroll('IS01')
    assert.match(cli.screen(), registered ? /登録しました/ : /登録していません/)
    assert.equal(t.home.devices.size, registered ? 1 : 0)
    assert.deepEqual([statSync(shared).mode & 0o777, readdirSync(shared)], [mode, registered ? ['device.json'] : []])
  }
})

test('家が受け付けた後にファイルを書けなければ、家の登録を取り消す', async () => {
  const t = deviceSetup()
  const fs = { ...nodeFs, renameSync: () => { throw new Error('ENOSPC') } }
  const cli = t.open({ fs })
  await cli.qr()
  await cli.enroll('IS01')
  assert.match(cli.screen(), /登録できませんでした/)
  assert.equal(t.home.devices.size, 0)
  assert.deepEqual(readdirSync(dirname(t.file)), [])
})

test('書けなかった後の取り消しも届かなければ、家の画面での失効を案内する', async () => {
  const t = deviceSetup()
  const fs = { ...nodeFs, renameSync: () => { t.home.down = true; throw new Error('ENOSPC') } }
  const cli = t.open({ fs })
  await cli.qr()
  await cli.enroll('IS01')
  assert.match(cli.screen(), /家の画面[^]*失効/)
})

test('書きかけのファイルも消せない時は、家の登録を取り消してから、その場所を出す', async () => {
  for (const down of [false, true]) {
    const t = deviceSetup()
    // 登録の通信の間に、読むだけのファイルシステムになった。
    const readOnly = () => { if (down) t.home.down = true; throw Object.assign(new Error('EROFS'), { code: 'EROFS' }) }
    const cli = t.open({ fs: { ...nodeFs, renameSync: readOnly, rmSync: readOnly } })
    await cli.qr()
    await cli.enroll('IS01')
    assert.equal(t.home.devices.size, down ? 1 : 0)
    const screen = cli.screen().replace(/\s/g, '')
    assert.match(screen, /登録できませんでした/)
    assert.equal(/家の画面の設定→「登録した端末」で「IS01」を失効してください/.test(screen), down)
    const left = readdirSync(dirname(t.file))
    assert.equal(left.length, 1)
    assert.ok(screen.includes(join(dirname(t.file), left[0])), '残ったファイルの場所が出ていない')
  }
})

test('家が断った時に書きかけを消せなくても、理由が出て、CLI は動き続ける', async () => {
  const t = deviceSetup()
  t.home.enabled = false
  const cli = t.open({ fs: { ...nodeFs, rmSync: () => { throw new Error('EROFS') } } })
  await cli.qr()
  await cli.enroll('IS01')
  assert.match(cli.screen(), /まだ登録できません/)
})

test('6 台目・まだ用意の無い家・使えない名前は、理由を出して何も残さない', async () => {
  for (const [prepare, name, message] of [
    [(h) => { for (let i = 0; i < 5; i++) h.devices.set(String(i).repeat(16), { name: `d${i}`, publicKey: '', until: Number.MAX_SAFE_INTEGER }) }, 'IS01', /5 台/],
    [(h) => { h.enabled = false }, 'IS01', /まだ登録できません/],
    [() => {}, ' ', /名前/],
  ]) {
    const t = deviceSetup()
    prepare(t.home)
    const before = t.home.devices.size
    const cli = t.open()
    await cli.qr()
    await cli.enroll(name)
    assert.match(cli.screen(), message)
    assert.equal(t.home.devices.size, before)
    assert.ok(!existsSync(t.file))
  }
})

test('決まり 8: 登録した端末から話し、盤を読める。要求ごとに番号も署名も違い、家を再起動しても続く', async () => {
  const t = await enrolled()
  const marks = []
  const { fetch } = t.home
  t.home.fetch = (url, init) => {
    marks.push(new Headers(init.headers).get('x-kohako-device-nonce'), new Headers(init.headers).get('x-kohako-device-signature'))
    return fetch(url, init)
  }
  const cli = t.open()
  await cli.settle()
  cli.type('hello\r')
  await cli.settle()
  assert.match(cli.screen(), /返事: hello/)
  t.home.restart()
  t.tick(1000)
  cli.type('again\r')
  await cli.settle()
  assert.match(cli.screen(), /返事: again/)
  cli.type('\x0f')
  await cli.settle()
  assert.match(cli.screen(), /BOXP-7/)
  assert.equal(t.home.bff.runs, 2)
  assert.ok(t.home.log.slice(-5).every((r) => r.by === 'IS01'))
  assert.ok(marks.every(Boolean))
  assert.equal(new Set(marks).size, marks.length, '番号か署名を使い回している')
})

/** 声のファイルを取りに行く時に手を入れる。at: その要求が家に届く直前に 1 回だけ呼ぶ。 */
async function speaking(at = () => {}) {
  const t = await enrolled(), asked = [], { fetch } = t.home
  let armed = false
  t.home.fetch = (url, init) => {
    const { pathname } = new URL(url)
    if (/voice-g$|chibi/.test(pathname)) {
      asked.push(pathname)
      if (armed) at(t.home)
      armed = false
    }
    return fetch(url, init)
  }
  const cli = t.open()
  await cli.settle()
  armed = true
  return { ...t, cli, asked }
}

test('登録した端末でも声のファイルを取れる。読みのモデルは登録端末の入口の中の置き場所から取る', async () => {
  const { home, cli, asked } = await speaking()
  for (const [path, file] of [['voice-g', 'VOICE'], ['../../chibi/chibi-yomi/words.bin', 'WORDS']]) {
    const { status, bytes } = await cli.api.download(path)
    assert.deepEqual([status, String(bytes)], [200, file])
  }
  assert.deepEqual(asked, ['/kohako/cli-device/api/v1/voice-g', '/kohako/cli-device/chibi/chibi-yomi/words.bin'])
  home.devices.clear()
  assert.equal((await cli.api.download('voice-g')).status, 401)
})

test('決まり 19: 声を取る途中で失効したら、その断りで鍵と会話を消して QR に戻る', async () => {
  const { cli, file } = await speaking((home) => home.devices.clear())
  assert.equal((await cli.api.download('voice-g')).status, 401)
  assert.ok(!existsSync(file), '鍵が残っている')
  assert.equal(cli.device.ready, false)
  assert.match(cli.screen(), /失効したか、期限が切れました/)
})

test('決まり 9: 声を取る直前に家が再起動しても、番号を合わせて取れる', async () => {
  const { cli, asked } = await speaking((home) => home.restart())
  const { status, bytes } = await cli.api.download('voice-g')
  assert.deepEqual([status, String(bytes), asked.length], [200, 'VOICE', 2])
})

test('決まり 9: 端末の時計が 1 時間ずれていても、合わせて 1 回だけ署名し直す', async () => {
  for (const skew of [-3600_000, 3600_000]) {
    const t = await enrolled({ skew })
    let calls = 0
    const { fetch } = t.home
    t.home.fetch = (...a) => { calls++; return fetch(...a) }
    const cli = t.open()
    await until(() => /待機中/.test(cli.screen()))
    await cli.settle()
    assert.equal(cli.login.state.phase, 'out')
    const settled = calls
    await cli.app.refresh()
    assert.equal(calls, settled + 1, '合わせた後も毎回やり直している')
  }
})

test('決まり 9: 合わせても断られ続ける時は、繰り返さずに「切断中」とし、鍵は消さない', async () => {
  const t = await enrolled()
  t.home.alwaysStale = true
  let calls = 0
  const { fetch } = t.home
  t.home.fetch = (...a) => { calls++; return fetch(...a) }
  const cli = t.open()
  await cli.settle()
  assert.match(cli.screen(), /切断中/)
  assert.ok(calls <= 4, `${calls} 回呼んだ`)
  assert.ok(existsSync(t.file))
})

test('決まり 10: ほかの人も読める鍵・壊れた鍵・ほかの場所を指す物は使わず、理由を出して QR に進む', async () => {
  for (const [spoil, reason] of [
    [(f) => chmodSync(f, 0o644), /ほかの人も読める/],
    [(f) => writeFileSync(f, '{'), /壊れて/],
    [(f) => { writeFileSync(f, '{'); chmodSync(f, 0o644) }, /ほかの人も読める/],
    [(f) => writeFileSync(f, JSON.stringify({ ...JSON.parse(readFileSync(f, 'utf8')), key: 'AAAA' })), /壊れて/],
    [(f) => { renameSync(f, `${f}.real`); symlinkSync(`${f}.real`, f) }, /ほかの人も読める/],
  ]) {
    const t = await enrolled()
    spoil(t.file)
    const before = t.home.log.length
    const cli = t.open()
    await until(() => cli.login.state.phase === 'waiting')
    assert.match(cli.screen(), reason)
    assert.equal(t.home.log.length, before, '使わないはずの鍵で要求している')
    await cli.qr()
    await cli.enroll('IS01')
    assert.equal(statSync(t.file).mode & 0o777, 0o600)
    const again = t.open()
    await until(() => /待機中/.test(again.screen()))
  }
})

test('決まり 6: 別の家の鍵は、ほかの人も読める形になっていても、使わず、上書きもしない。場所を出して断る', async () => {
  for (const mode of [0o600, 0o644]) {
    const t = await enrolled()
    const other = JSON.stringify({ ...t.saved(), origin: 'https://other.example' })
    writeFileSync(t.file, other)
    chmodSync(t.file, mode)
    const before = t.home.log.length
    const cli = t.open()
    await until(() => cli.login.state.phase === 'waiting')
    assert.equal(t.home.log.length, before)
    await cli.qr()
    await cli.enroll('IS01')
    assert.equal(readFileSync(t.file, 'utf8'), other)
    assert.deepEqual(readdirSync(dirname(t.file)), ['device.json'])
    assert.equal(t.home.devices.size, 1, '家に、鍵の無い登録を増やしている')
    assert.ok(cli.screen().replace(/\s/g, '').includes(`別の家の登録の鍵があるので、登録していません。要らなければ手で消してください:${t.file}`), cli.screen())
  }
})

test('決まり 11: QR でログインしている間はそちらを使い、24 時間で切れたら登録の方へ自動で戻る', async () => {
  const t = await enrolled()
  const cli = t.open()
  await cli.qr()
  assert.doesNotMatch(cli.screen(), /登録端末/)
  cli.type('one\r')
  await cli.settle()
  assert.equal(t.home.log.at(-1).by, 'owner')
  t.tick(DAY + 1000)
  await cli.app.refresh()
  assert.equal(t.home.log.at(-1).by, 'IS01')
  assert.match(cli.screen(), /登録端末/)
  assert.doesNotMatch(cli.screen(), /ログイン切れ/)
})

test('決まり 19: 失効すると、鍵と画面の会話を消し、理由を出して QR に戻る。書きかけは残る', async () => {
  const t = await enrolled()
  const cli = t.open()
  await cli.settle()
  cli.type('秘密の話\r')
  t.tick(1000)
  cli.type('\r')
  await cli.settle()
  assert.match(cli.screen(), /返事: 秘密の話/)
  cli.type('\x0f')
  await cli.settle()
  assert.match(cli.screen(), /盤のひみつ/)
  cli.type('\x0f')
  cli.type('書きかけ')
  t.home.devices.clear()
  await cli.app.refresh()
  await until(() => cli.login.state.phase === 'waiting')
  assert.match(cli.screen(), /失効したか、期限が切れました/)
  assert.match(cli.screen(26, 60).split('\n')[0], /失効したか、期限が切れました/)
  assert.ok(!existsSync(t.file))
  cli.app.input({ key: 'escape' })
  assert.doesNotMatch(cli.screen(), /秘密の話/)
  assert.match(cli.screen(), /> 書きかけ/)
  t.home.down = true
  cli.type('\x0f')
  assert.doesNotMatch(cli.screen(), /盤のひみつ/)
})

test('決まり 19: 登録が無くなっても、ブラウザに残ったログインで勝手に入り直さない。開くのは ^L を押した時だけ', async () => {
  for (const act of [(t) => t.home.devices.clear(), (_, cli) => cli.type('\x07xx')]) {
    const t = await enrolled()
    const cli = t.open()
    await cli.settle()
    Object.assign(t.browser, { live: true, opened: 0 })
    act(t, cli)
    void cli.app.refresh()
    await until(() => !cli.device.ready && ['waiting', 'in'].includes(cli.login.state.phase))
    await cli.settle()
    assert.equal(cli.login.state.phase, 'waiting')
    assert.equal(t.browser.opened, 0)
    cli.type('\x0c')
    await until(() => cli.login.state.phase === 'in')
    assert.equal(t.browser.opened, 1)
  }
})

test('決まり 7: 開いたらすぐに画面を出す。家が黙っている間は「家につないでいます」、答えが来たら会話', async () => {
  const t = await enrolled()
  t.home.bff.receive({ requestId: 'old', text: '昨日の話', expiresAt: t.now() + 1000 })
  const release = t.home.hold('conversation/transcript')
  let drawn = 0
  const cli = t.open({ onChange: () => { drawn++ } })
  assert.equal(drawn, 1, '家の答えを待つ間、何も描いていない')
  await cli.settle()
  assert.match(cli.screen(), /家につないでいます/)
  assert.doesNotMatch(cli.screen(), /待機中/)
  release()
  await cli.settle()
  assert.match(cli.screen(), /待機中/)
  assert.match(cli.screen(), /昨日の話/)
})

test('決まり 7: 圏外のまま開いて、家と一度もつながらないうちは送らない。文は残り、つながった後の Enter で送る', async () => {
  for (const skew of [-3_600_000, 3_600_000]) {
    const t = await enrolled({ skew })
    t.home.down = true
    const cli = t.open()
    await cli.settle()
    cli.type('圏外の発言')
    t.tick(1000)
    cli.type('\r')
    await cli.settle()
    assert.match(cli.screen(), /まだ送っていません/)
    assert.equal(cli.app.editor.text, '圏外の発言')
    t.home.down = false
    await cli.app.refresh()
    t.tick(1000)
    cli.type('\r')
    await cli.settle()
    assert.equal(cli.app.editor.text, '')
    assert.deepEqual([...t.home.bff.entries.values()].map((e) => e.view.status), ['done'])
  }
})

test('決まり 21: x を 1 回押した後に登録が替わったら、2 回目では消さずに確かめ直す', async () => {
  const t = await enrolled()
  const cli = t.open(), other = t.open()
  await cli.settle()
  t.home.devices.clear()
  await other.app.refresh()
  await other.qr()
  cli.type('\x07x')
  assert.match(cli.screen(), /もう一度 x で/)
  await other.enroll('IS01')
  await cli.app.refresh()
  await cli.settle()
  assert.ok(cli.device.ready, '新しい登録に替わっていない')
  cli.type('x')
  await cli.settle()
  assert.equal(t.home.devices.size, 1)
  assert.match(cli.screen(), /もう一度 x で/)
  cli.type('x')
  await cli.settle()
  assert.equal(t.home.devices.size, 0)
})

test('決まり 19: QR を出している間に失効しても、出ている QR はそのまま使える', async () => {
  const t = await enrolled()
  const cli = t.open()
  await cli.settle()
  cli.type('\x0c')
  await until(() => cli.login.state.phase === 'waiting')
  const { url } = cli.login.state
  t.home.devices.clear()
  await cli.app.refresh()
  assert.equal(cli.login.state.url, url)
  assert.match(cli.screen(), /失効したか、期限が切れました/)
  t.home.access.browse(url)
  await until(() => cli.login.state.phase === 'in')
})

test('決まり 19: 断られる前に聞いた答えが後から届いても、画面に戻さない。QR を通せば出る', async () => {
  for (const [route, start, tell] of [
    ['conversation/transcript', (cli) => void cli.app.refresh(), (cli) => cli.type('\x0f')],
    ['board', (cli) => cli.type('\x0f'), (cli) => void cli.app.refresh()],
    ['requests/', (cli) => cli.type('hello\r'), (cli) => void cli.app.refresh()],
  ]) {
    const t = await enrolled()
    const cli = t.open()
    // 先に番号を家に合わせておく（止めるのは、番号合わせではなく中身の入った答え）。
    await cli.settle()
    t.home.bff.receive({ requestId: 'old', text: '秘密の話', expiresAt: t.now() + 1000 })
    const release = t.home.hold(route)
    start(cli)
    await cli.settle()
    t.home.devices.clear()
    tell(cli)
    await until(() => cli.login.state.phase === 'waiting')
    release()
    await cli.settle()
    cli.app.input({ key: 'escape' })
    assert.match(cli.screen(), /ログイン切れ/, route)
    assert.doesNotMatch(cli.screen(), /秘密の話|返事: hello/, route)
    t.home.down = true
    cli.type('\x0f')
    assert.doesNotMatch(cli.screen(), /盤のひみつ/, route)
    cli.type('\x0f')
    t.home.down = false
    await cli.qr()
    await until(() => /返事: 秘密の話/.test(cli.screen()))
    if (route === 'requests/') await until(() => /返事: hello/.test(cli.screen()))
    assert.match(cli.screen(), /待機中/)
  }
})

test('決まり 19: 許可待ちの操作の内容と、追っていた発言も、画面に残さない', async () => {
  const t = await enrolled()
  const cli = t.open()
  await cli.settle()
  t.home.bff.entries.set('other', { view: { requestId: 'other', status: 'approval', approval: { summary: 'rm ひみつの場所' } } })
  t.home.bff.receive = (m) => ({ status: 202, body: t.home.bff.entries.set(m.requestId, t.home.bff.entries.get('other')).get('other').view })
  cli.type('片づけて')
  t.tick(1000)
  cli.type('\r')
  await until(() => /許可が必要です[^]*ひみつの場所/.test(cli.screen()))
  t.home.devices.clear()
  await until(() => cli.login.state.phase === 'waiting')
  cli.app.input({ key: 'escape' })
  assert.doesNotMatch(cli.screen(), /ひみつの場所|片づけて/)
  assert.match(cli.screen(), /ログイン切れ/)
})

test('決まり 19: 鍵のファイルを消せない時は、消したとは言わず、置き場所を出して QR に戻る', async () => {
  for (const act of [(t) => t.home.devices.clear(), (_, cli) => cli.type('\x07xx')]) {
    const t = await enrolled()
    const rmSync = (path, how) => {
      if (path === t.file) throw Object.assign(new Error('EROFS'), { code: 'EROFS' })
      return nodeFs.rmSync(path, how)
    }
    t.home.bff.receive({ requestId: 'old', text: '秘密の話', expiresAt: t.now() + 1000 })
    const cli = t.open({ fs: { ...nodeFs, rmSync } })
    await cli.settle()
    act(t, cli)
    void cli.app.refresh()
    await until(() => cli.login.state.phase === 'waiting')
    await cli.settle()
    assert.equal(t.home.devices.size, 0)
    assert.doesNotMatch(cli.screen(), /鍵は消しました/)
    assert.match(cli.screen().replace(/\s|[█▀▄]/g, ''), /鍵のファイルを消せませんでした/)
    assert.match(cli.screen(30, 120), /\^C 2 回で終了/, '操作の案内まで入りきらない')
    cli.app.input({ key: 'escape' })
    assert.doesNotMatch(cli.screen(), /秘密の話/)
  }
})

test('決まり 19: 鍵の置き場所を見られない時は、消えたと言わない', async () => {
  const t = await enrolled()
  // 登録の後に、置き場所を見る権限が無くなった。鍵は、無いのではなく見られないだけ。
  let closed = false
  const fs = { ...nodeFs, existsSync: (p) => !closed && existsSync(p) }
  for (const name of ['openSync', 'statSync', 'lstatSync', 'rmSync'])
    fs[name] = (...a) => {
      if (closed) throw Object.assign(new Error('EACCES'), { code: 'EACCES' })
      return nodeFs[name](...a)
    }
  const cli = t.open({ fs })
  await cli.settle()
  assert.match(cli.screen(), /登録端末/)
  closed = true
  t.home.devices.clear()
  await cli.app.refresh()
  await cli.settle()
  assert.ok(existsSync(t.file))
  const shown = cli.screen().replace(/[\s▀▄█]/g, '')
  assert.match(shown, /鍵のファイルを消せませんでした。手で消してください/)
  assert.doesNotMatch(shown, /鍵は消しました/)
})

test('QR のログインが通った後で前の登録の断りが届いても、もう一度ログインさせない', async () => {
  const t = await enrolled()
  t.home.bff.receive({ requestId: 'old', text: '昨日の話', expiresAt: t.now() + 1000 })
  const cli = t.open()
  await cli.settle()
  t.home.devices.clear()
  const release = t.home.hold('conversation/transcript')
  void cli.app.refresh()
  await cli.settle()
  cli.type('\x0c')
  await until(() => cli.login.state.phase === 'waiting')
  t.home.access.browse(cli.login.state.url)
  await until(() => cli.login.state.phase === 'in')
  release()
  await cli.settle()
  assert.equal(cli.login.state.phase, 'in')
  assert.match(cli.screen(), /昨日の話/)
  assert.match(cli.screen(), /失効したか、期限が切れました/)
  assert.doesNotMatch(cli.screen(), /ログイン切れ/)
  assert.ok(!existsSync(t.file))
})

test('決まり 20: 期限が切れた時も、同じように QR に戻る', async () => {
  const t = await enrolled()
  t.tick(90 * DAY + 1000)
  const cli = t.open()
  await until(() => cli.login.state.phase === 'waiting')
  assert.match(cli.screen(), /失効したか、期限が切れました/)
  assert.ok(!existsSync(t.file))
})

test('決まり 19: 送信の途中で失効しても、発言は消えず、QR を通すと同じ番号で 1 回だけ届く', async () => {
  const t = await enrolled()
  const cli = t.open()
  await cli.settle()
  t.home.devices.clear()
  cli.type('hello\r')
  await until(() => cli.login.state.phase === 'waiting')
  assert.equal(t.home.bff.runs, 0)
  await cli.qr()
  await until(() => /返事: hello/.test(cli.screen()))
  assert.equal(t.home.bff.runs, 1)
})

test('決まり 19: 同じ端末のほかの kohako が登録し直していたら、その鍵を消さずにそちらへ替える', async () => {
  const t = await enrolled()
  const old = t.open()
  await old.settle()
  t.home.devices.clear()
  const other = t.open()
  await other.qr()
  await other.enroll('IS01')
  const fresh = t.saved()
  await old.app.refresh()
  await old.settle()
  assert.deepEqual(t.saved(), fresh)
  await old.app.refresh()
  assert.match(old.screen(), /待機中/)
  assert.equal(old.login.state.phase, 'out')
})

test('入口で断られた時は鍵を消さず、^L と ^G で直る。番号は変わらない', async () => {
  const t = await enrolled()
  const { id } = t.saved()
  t.home.edge = { id: 'edge-2.access', secret: 'EDGE-SECRET-2' }
  const cli = t.open()
  await cli.settle()
  assert.match(cli.screen(), /入口で断られました/)
  assert.equal(t.saved().id, id)
  await cli.qr()
  cli.type('\x07\r')
  await cli.settle()
  assert.deepEqual([t.saved().id, t.saved().access.secret], [id, 'EDGE-SECRET-2'])
  const again = t.open()
  await until(() => /待機中/.test(again.screen()))
})

test('入口で断られた後に失効した時は、「登録は残っています」を残さない', async () => {
  const t = await enrolled()
  const { edge } = t.home
  t.home.edge = { id: 'edge-2.access', secret: 'EDGE-SECRET-2' }
  const cli = t.open()
  await cli.settle()
  assert.match(cli.screen(), /登録は残っています/)
  t.home.edge = edge
  t.home.devices.clear()
  await cli.app.refresh()
  await until(() => cli.login.state.phase === 'waiting')
  assert.match(cli.screen(26, 60).split('\n')[0], /失効したか、期限が切れました/)
  assert.doesNotMatch(cli.screen().replace(/[^ぁ-ん一-龠]/g, ''), /登録は残っています/)
})

test('圏外・家の停止では鍵を消さず、「切断中」のまま、つながれば戻る', async () => {
  const t = await enrolled()
  t.home.down = true
  const cli = t.open()
  await cli.settle()
  assert.match(cli.screen(), /切断中/)
  assert.equal(cli.login.state.phase, 'out')
  assert.ok(existsSync(t.file))
  t.home.down = false
  await cli.app.refresh()
  assert.match(cli.screen(), /待機中/)
})

test('決まり 21: ^G → x を 2 回で、家の登録も鍵も消えて QR に戻る', async () => {
  const t = await enrolled()
  const cli = t.open()
  await cli.settle()
  cli.type('\x07')
  assert.match(cli.screen(), /x を 2 回/)
  cli.type('x')
  assert.match(cli.screen(), /もう一度 x/)
  cli.type('ax')
  await cli.settle()
  assert.equal(t.home.devices.size, 1, '続けて 2 回でないのに消している')
  cli.type('x')
  await until(() => cli.login.state.phase === 'waiting')
  assert.match(cli.screen(), /登録を消しました/)
  assert.equal(t.home.devices.size, 0)
  assert.ok(!existsSync(t.file))
})

test('決まり 21: x を押しっぱなしにして何文字もまとめて届いても、消すのは 1 回で「消しました」と出る', async () => {
  const t = await enrolled(), { id } = t.saved()
  const cli = t.open()
  await cli.settle()
  cli.type('\x07xxxxxx')
  await until(() => cli.login.state.phase === 'waiting')
  await cli.settle()
  assert.match(cli.screen(), /この端末の登録を消しました/)
  assert.deepEqual(t.home.log.filter((r) => r.route.endsWith('/revoke')).map((r) => r.route), [`cli-devices/${id}/revoke`])
})

test('決まり 21: QR でログインしている間に登録を消しても、会話はそのまま続く', async () => {
  const t = await enrolled()
  t.first.type('hello\r')
  await t.first.settle()
  t.first.type('\x07xx')
  await t.first.settle()
  assert.equal(t.home.devices.size, 0)
  assert.ok(!existsSync(t.file))
  assert.equal(t.first.login.state.phase, 'in')
  assert.match(t.first.screen(), /返事: hello/)
})

test('決まり 21: QR でログインして読み返している小さな画面でも、結果を最後まで読める。続けて打っても消えず、次に送ると消える', async () => {
  for (const [prepare, told] of [
    [(t) => { t.home.down = true }, /家の画面で「IS01」を失効してください（設定→「登録した端末」）。.*確かめられませんでした。鍵は消しました。/],
    [(t) => { t.stuck = true }, /鍵のファイルを消せませんでした。手で消してください:.*device\.jsonこの端末の登録を消しました。/],
  ]) {
    const t = await enrolled()
    const rmSync = (path, how) => {
      if (t.stuck && path === t.file) throw Object.assign(new Error('EROFS'), { code: 'EROFS' })
      return nodeFs.rmSync(path, how)
    }
    t.home.bff.receive({ requestId: 'old', text: '長い話\n'.repeat(60), expiresAt: t.now() + 1000 })
    const cli = t.open({ fs: { ...nodeFs, rmSync } })
    await cli.qr()
    prepare(t)
    cli.screen(26, 60)
    cli.app.input({ key: 'pageup' })
    assert.match(cli.screen(26, 60), /下に\d+行/)
    cli.type('\x07xx')
    await cli.settle()
    assert.equal(cli.login.state.phase, 'in')
    const shown = () => cli.screen(26, 60).replace(/\s/g, '')
    assert.match(shown(), told)
    cli.type('xx')
    assert.match(shown(), told)
    t.home.down = false
    cli.type('\r')
    await cli.settle()
    assert.doesNotMatch(shown(), told)
    assert.match(shown(), /返事:xx/)
  }
})

test('決まり 21: 家につながらない時は鍵だけを消し、家の画面での失効を案内する', async () => {
  const t = await enrolled()
  const cli = t.open()
  await cli.settle()
  t.home.down = true
  cli.type('\x07xx')
  await cli.settle()
  assert.ok(!existsSync(t.file))
  assert.equal(t.home.devices.size, 1)
  assert.match(cli.screen(), /家の画面[^]*失効/)
  // 小さい画面では 1 行目しか出ないので、頼むことを先に書く。
  assert.match(cli.screen(26, 60).split('\n')[0], /家の画面で「IS01」を失効してください/)
})

test('決まり 21: 書きかけにも同じ鍵が残っていれば両方消し、残れば場所を出す。ほかの kohako の書きかけは消さない', async () => {
  for (const [other, stuck] of [[false, false], [false, true], [true, false]]) {
    const t = await enrolled()
    const half = `${t.file}.new`, kept = JSON.parse(readFileSync(t.file, 'utf8'))
    writeFileSync(half, JSON.stringify(other ? { ...kept, id: 'f'.repeat(16) } : kept), { mode: 0o600 })
    const rmSync = (path, how) => {
      if (stuck && path === half) throw Object.assign(new Error('EIO'), { code: 'EIO' })
      return nodeFs.rmSync(path, how)
    }
    const cli = t.open({ fs: { ...nodeFs, rmSync } })
    await cli.settle()
    t.home.down = true
    cli.type('\x07xx')
    await cli.settle()
    assert.ok(!existsSync(t.file))
    assert.equal(existsSync(half), other || stuck)
    const shown = cli.screen(26, 200).replace(/[\s▀▄█]/g, '')
    assert.equal(shown.includes('鍵は消しました'), !stuck, shown)
    assert.equal(shown.includes(`手で消してください:${half}`), stuck, shown)
  }
})

test('決まり 21: 家でこの機能を止めている間に消した時も、家の画面での失効を案内する', async () => {
  const t = await enrolled()
  const cli = t.open()
  await cli.settle()
  t.home.enabled = false
  cli.type('\x07xx')
  await cli.settle()
  assert.ok(!existsSync(t.file))
  assert.equal(t.home.devices.size, 1)
  assert.match(cli.screen(), /家の画面[^]*失効/)
  // 小さい画面では 1 行目しか出ないので、頼むことを先に書く。
  assert.match(cli.screen(26, 60).split('\n')[0], /家の画面で「IS01」を失効してください/)
})

test('決まり 21: 消している間に別の要求が先に断られても、「消しました」で終わる', async () => {
  const t = await enrolled()
  const cli = t.open()
  await cli.settle()
  const release = t.home.hold('cli-devices')
  cli.type('\x07xx')
  await cli.settle()
  assert.equal(t.home.devices.size, 0)
  await cli.app.refresh()
  await until(() => cli.login.state.phase === 'waiting')
  release()
  await cli.settle()
  assert.match(cli.screen(), /この端末の登録を消しました/)
  assert.doesNotMatch(cli.screen(), /失効してください/)
})

test('決まり 21: 消した答えを待つ間に、同じ端末のほかの kohako が登録し直しても、その登録は消さない', async () => {
  const t = await enrolled(), { id } = t.saved()
  const cli = t.open()
  await cli.settle()
  const release = t.home.hold(`cli-devices/${id}`)
  cli.type('\x07xx')
  await cli.settle()
  const other = t.open()
  await other.qr()
  await other.enroll('IS01')
  const fresh = t.saved()
  assert.notEqual(fresh.id, id)
  release()
  await cli.settle()
  assert.deepEqual(t.saved(), fresh)
  assert.deepEqual([...t.home.devices.keys()], [fresh.id])
  assert.match(cli.screen(26, 60).replace(/\s/g, ''), /前の登録を消しました.*この端末は登録されたままです。/)
  await cli.app.refresh()
  assert.equal(cli.login.state.phase, 'out')
  assert.match(cli.screen(), /待機中/)
})

test('決まり 21: 消した答えを待つ間に別の要求が先に断られ、ほかの kohako が登録し直しても、新しい鍵を消すようには言わない', async () => {
  const t = await enrolled(), { id } = t.saved()
  const cli = t.open()
  await cli.settle()
  const release = t.home.hold(`cli-devices/${id}`)
  cli.type('\x07xx')
  await cli.settle()
  await cli.app.refresh()
  assert.ok(!existsSync(t.file))
  const other = t.open()
  await other.qr()
  await other.enroll('IS01')
  const fresh = t.saved()
  release()
  await cli.settle()
  assert.deepEqual(t.saved(), fresh)
  assert.equal(cli.device.id, fresh.id)
  const text = cli.screen(26, 60).replace(/\s/g, '')
  assert.match(text, /^前の登録を消しました。ほかのkohakoが登録し直したので/)
  cli.app.input({ key: 'escape' })
  assert.match(cli.screen(26, 60).replace(/\s/g, ''), /この端末は登録されたままです。/)
  await cli.app.refresh()
  assert.match(cli.screen(), /待機中.*登録端末/)
})

test('決まり 19: 期限を延ばそうとしたら登録がもう無く、鍵のファイルも消せなければ、置き場所まで出す', async () => {
  for (const removable of [true, false]) {
    const t = await enrolled()
    const rmSync = (path, how) => {
      if (path === t.file && !removable) throw Object.assign(new Error('EROFS'), { code: 'EROFS' })
      return nodeFs.rmSync(path, how)
    }
    const cli = t.open({ fs: { ...nodeFs, rmSync } })
    await cli.qr()
    t.home.devices.clear()
    cli.type('\x07\r')
    await cli.settle()
    for (const [rows, cols] of [[30, 120], [26, 60]]) {
      const text = cli.screen(rows, cols).replace(/\s/g, '')
      assert.match(text, /この端末の登録が消されていました。もう一度Enterで、新しく登録します。/)
      assert.equal(text.includes(`鍵のファイルを消せませんでした。手で消してください:${t.file}`), !removable, `${rows} 行`)
    }
  }
})

test('決まり 19: 消せなかった前の鍵は二度と使わず、登録し直しは新しい鍵で 1 回だけ頼む', async () => {
  for (const refusedFirst of [false, true]) {
    const t = await enrolled(), old = t.saved()
    const rmSync = (path, how) => {
      if (path === t.file) throw Object.assign(new Error('EPERM'), { code: 'EPERM' })
      return nodeFs.rmSync(path, how)
    }
    const cli = t.open({ fs: { ...nodeFs, rmSync } })
    await cli.qr()
    t.home.devices.clear()
    if (refusedFirst) {
      cli.login.cancel()
      t.tick(DAY)
      await cli.app.refresh()
      await cli.qr()
      cli.type('\x07')
      assert.match(cli.screen(), /Enter 登録/)
      cli.type('\x07')
    }
    let asked = 0
    t.home.before = (method, route) => {
      // 終わらない頼み直しなら、ここで切る。
      if (method === 'POST' && route === 'cli-devices' && ++asked > 5) t.home.down = true
    }
    await cli.enroll()
    if (!refusedFirst) {
      assert.match(cli.screen(), /この端末の登録が消されていました/)
      cli.type('\r')
      await cli.settle()
    }
    assert.match(cli.screen(), /登録しました/)
    assert.equal(asked, refusedFirst ? 1 : 2)
    assert.notEqual(t.saved().key, old.key)
    assert.deepEqual([...t.home.devices.keys()], [t.saved().id])
  }
})

test('決まり 21: 消した答えを待つ間に QR を通して登録し直しても、新しい登録は一緒に消えない', async () => {
  const t = await enrolled(), { id } = t.saved()
  const cli = t.open()
  await cli.settle()
  const release = t.home.hold('cli-devices')
  cli.type('\x07xx')
  await cli.settle()
  await cli.app.refresh()
  await until(() => cli.login.state.phase === 'waiting')
  await cli.qr()
  await cli.enroll('IS01')
  release()
  await cli.settle()
  assert.match(cli.screen(), /この端末の登録を消しました/)
  await cli.enroll('IS01')
  assert.match(cli.screen(), /登録しました/)
  assert.deepEqual([...t.home.devices.keys()], [t.saved().id])
  assert.deepEqual(t.home.log.filter((r) => r.route.endsWith('/revoke')).map((r) => r.route), [`cli-devices/${id}/revoke`])
})

test('決まり 21: 家が失効を保存できなければ、先に断られていても「消しました」と言わず、家の画面での失効を案内する', async () => {
  for (const refusedFirst of [false, true]) {
    const t = await enrolled()
    const cli = t.open()
    await cli.settle()
    t.home.saves = false
    const release = t.home.hold('cli-devices')
    cli.type('\x07xx')
    await cli.settle()
    if (refusedFirst) {
      await cli.app.refresh()
      await until(() => cli.login.state.phase === 'waiting')
    }
    release()
    await cli.settle()
    assert.equal(t.home.devices.size, 1)
    assert.ok(!existsSync(t.file))
    assert.doesNotMatch(cli.screen(), /登録を消しました/)
    assert.match(cli.screen(26, 60).split('\n')[0], /家の画面で「IS01」を失効してください/)
  }
})

test('決まり 19: QR しか入らない画面でも、理由と操作の両方が出る', async () => {
  const t = await enrolled()
  const cli = t.open()
  await cli.settle()
  t.home.devices.clear()
  await cli.app.refresh()
  await until(() => cli.login.state.phase === 'waiting')
  for (let rows = 26; rows <= 34; rows++) {
    const lines = cli.screen(rows, 60).split('\n')
    assert.equal(lines.length, rows)
    assert.ok(lines.some((l) => /[▀▄█]/.test(l)), `${rows} 行で QR が消えた`)
    assert.match(lines.join(''), /この端末の登録は、失効したか、期限が切れました/, `${rows} 行`)
    if (rows > 26) assert.match(lines.join('\n'), /\^C 2 回で終了/, `${rows} 行`)
  }
  // 押した操作の確認は、理由より先に出す。
  cli.type('\x03')
  for (const rows of [26, 27, 30]) assert.match(cli.screen(rows, 60), /もう一度押すと終わります/)
})

test('決まり 19: 声を用意している間に失効しても、QR しか入らない画面に出るのは、声の失敗ではなく失効の理由', async () => {
  for (const keys of ['\x14', '\x14\x03']) {
    const t = await enrolled()
    const cli = t.open({ voice: true })
    await cli.settle()
    t.home.devices.clear()
    // ^T で声を取りに行き、その答えで失効を知る。2 つ目は、終了の確認を出している間。
    cli.type(keys)
    await until(() => cli.login.state.phase === 'waiting' && cli.app.speech.phase === 'failed')
    await cli.settle()
    assert.match(cli.app.hint, /声を取れませんでした/)
    for (const rows of [26, 27, 30]) assert.match(cli.screen(rows, 60).replaceAll('\n', ''), /この端末の登録は、失効したか、期限が切れました/, `${rows} 行`)
    cli.type('\x03')
    for (const rows of [26, 27, 30]) assert.match(cli.screen(rows, 60), /もう一度押すと終わります/, `${rows} 行`)
  }
})

test('決まり 19: QR しか入らない画面でも、鍵を消せなかったことが先に出て、Esc で置き場所まで読める', async () => {
  const flat = (cli) => cli.screen(26, 60).replace(/[\s▀▄█]/g, '')
  for (const act of [(t) => t.home.devices.clear(), (_, cli) => cli.type('\x07xx')]) {
    const t = await enrolled()
    const rmSync = (path, how) => {
      if (path === t.file) throw Object.assign(new Error('EROFS'), { code: 'EROFS' })
      return nodeFs.rmSync(path, how)
    }
    const cli = t.open({ fs: { ...nodeFs, rmSync } })
    await cli.settle()
    act(t, cli)
    void cli.app.refresh()
    await until(() => cli.login.state.phase === 'waiting')
    await cli.settle()
    assert.match(cli.screen(26, 60).split('\n')[0], /鍵のファイルを消せませんでした。手で消してください/)
    cli.app.input({ key: 'escape' })
    assert.ok(flat(cli).includes(`手で消してください:${t.file}`), flat(cli))
    // QR を通した後も、次に送るまでは読める。
    await cli.qr()
    assert.ok(flat(cli).includes(`手で消してください:${t.file}`), flat(cli))
    cli.type('hello\r')
    await cli.settle()
    assert.doesNotMatch(flat(cli), /消せませんでした/)
  }
})

test('決まり 20: 残り 7 日を切ると、開いた時に延ばし方が出る。それより前は出ない', async () => {
  const t = await enrolled()
  t.tick(80 * DAY)
  let cli = t.open()
  await cli.settle()
  assert.doesNotMatch(cli.screen(), /延ばせます/)
  t.tick(4 * DAY)
  cli = t.open()
  await cli.settle()
  assert.match(cli.screen(26, 60).replace(/\s/g, ''), /あと6日.*\^LでQRを通してから\^Gで延ばせます。/)
})

test('決まり 20: 期限の答えが、延ばした後に遅れて届いても、延ばした期限と結果の案内を戻さない', async () => {
  const t = await enrolled(), { fetch } = t.home
  t.tick(84 * DAY)
  // 止めるのは、番号合わせの答えではなく、期限の入った答え。
  let release, held = 0
  const gate = new Promise((r) => { release = r })
  t.home.fetch = async (url, init) => {
    const res = await fetch(url, init)
    if (res.ok && url.endsWith('/me')) await (held++, gate)
    return res
  }
  const cli = t.open()
  await cli.settle()
  assert.equal(held, 1)
  await cli.qr()
  cli.type('\x07\r')
  await cli.settle()
  assert.match(cli.screen(), /期限を延ばしました/)
  release()
  await cli.settle()
  assert.match(cli.screen(), /期限を延ばしました/)
  assert.doesNotMatch(cli.screen(), /日で切れます/)
  cli.type('\x07')
  const day = new Intl.DateTimeFormat('ja-JP', { timeZone: 'Asia/Tokyo', year: 'numeric', month: 'numeric', day: 'numeric' }).format(t.now() + 90 * DAY)
  assert.ok(cli.screen().includes(`期限: ${day}`), cli.screen())
})

test('決まり 20: 圏外で開いた時・期限の答えだけが届かなかった時は、つながった後に聞き直す。分かれば、もう聞かない', async () => {
  for (const [cut, back] of [[(h) => { h.down = true }, (h) => { h.down = false }], [(h) => { h.lose = 'me' }, () => {}]]) {
    const t = await enrolled()
    t.tick(84 * DAY)
    cut(t.home)
    const cli = t.open()
    await cli.settle()
    assert.doesNotMatch(cli.screen(), /日で切れます/)
    back(t.home)
    for (let i = 0; i < 4; i++) {
      await cli.app.refresh()
      await cli.settle()
    }
    assert.match(cli.screen(), /あと 6 日/)
    const asked = t.home.log.filter((r) => r.route === 'me').length
    for (let i = 0; i < 3; i++) await cli.app.refresh()
    await cli.qr()
    for (let i = 0; i < 3; i++) await cli.app.refresh()
    await cli.settle()
    assert.equal(t.home.log.filter((r) => r.route === 'me').length, asked)
  }
})

test('決まり 20: QR でログインしている間は期限を聞かず、登録に戻ったら聞く', async () => {
  const t = await enrolled()
  t.tick(83 * DAY)
  t.home.down = true
  const cli = t.open()
  await cli.settle()
  t.home.down = false
  await cli.qr()
  for (let i = 0; i < 3; i++) await cli.app.refresh()
  assert.equal(t.home.log.filter((r) => r.route === 'me').length, 0)
  t.tick(DAY + 1000)
  await cli.app.refresh()
  await cli.settle()
  assert.match(cli.screen(), /あと 6 日/)
})

test('決まり 4: 登録・延長の Enter を押し続けても、書きかけは送らず、消えていた登録も登録し直さない。離してから押すと効く', async () => {
  // 押し続けた時の繰り返しは、遅い設定だと 1 秒近くたってから始まる。
  const hold = (t, cli, first) => {
    t.tick(first)
    for (let i = 0; i < 20; i++) {
      cli.type('\r')
      t.tick(33)
    }
  }
  for (const first of [33, 900]) {
    const t = deviceSetup(), cli = t.open()
    await cli.qr()
    cli.type('あとで送る')
    t.tick(1000)
    cli.type('\x07\r')
    await cli.settle()
    assert.match(cli.screen(), /登録しました/)
    hold(t, cli, first)
    await cli.settle()
    assert.equal(t.home.bff.runs, 0, '書きかけを送っている')
    assert.equal(cli.app.editor.text, 'あとで送る')
    t.tick(500)
    cli.type('\r')
    await cli.settle()
    assert.equal(t.home.bff.runs, 1)

    // もう片方が消していた。
    const two = t.open()
    await two.settle()
    two.type('\x07xx')
    await two.settle()
    assert.equal(t.home.devices.size, 0)
    t.tick(1000)
    cli.type('\x07\r')
    await cli.settle()
    assert.match(cli.screen(), /消されていました。もう一度 Enter/)
    hold(t, cli, first)
    await cli.settle()
    assert.equal(t.home.devices.size, 0, '押し続けた Enter で登録し直している')
    t.tick(500)
    cli.type('\r')
    await cli.settle()
    assert.equal(t.home.devices.size, 1)
  }
})

test('登録の名前をかなで打った時、確定直後の Enter では登録しない', async () => {
  const t = deviceSetup()
  const cli = t.open()
  await cli.qr()
  cli.type('\x07\x15')
  cli.type('居間')
  cli.type('\r')
  await cli.settle()
  assert.equal(t.home.devices.size, 0)
  t.tick(1000)
  cli.type('\r')
  await cli.settle()
  assert.deepEqual([...t.home.devices.values()].map((d) => d.name), ['居間'])
})

test('登録の画面は 60×26 と 120×30 に収まり、書きかけに触らず、^C 2 回で終われる', async () => {
  const t = deviceSetup()
  let quits = 0
  const cli = t.open({ onQuit: () => quits++ })
  await cli.qr()
  cli.type('書きかけ')
  for (const registered of [false, true]) {
    cli.type('\x07')
    for (const [rows, cols] of [[30, 120], [26, 60]]) {
      const lines = cli.screen(rows, cols).split('\n')
      assert.equal(lines.length, rows)
      for (const l of lines) assert.ok(width(l) <= cols, `${cols} 桁を超えた: ${l}`)
      assert.match(lines.join('\n'), registered ? /x を 2 回/ : /Enter 登録/)
    }
    t.tick(1000)
    cli.type('\r')
    await cli.settle()
  }
  assert.match(cli.screen(), /> 書きかけ/)
  cli.type('\x07\x03')
  assert.equal(quits, 0)
  assert.match(cli.screen(), /もう一度押すと終わります/)
  cli.type('\x03')
  assert.equal(quits, 1)
})

test('鍵・証明・入口の合い鍵を、画面用の状態やエラーに出さない', async () => {
  const t = await enrolled()
  const { key, access } = t.saved()
  const cli = t.open()
  await cli.settle()
  const shown = JSON.stringify([cli.app, cli.device, cli.login.state]) + cli.screen()
  for (const secret of [key, access.secret]) assert.ok(!shown.includes(secret))
})

test('署名する文は、家の BFF と同じ約束（bff/contract/cli-device-v1.json）どおり', () => {
  const { signed } = JSON.parse(readFileSync(new URL('../../../apps/kohako-studio/bff/contract/cli-device-v1.json', import.meta.url), 'utf8'))
  assert.equal(signedText(signed.method, signed.path, signed.time, signed.nonce, signed.body), signed.text)
})

test('鍵のファイルの場所', () => {
  assert.equal(deviceFile({ env: {}, platform: 'linux', home: '/home/me' }), '/home/me/.local/state/kohako/device.json')
  assert.equal(deviceFile({ env: { XDG_STATE_HOME: '/s' }, platform: 'linux', home: '/home/me' }), '/s/kohako/device.json')
  assert.equal(deviceFile({ env: { XDG_STATE_HOME: 'relative' }, platform: 'linux', home: '/home/me' }), '/home/me/.local/state/kohako/device.json')
  assert.match(deviceFile({ env: { LOCALAPPDATA: 'C:/L' }, platform: 'win32', home: 'C:/U' }), /^C:[\\/]L[\\/]kohako[\\/]device\.json$/)
})
