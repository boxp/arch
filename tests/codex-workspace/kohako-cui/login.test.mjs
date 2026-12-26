import assert from 'node:assert/strict'
import { test } from 'node:test'
import { createApi } from '../../../docker/codex-workspace/kohako-cui/src/api.mjs'
import { createApp } from '../../../docker/codex-workspace/kohako-cui/src/app.mjs'
import { createKeys } from '../../../docker/codex-workspace/kohako-cui/src/keys.mjs'
import { createLogin } from '../../../docker/codex-workspace/kohako-cui/src/login.mjs'
import { qrLines } from '../../../docker/codex-workspace/kohako-cui/src/qr.mjs'
import { width } from '../../../docker/codex-workspace/kohako-cui/src/text.mjs'
import { createFakeAccess, ORIGIN, STORE } from './fake-access.mjs'
import { createFakeBff } from './fake-bff.mjs'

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
  assert.match(t.login.state.url, /^https:\/\/kohako-home\.example\/\?aud=(ab){32}&token=[\w%-]+&isCLI=true&send_org_token=true$/)
  assert.deepEqual(t.opened, [t.login.state.url])
  const token = t.access.approve(t.login.state.url)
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
  t.access.approve(t.login.state.url)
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
  t.access.approve(t.login.state.url)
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
  t.access.approve(old)
  for (let i = 0; i < 20; i++) await turn()
  assert.equal(t.login.state.phase, 'waiting')
  t.access.approve(t.login.state.url)
  assert.equal(await second, true)
})

test('別のアプリの証明・期限切れの証明は使わない', async () => {
  for (const claims of [{ aud: ['cd'.repeat(32)] }, { exp: 1 }]) {
    const t = setup()
    const done = t.login.start()
    await until(() => t.login.state.phase === 'waiting')
    t.access.approve(t.login.state.url, claims)
    assert.equal(await done, false)
    assert.equal(t.login.state.phase, 'failed')
    assert.equal(await t.login.headers(), null)
  }
})

test('24 時間で切れたら、証明を付けず「ログイン切れ」になる', async () => {
  const t = setup()
  const done = t.login.start()
  await until(() => t.login.state.phase === 'waiting')
  t.access.approve(t.login.state.url)
  await done
  t.tick(86_400_001)
  assert.equal(await t.login.headers(), null)
  let asked = 0
  const api = createApi({ base: 'https://x/', headers: t.login.headers, fetch: async () => { asked++; return new Response('{}') } })
  assert.equal((await api.transcript()).status, 401)
  assert.equal(asked, 0)
})

test('ログインの入口が家の外へ向けたら、その URL は出さない', async () => {
  const t = setup()
  const real = t.access.fetch
  const login = createLogin({
    origin: ORIGIN, store: STORE, now: t.now, sleep: async (ms) => { t.tick(ms); await turn() },
    fetch: (url, init) => url.includes('/cdn-cgi/access/cli') ? new Response('', { status: 302, headers: { location: 'https://evil.example/' } }) : real(url, init),
  })
  const done = login.start()
  await until(() => login.state.phase === 'waiting')
  assert.equal(new URL(login.state.url).origin, ORIGIN)
  login.cancel()
  assert.equal(await done, false)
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

test('ログイン画面: IS01 の端末（120×30）には QR と URL が入り、60×26 では URL だけを出す', async () => {
  const t = screenSetup()
  t.app.signIn()
  await until(() => t.login.state.phase === 'waiting')
  for (const [rows, cols, qr] of [[30, 120, true], [30, 60, true], [26, 60, false], [10, 20, false]]) {
    const lines = t.lines(rows, cols)
    assert.equal(lines.length, rows)
    for (const l of lines) assert.ok(width(l) <= cols, `${cols} 桁を超えた: ${l}`)
    assert.equal(/[▀▄█]/.test(lines.join('')), qr, `${cols}×${rows}`)
  }
  const joined = t.lines(26, 60).join('').replace(/\s/g, '')
  assert.ok(joined.includes(t.login.state.url))
  t.login.cancel()
})

test('送信中にログインが切れても、入り直すと同じ発言が 1 回だけ届く', async () => {
  const t = screenSetup()
  t.app.signIn()
  await until(() => t.login.state.phase === 'waiting')
  t.access.approve(t.login.state.url)
  t.bff.loggedIn = true
  await until(() => t.login.state.phase === 'in')
  await until(() => /待機中/.test(t.lines(26, 60)[0]))
  t.bff.loggedIn = false
  t.type('hello\r')
  await until(() => /ログイン切れ/.test(t.lines(26, 60)[0]))
  assert.match(t.lines(26, 60).at(-1), /\^L/)
  t.type('\x0c')
  await until(() => t.login.state.phase === 'waiting')
  t.access.approve(t.login.state.url)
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
  t.access.approve(t.login.state.url)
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
  t.access.approve(t.login.state.url)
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
  const lines = qrLines(`${ORIGIN}/?aud=${'ab'.repeat(32)}&token=${'A'.repeat(43)}%3D&isCLI=true&send_org_token=true`).map(plain)
  assert.equal(new Set(lines.map(width)).size, 1)
  assert.ok(lines.length <= 28)
  assert.match(lines[0], /^ +$/)
  for (const l of lines) assert.match(l, /^ {2}.* {2}$/)
})
