// 無線が黙って途切れ、打ち切りの合図にも応えない通信でも、20 秒で「切断中」にしてつなぎ直す（仕様「送信の決まり」）。
// Node 18 の fetch はメモリ回収の後に signal が届かなくなる。版によらず見るため、signal を無視する通信で確かめる。
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { createApi } from '../../../docker/codex-workspace/kohako-cui/src/api.mjs'
import { createLogin } from '../../../docker/codex-workspace/kohako-cui/src/login.mjs'
import { createSender } from '../../../docker/codex-workspace/kohako-cui/src/sender.mjs'

const never = () => new Promise(() => {})
const json = (status, body) => ({ status, ok: status < 300, headers: new Headers(), text: async () => JSON.stringify(body) })
const within = async (ms, promise) => {
  let timer
  const late = new Promise((r) => { timer = setTimeout(r, ms, 'まだ待っている') })
  try { return await Promise.race([promise, late]) } finally { clearTimeout(timer) }
}
const api = (fetch) => createApi({ base: 'http://home/', headers: async () => ({}), timeoutMs: 30, downloadMs: 30, fetch })

test('応答が来ない通信は、打ち切りの合図が効かなくても時間で切る', async () => {
  assert.deepEqual(await within(2000, api(never).request('a')), { status: 0, body: {} })
})

test('応答の途中で途切れた通信も時間で切る', async () => {
  assert.deepEqual(await within(2000, api(async () => ({ ...json(200, {}), text: never })).request('a')), { status: 0, body: {} })
})

test('盤と声の取得も、応答が来ない・途中で途切れた時に時間で切る', async () => {
  assert.deepEqual(await within(2000, api(never).get('board')), { status: 0, body: {} })
  assert.deepEqual(await within(2000, api(never).download('voice')), { status: 0 })
  assert.deepEqual(await within(2000, api(async () => ({ ...json(200, {}), arrayBuffer: never })).download('voice')), { status: 0 })
})

test('ログイン画面への転送は、本文が途中で止まっても「ログイン切れ」にする', async () => {
  let closed = 0
  const moved = async () => ({ ...json(302), text: never, arrayBuffer: never, body: { cancel: async () => { closed++; throw new Error('もう切れている') } } })
  assert.deepEqual(await within(2000, api(moved).request('a')), { status: 401, body: {} })
  assert.deepEqual(await within(2000, api(moved).download('voice')), { status: 401 })
  assert.equal(closed, 2, '読まない本文の通信を閉じていない')
})

test('返事を待つ間に黙って途切れたら切断中になり、戻れば返事が届く。送信は 1 回だけ', async () => {
  let radio = true, posts = 0, done = false
  const seen = []
  const sender = createSender({
    api: api(async (_url, { method }) => {
      if (!radio) return never()
      if (method === 'POST') { posts++; return json(202, {}) }
      return json(200, done ? { status: 'done', reply: { text: 'はい' } } : { status: 'pending' })
    }),
    sleep: () => new Promise((r) => setTimeout(r, 1)),
    onChange: (s) => {
      if (s.view && radio && !done) radio = false
      if (s.offline && !radio) { seen.push('切断中'); done = true; radio = true }
    },
  })
  await within(2000, sender.send('やあ'))
  assert.deepEqual(seen, ['切断中'])
  assert.equal(sender.state.last?.reply?.text, 'はい')
  assert.equal(posts, 1)
})

test('ログインの通信が黙って途切れても、時間で「切断中」になり、戻れば続く', async () => {
  let calls = 0
  const login = createLogin({
    origin: 'https://home', store: 'https://store/', timeoutMs: 30, sleep: () => new Promise((r) => setTimeout(r, 1)),
    fetch: () => { calls++; return never() },
  })
  const done = login.start()
  await new Promise((r) => setTimeout(r, 200))
  assert.equal(login.state.offline, true)
  assert.ok(calls > 1, 'つなぎ直していない')
  login.cancel()
  assert.notEqual(await within(2000, done), 'まだ待っている')
})

test('通すまで応答を保留する口は、ふつうの時間では切らない', async () => {
  let held = 0
  const login = createLogin({
    origin: 'https://home', store: 'https://store/', timeoutMs: 30,
    fetch: async (url) => {
      if (url.startsWith('https://store/')) { held++; return never() }
      return { status: 302, headers: new Headers({ location: `https://team/?kid=${'a'.repeat(64)}` }), text: async () => '' }
    },
  })
  const done = login.start()
  await new Promise((r) => setTimeout(r, 200))
  assert.equal(login.state.phase, 'waiting')
  assert.ok(!login.state.offline)
  assert.equal(held, 1)
  login.cancel()
  await within(2000, done)
})
