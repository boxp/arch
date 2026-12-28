import assert from 'node:assert/strict'
import { test } from 'node:test'
import { createSender } from '../../../docker/codex-workspace/kohako-cui/src/sender.mjs'
import { createFakeBff } from './fake-bff.mjs'

const NONE = { status: 0, body: {} }

/** 仮の時計で動かす。post は n 回目の POST をどう扱うか決める。 */
function setup({ post = (_n, m, bff) => bff.receive(m), before = () => {} } = {}) {
  let clock = 1_000_000, ids = 0
  const bff = createFakeBff({ now: () => clock })
  const sent = [], returned = [], phases = []
  const sender = createSender({
    now: () => clock,
    sleep: async (ms) => {
      clock += ms
      before(clock - 1_000_000, bff)
    },
    newId: () => `id-${String(++ids).padStart(8, '0')}`,
    onChange: (s) => phases.at(-1) !== s.phase && phases.push(s.phase),
    onReturned: (text, reason) => returned.push([text, reason]),
    api: {
      send: async (m) => {
        sent.push(m)
        return post(sent.length, m, bff)
      },
      request: async (id) => bff.lookup(id),
      recheck: async () => NONE,
      cancel: async () => ({ status: 202, body: {} }),
    },
  })
  return { bff, sender, sent, returned, phases, tick: (ms) => { clock += ms } }
}
const sameMessage = (sent) => assert.equal(new Set(sent.map((m) => JSON.stringify(m))).size, 1)

test('202: 返事を受け取って終わる', async () => {
  const t = setup()
  await t.sender.send('こんにちは')
  assert.equal(t.sender.state.last.reply.text, '返事: こんにちは')
  assert.deepEqual([t.bff.runs, t.sent.length, t.returned], [1, 1, []])
})

test('受け付けた後に応答だけ失う: 同じ番号・本文・期限で送り直し、run は 1 つ', async () => {
  const t = setup({ post: (n, m, bff) => { const r = bff.receive(m); return n <= 2 ? NONE : r } })
  await t.sender.send('一度だけ')
  assert.equal(t.sent.length, 3)
  sameMessage(t.sent)
  assert.equal(t.bff.runs, 1)
  assert.equal(t.sender.state.last.reply.text, '返事: 一度だけ')
  assert.deepEqual(t.returned, [])
})

test('5xx も「届いたか不明」として送り直す', async () => {
  const t = setup({ post: (n, m, bff) => (n === 1 ? { status: 503, body: {} } : bff.receive(m)) })
  await t.sender.send('a')
  sameMessage(t.sent)
  assert.equal(t.bff.runs, 1)
})

test('最初の 429 は届いていない: 下書きに戻す', async () => {
  const t = setup()
  t.bff.busy = true
  await t.sender.send('後で')
  assert.deepEqual([t.returned, t.sent.length, t.bff.runs], [[['後で', 'busy']], 1, 0])
})

test('不明な送信の後の 429 では下書きに戻さない', async () => {
  const t = setup({
    post: (n, m, bff) => (n === 1 ? NONE : bff.receive(m)),
    before: (at, bff) => { bff.busy = at < 20_000 },
  })
  t.bff.busy = true
  await t.sender.send('b')
  assert.deepEqual(t.returned, [])
  assert.ok(t.sent.length > 3)
  sameMessage(t.sent)
  assert.equal(t.bff.runs, 1)
})

test('不明な送信の後の 400 でも、届いていないとは言わない', async () => {
  const t = setup({ post: (n, m, bff) => (n === 1 ? NONE : n === 2 ? { status: 400, body: {} } : bff.receive(m)) })
  await t.sender.send('c')
  assert.deepEqual([t.returned, t.bff.runs], [[], 1])
})

test('最初の 400 は届いていない: 下書きに戻す', async () => {
  const t = setup({ post: () => ({ status: 400, body: { error: 'invalid' } }) })
  await t.sender.send('d')
  assert.deepEqual(t.returned, [['d', 'rejected']])
})

test('期限切れ: 受け付けられていなければ下書きに戻し、いれば返事を追う', async () => {
  const lost = setup({ post: (_n, m, bff) => (m.expiresAt > 1_000_000 + 0 && bff.receive(m).status === 410 ? { status: 410, body: {} } : NONE) })
  // 上の模擬は受け付けるので、応答だけが期限まで失われ続けた場合になる。
  await lost.sender.send('届いていた')
  assert.deepEqual([lost.returned, lost.bff.runs], [[], 1])
  assert.equal(lost.sender.state.last.reply.text, '返事: 届いていた')

  let clockPast = false
  const never = setup({ before: (at) => { clockPast = at > 9 * 60_000 }, post: (_n, m, bff) => (clockPast ? bff.receive(m) : NONE) })
  await never.sender.send('届かない')
  assert.deepEqual([never.returned, never.bff.runs], [[['届かない', 'expired']], 0])
})

test('ログイン切れ: 番号と本文を保ち、ログイン後に同じ内容で送る', async () => {
  const t = setup({ before: (at, bff) => { bff.loggedIn = at > 60_000 } })
  t.bff.loggedIn = false
  await t.sender.send('e')
  assert.ok(t.phases.includes('login'))
  sameMessage(t.sent)
  assert.deepEqual([t.bff.runs, t.returned], [1, []])
})

test('進行中は次の発言を送らない', async () => {
  const t = setup()
  const first = t.sender.send('1')
  assert.equal(t.sender.send('2'), null)
  await first
  assert.deepEqual(t.sent.map((m) => m.text), ['1'])
})

test('別の利用者からの 404（家の答えでない）を「届いていない」と読まない', async () => {
  let n = 0
  const t = setup({ post: () => ({ status: 410, body: {} }) })
  const lookup = t.bff.lookup
  t.bff.lookup = (id) => (++n === 1 ? { status: 404, body: {} } : lookup(id))
  await t.sender.send('f')
  assert.equal(n, 2)
  assert.deepEqual(t.returned, [['f', 'expired']])
})

test('遅れて届く送信・応答の喪失・ログイン切れ・ほかの依頼を乱数で混ぜても、二重にならず嘘を言わない', async () => {
  let recovered = 0, back = 0
  for (let seed = 1; seed <= 3000; seed++) {
    let x = seed
    const rand = () => {
      x = (Math.imul(x, 1103515245) + 12345) & 0x7fffffff
      return x / 0x7fffffff
    }
    const late = []
    // 不通が続く長さを種ごとに変える（期限を越えるものも含む）。
    const outage = rand() < 0.4 ? 700_000 : rand() * 60_000
    // 半分の種では、遅れた送信が終わりの後まで届かず、応答だけの喪失も起きない。
    const quiet = rand() < 0.5
    let at = 0
    const deliverLate = (bff) => {
      while (!quiet && late.length && rand() < 0.3) bff.receive(late.shift())
    }
    const t = setup({
      before: (elapsed, bff) => {
        at = elapsed
        bff.busy = rand() < 0.3
        bff.loggedIn = rand() < 0.8
        deliverLate(bff)
      },
      post: (_n, m, bff) => {
        if (at < outage) {
          const r = rand() * (quiet ? 0.6 : 1)
          if (r < 0.4) { late.push(m); return NONE }
          if (r < 0.6) return NONE
          if (r < 0.7 && !quiet) { bff.receive(m); return NONE }
        }
        return bff.receive(m)
      },
    })
    await t.sender.send(`s${seed}`)
    const runsAtEnd = t.bff.runs
    // 終わった後に、残っていた要求が全部届いても増えない。
    if (t.returned.length) { t.bff.busy = false; t.bff.loggedIn = true; for (const m of late) t.bff.receive(m) }
    assert.ok(t.bff.runs <= 1, `seed ${seed}: runs ${t.bff.runs}`)
    if (t.returned.length) { back++; assert.equal(t.bff.runs, 0, `seed ${seed}: 戻した発言が実行された`) }
    else { assert.equal(runsAtEnd, 1, `seed ${seed}`); if (t.sent.length > 1) recovered++ }
    sameMessage(t.sent)
  }
  assert.ok(recovered > 300 && back > 300, `recovered ${recovered} back ${back}`)
})

test('^R の確かめ直しがログイン切れ・混雑で断られても、後でもう一度できる', async () => {
  for (const status of [401, 429]) {
    const answers = [{ status, body: {} }, { status: 202, body: {} }]
    let done = false
    const sender = createSender({
      sleep: () => new Promise((r) => setImmediate(r)),
      api: {
        request: async (id) => ({ status: 200, body: done ? { requestId: id, status: 'done', reply: { text: 'はい', at: 1 } } : { requestId: id, status: 'unknown', error: 'delivery_unconfirmed', retryable: true } }),
        recheck: async () => { const a = answers.shift(); done = a.status === 202; return a },
      },
    })
    await sender.follow('request-1')
    await sender.recheck()
    assert.equal(sender.state.phase, 'idle')
    assert.equal(sender.state.last.retryable, true)
    assert.equal(!!sender.state.login, status === 401)
    await sender.recheck()
    assert.equal(sender.state.last.reply.text, 'はい')
  }
})

test('端末の時計がずれていても、期限は家の時計で決める', async () => {
  let sent
  const sender = createSender({
    now: () => 0, serverNow: () => 1_000_000_000, sleep: () => new Promise((r) => setImmediate(r)),
    api: { send: async (m) => { sent = m; return { status: 400, body: {} } } },
  })
  await sender.send('a')
  assert.equal(sent.expiresAt, 1_000_000_000 + 9 * 60_000)
})
