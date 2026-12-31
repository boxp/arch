/**
 * BOXP-811: 家の発言を Hermes の一時不通でも失わず、重複なく届ける。
 * 期待値の正本は vault Projects/kohako-home/delivery-recovery-spec.md（実装からは写さない）。
 * mock Hermes は v0.23.4 の runs_idempotency の振る舞い（同じ key・同じ本文 → 元の run を 202 で返す、
 * 違う本文 → 409、受付を断った時は予約しない）を写す。実際の時間の並行は網羅しない。
 */
import { expect, it } from 'vitest'
import { createServer } from 'node:http'
import { createHash } from 'node:crypto'
import { createHermes } from './hermes.js'
import { createConversation } from './conversation.js'
import { createApp } from './app.js'

type Run = { status: 'running' | 'completed'; output: string }
function fakeHermes() {
  const s = {
    up: true,
    /** POST /v1/runs を受け付けた後、202 を返さずに切断する回数 */
    loseAck: 0,
    /** 受け付けた run を照会で完了にするか */
    autoComplete: true,
    /** POST /v1/runs の応答コード（null なら通常） */
    postStatus: null as number | null,
    /** 202 を失った後の POST の応答コード */
    thenStatus: null as number | null,
    reservations: new Map<string, { runId: string; body: string }>(),
    runs: new Map<string, Run>(),
    posts: [] as { key: string; body: string }[],
    toolsets: 0,
    /** 照会した run を、この理由の失敗で終わらせる */
    fail: null as string | null,
    /** 道具の確認（送る直前）の応答を、これが済むまで待たせる */
    gate: null as Promise<void> | null,
    clock: 0,
  }
  const json = (status: number, body: object) =>
    new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } })
  const fetcher = (async (url: string, init?: RequestInit) => {
    const path = new URL(url).pathname
    if (path === '/v1/toolsets') {
      s.toolsets++
      await s.gate
      if (!s.up) throw TypeError('fetch failed')
      return json(200, { data: [] })
    }
    if (path === '/v1/runs' && init?.method === 'POST') {
      const key = String(new Headers(init.headers).get('Idempotency-Key'))
      const body = String(init.body)
      s.posts.push({ key, body })
      if (!s.up) return json(503, { error: 'unavailable' })
      if (s.postStatus) return json(s.postStatus, { error: 'x' })
      const hit = s.reservations.get(key)
      if (hit)
        return hit.body === body ? json(202, { run_id: hit.runId }) : json(409, { error: 'idempotency_key_conflict' })
      const runId = `run${s.reservations.size + 1}`
      s.reservations.set(key, { runId, body })
      s.runs.set(runId, { status: 'running', output: `reply-of-${runId}` })
      if (s.loseAck > 0) {
        s.loseAck--
        if (s.loseAck === 0 && s.thenStatus) s.postStatus = s.thenStatus
        throw TypeError('socket hang up')
      }
      return json(202, { run_id: runId })
    }
    const m = /^\/v1\/runs\/([^/]+)$/.exec(path)
    if (m) {
      if (!s.up) throw TypeError('fetch failed')
      const run = s.runs.get(m[1])
      if (!run) return json(404, {})
      if (s.fail) return json(200, { status: 'failed', error: s.fail })
      if (s.autoComplete) run.status = 'completed'
      return json(200, run.status === 'completed' ? { status: 'completed', output: run.output } : { status: 'running' })
    }
    if (/\/stop$/.test(path)) return json(200, {})
    return json(404, {})
  }) as unknown as typeof fetch
  const hermes = createHermes({
    url: 'http://hermes',
    key: 'k',
    fetch: fetcher,
    sleep: (ms) => new Promise((r) => setTimeout(r, Math.min(ms, 3))),
    // 照会の連続不通（3 分）を試すため、テストが時計を進められるようにする
    now: () => Date.now() + s.clock,
  })
  return { s, hermes }
}
const until = async (check: () => boolean, ms = 3000) => {
  const end = Date.now() + ms
  while (!check()) {
    if (Date.now() > end) throw Error('timeout waiting')
    await new Promise((r) => setTimeout(r, 2))
  }
}
const fast = { baseMs: 5, maxMs: 20, windowMs: 400 }
const text = (requestId: string, t = '明日の天気は？') =>
  ({ requestId, kind: 'text', text: t, expiresAt: Date.now() + 60000 }) as const
const make = (h: ReturnType<typeof fakeHermes>, delivery: Record<string, number> = fast, now = Date.now) =>
  createConversation({ now, hermes: h.hermes, prefix: 'kohako-web', delivery, cancelSettleMs: 20, recover: true })
const runsCreated = (h: ReturnType<typeof fakeHermes>) => h.s.reservations.size

it('仕様例1: 送る前に Hermes に届かない間は「再接続待ち」で待ち、復帰後に 1 回だけ届けて返事を出す', async () => {
  const h = fakeHermes()
  h.s.up = false
  const conv = make(h)
  const entry = conv.submit(text('req-00001'), 'inst')
  if ('error' in entry) throw Error()
  await until(() => conv.get('req-00001')?.delivery?.phase === 'reconnecting')
  expect(conv.get('req-00001')).toMatchObject({ status: 'pending', delivery: { phase: 'reconnecting' } })
  expect(h.s.posts).toHaveLength(0)
  h.s.up = true
  await until(() => conv.get('req-00001')?.status !== 'pending')
  expect(conv.get('req-00001')).toMatchObject({ status: 'done', reply: { text: 'reply-of-run1' } })
  expect(conv.get('req-00001')?.delivery).toBeUndefined()
  expect(runsCreated(h)).toBe(1)
})

it('仕様例2: POST が 503 なら「受付確認中」で待ち、復帰後に同じ key・同じ本文で送って run は 1 つ', async () => {
  const h = fakeHermes()
  const conv = make(h)
  // 送る前の確認は通るが、POST は 503
  h.s.postStatus = 503
  conv.submit(text('req-00002'), 'inst')
  await until(() => conv.get('req-00002')?.delivery?.phase === 'confirming')
  expect(conv.get('req-00002')?.status).toBe('pending')
  h.s.postStatus = null
  await until(() => conv.get('req-00002')?.status !== 'pending')
  expect(conv.get('req-00002')).toMatchObject({ status: 'done', reply: { text: 'reply-of-run1' } })
  expect(runsCreated(h)).toBe(1)
  expect(new Set(h.s.posts.map((p) => p.key)).size).toBe(1)
  expect(new Set(h.s.posts.map((p) => p.body)).size).toBe(1)
  expect(h.s.posts.length).toBeGreaterThanOrEqual(2)
})

it('仕様例3: 受け付けられたのに 202 が届かなくても、同じ key で照合して元の run の返事を回収する（二重実行なし）', async () => {
  const h = fakeHermes()
  h.s.loseAck = 1
  const conv = make(h)
  conv.submit(text('req-00003'), 'inst')
  await until(() => conv.get('req-00003')?.status !== 'pending')
  expect(conv.get('req-00003')).toMatchObject({ status: 'done', reply: { text: 'reply-of-run1' }, runId: 'run1' })
  expect(runsCreated(h)).toBe(1)
  expect(h.s.posts).toHaveLength(2)
  expect(h.s.posts[0]).toEqual(h.s.posts[1])
})

it('仕様例4: 返事待ちの照会が 3 分続けて不通なら受付確認中にして、同じ key で元の run を照会し直す', async () => {
  const h = fakeHermes()
  h.s.autoComplete = false
  const conv = make(h, { ...fast, windowMs: 5000 })
  conv.submit(text('req-00004'), 'inst')
  await until(() => conv.get('req-00004')?.runId === 'run1')
  h.s.up = false
  await new Promise((r) => setTimeout(r, 10))
  h.s.clock += 200_000
  await until(() => conv.get('req-00004')?.delivery?.phase === 'confirming')
  // ここで session を切り替えない（同じ session の同じ発言として照合する）
  expect(conv.get('req-00004')?.status).toBe('pending')
  h.s.up = true
  h.s.autoComplete = true
  await until(() => conv.get('req-00004')?.status !== 'pending')
  expect(conv.get('req-00004')).toMatchObject({ status: 'done', reply: { text: 'reply-of-run1' } })
  expect(runsCreated(h)).toBe(1)
  expect(new Set(h.s.posts.map((p) => p.key)).size).toBe(1)
})

it('仕様5: 送った可能性があるまま期間が切れたら unknown/delivery_unconfirmed、次の発言は別 session、本文は履歴に残る', async () => {
  const h = fakeHermes()
  h.s.postStatus = 503
  const conv = make(h, { baseMs: 5, maxMs: 10, windowMs: 60 })
  conv.submit(text('req-00005'), 'inst')
  await until(() => conv.get('req-00005')?.status !== 'pending')
  expect(conv.get('req-00005')).toMatchObject({ status: 'unknown', error: 'delivery_unconfirmed' })
  expect(conv.retryable(conv.get('req-00005') as never)).toBe(true)
  expect(conv.transcript().items[0]).toMatchObject({ requestId: 'req-00005', text: '明日の天気は？' })
  h.s.postStatus = null
  const next = conv.submit(text('req-00006', '次の話'), 'inst')
  if ('error' in next) throw Error()
  expect(next.sessionId).not.toBe(conv.get('req-00005')?.sessionId)
})

it('仕様5: 一度も送れないまま期間が切れたら failed/hermes_unavailable（送っていません）', async () => {
  const h = fakeHermes()
  h.s.up = false
  const conv = make(h, { baseMs: 5, maxMs: 10, windowMs: 60 })
  conv.submit(text('req-00007'), 'inst')
  await until(() => conv.get('req-00007')?.status !== 'pending')
  expect(conv.get('req-00007')).toMatchObject({ status: 'failed', error: 'hermes_unavailable' })
  expect(h.s.posts).toHaveLength(0)
  expect(conv.retryable(conv.get('req-00007') as never)).toBe(true)
})

it('仕様6: 待ち中の取消は、未送信なら failed/cancelled（止めました）、その後は何も送らない', async () => {
  const h = fakeHermes()
  h.s.up = false
  const conv = make(h, { baseMs: 5, maxMs: 10, windowMs: 60_000 })
  conv.submit(text('req-00008'), 'inst')
  await until(() => conv.get('req-00008')?.delivery?.phase === 'reconnecting')
  expect(await conv.cancel('req-00008')).toBe('ok')
  await until(() => conv.get('req-00008')?.status !== 'pending')
  expect(conv.get('req-00008')).toMatchObject({ status: 'failed', error: 'cancelled' })
  h.s.up = true
  await new Promise((r) => setTimeout(r, 40))
  expect(h.s.posts).toHaveLength(0)
  expect(conv.retryable(conv.get('req-00008') as never)).toBe(true)
})

it('仕様6: 送り始める前に止めた発言は、後から Hermes で始まらない', async () => {
  // 送る前に待つ所は 2 つ: モデルの指定を決める間と、Hermes の道具を確かめる間。
  for (const where of ['route', 'toolsets']) {
    const h = fakeHermes()
    let open = () => {},
      waiting = false
    const gate = new Promise<void>((r) => {
      open = r
    })
    if (where === 'toolsets') h.s.gate = gate
    const conv = createConversation({
      now: Date.now,
      hermes: h.hermes,
      prefix: 'kohako-web',
      delivery: fast,
      cancelSettleMs: 1000,
      recover: true,
      modelTrial: {
        take: async () => {
          waiting = where === 'route'
          if (waiting) await gate
        },
        settle: async () => {},
      } as never,
    })
    conv.submit(text('req-00020'), 'inst')
    await until(() => waiting || h.s.toolsets > 0)
    const cancelled = conv.cancel('req-00020')
    open()
    expect(await cancelled).toBe('ok')
    expect(conv.get('req-00020')).toMatchObject({ status: 'failed', error: 'cancelled' })
    await new Promise((r) => setTimeout(r, 40))
    expect([where, h.s.posts.length]).toEqual([where, 0])
    // 発言は残っていて、今までどおり同じ発言で確かめ直せる。
    expect(conv.retry('req-00020')).toBe('ok')
    await until(() => conv.get('req-00020')?.status === 'done')
    expect(runsCreated(h)).toBe(1)
  }
})

it('仕様6: 会話の区切りを替えて渡し直すところで止めた発言は、Hermes で始まらない', async () => {
  const h = fakeHermes()
  h.s.autoComplete = false
  const conv = make(h)
  conv.submit(text('req-00021'), 'inst')
  await until(() => conv.get('req-00021')?.runId === 'run1')
  // 先の会話が止まっていたと分かり、新しい区切りで渡し直す直前（道具の確かめ直し）で待たせる。
  let open = () => {}
  h.s.gate = new Promise<void>((r) => {
    open = r
  })
  h.s.clock += 600_001
  h.s.fail = 'unknown_execution'
  await until(() => h.s.toolsets === 2)
  const cancelled = conv.cancel('req-00021')
  open()
  await cancelled
  await until(() => conv.get('req-00021')?.status !== 'pending')
  expect(conv.get('req-00021')).toMatchObject({ status: 'failed', error: 'cancelled' })
  expect(h.s.posts).toHaveLength(1)
})

it('仕様6: 送った可能性がある待ち中の取消は、止めたとは言わず unknown/delivery_unconfirmed', async () => {
  const h = fakeHermes()
  h.s.postStatus = 503
  const conv = make(h, { baseMs: 5, maxMs: 10, windowMs: 60_000 })
  conv.submit(text('req-00009'), 'inst')
  await until(() => conv.get('req-00009')?.delivery?.phase === 'confirming')
  expect(await conv.cancel('req-00009')).toBe('unknown')
  await until(() => conv.get('req-00009')?.status !== 'pending')
  expect(conv.get('req-00009')).toMatchObject({ status: 'unknown', error: 'delivery_unconfirmed' })
  const before = h.s.posts.length
  await new Promise((r) => setTimeout(r, 40))
  expect(h.s.posts).toHaveLength(before)
})

it('仕様4・7: 待ち中の「今すぐ再試行」は待ち時間を待たずに照合する', async () => {
  const h = fakeHermes()
  h.s.up = false
  const conv = make(h, { baseMs: 60_000, maxMs: 60_000, windowMs: 600_000 })
  conv.submit(text('req-00010'), 'inst')
  await until(() => conv.get('req-00010')?.delivery?.phase === 'reconnecting')
  h.s.up = true
  expect(conv.retry('req-00010')).toBe('ok')
  await until(() => conv.get('req-00010')?.status !== 'pending', 1000)
  expect(conv.get('req-00010')).toMatchObject({ status: 'done' })
  expect(runsCreated(h)).toBe(1)
})

it('仕様例5・7: 確認できずに終わった発言の手動再確認は同じ key で照合し、受付済みなら元の返事を回収する', async () => {
  const h = fakeHermes()
  h.s.loseAck = 1
  h.s.thenStatus = 503
  h.s.autoComplete = false
  const conv = make(h, { baseMs: 5, maxMs: 10, windowMs: 60 })
  conv.submit(text('req-00011'), 'inst')
  // 202 を失った後、照合の POST は 503 が続く
  await until(() => conv.get('req-00011')?.status !== 'pending')
  expect(conv.get('req-00011')).toMatchObject({ status: 'unknown', error: 'delivery_unconfirmed' })
  h.s.postStatus = null
  h.s.autoComplete = true
  expect(conv.retry('req-00011')).toBe('ok')
  expect(conv.get('req-00011')?.status).toBe('pending')
  await until(() => conv.get('req-00011')?.status !== 'pending')
  expect(conv.get('req-00011')).toMatchObject({ status: 'done', reply: { text: 'reply-of-run1' } })
  expect(runsCreated(h)).toBe(1)
  expect(new Set(h.s.posts.map((p) => p.key)).size).toBe(1)
  expect(conv.retryable(conv.get('req-00011') as never)).toBe(false)
})

it('仕様7: 手動再試行を受けない場合（返事済み・他の依頼が進行中・本文が無い・23 時間超）は新しい key で送らない', async () => {
  let skew = 0
  const h = fakeHermes()
  h.s.up = false
  const conv = make(h, { baseMs: 5, maxMs: 10, windowMs: 60 }, () => Date.now() + skew)
  conv.submit(text('req-00012'), 'inst')
  await until(() => conv.get('req-00012')?.status !== 'pending')
  h.s.up = true
  // 他の依頼が進行中なら busy
  h.s.autoComplete = false
  conv.submit(text('req-00013', 'べつ'), 'inst')
  await until(() => conv.get('req-00013')?.runId !== undefined)
  expect(conv.retry('req-00012')).toBe('busy')
  h.s.autoComplete = true
  await until(() => conv.get('req-00013')?.status === 'done')
  // 返事済みは受けない
  expect(conv.retry('req-00013')).toBe('not_retryable')
  expect(conv.retry('no-such-request')).toBe('unknown_request')
  // 23 時間を超えたら受けない（Hermes の予約が消えて二重実行になりうる）
  skew += 23 * 3600_000 + 1
  expect(conv.retry('req-00012')).toBe('not_retryable')
})

it('仕様7: 一度でも送った発言は最初の POST から 23 時間を超えたら再確認しない', async () => {
  let skew = 0
  const h = fakeHermes()
  h.s.postStatus = 503
  const conv = make(h, { baseMs: 5, maxMs: 10, windowMs: 60 }, () => Date.now() + skew)
  conv.submit(text('req-00014'), 'inst')
  await until(() => conv.get('req-00014')?.status !== 'pending')
  h.s.postStatus = null
  skew += 23 * 3600_000 + 1
  expect(conv.retryable(conv.get('req-00014') as never)).toBe(false)
  expect(conv.retry('req-00014')).toBe('not_retryable')
  expect(runsCreated(h)).toBe(0)
})

it('仕様8: 照合の再送が 409 なら unknown/delivery_conflict で終え、手動再試行も受けない', async () => {
  const h = fakeHermes()
  h.s.loseAck = 1
  h.s.thenStatus = 409
  const conv = make(h)
  conv.submit(text('req-00015'), 'inst')
  await until(() => conv.get('req-00015')?.status !== 'pending')
  expect(conv.get('req-00015')).toMatchObject({ status: 'unknown', error: 'delivery_conflict' })
  expect(conv.retry('req-00015')).toBe('not_retryable')
})

it('仕様8: 期限切れ後の手動再確認でも、最初の再送が 409 なら unknown/delivery_conflict で終え、次の発言は別 session', async () => {
  const h = fakeHermes()
  h.s.loseAck = 1
  h.s.thenStatus = 503
  const conv = make(h, { baseMs: 5, maxMs: 10, windowMs: 60 })
  conv.submit(text('req-00025'), 'inst')
  await until(() => conv.get('req-00025')?.status !== 'pending')
  expect(conv.get('req-00025')).toMatchObject({ status: 'unknown', error: 'delivery_unconfirmed' })
  h.s.postStatus = 409
  expect(conv.retry('req-00025')).toBe('ok')
  await until(() => conv.get('req-00025')?.status !== 'pending')
  expect(conv.get('req-00025')).toMatchObject({ status: 'unknown', error: 'delivery_conflict' })
  expect(conv.retry('req-00025')).toBe('not_retryable')
  h.s.postStatus = null
  const next = conv.submit(text('req-00026', '次の話'), 'inst')
  if ('error' in next) throw Error()
  expect(next.sessionId).not.toBe(conv.get('req-00025')?.sessionId)
})

it('対象外: 眼鏡（G2）の発言は今までどおり、届かなければその場で failed/hermes_unavailable', async () => {
  const h = fakeHermes()
  h.s.up = false
  const conv = make(h, { baseMs: 5, maxMs: 10, windowMs: 60_000 })
  conv.submit({ ...text('req-00016'), origin: 'g2' }, 'inst')
  await until(() => conv.get('req-00016')?.status !== 'pending', 500)
  expect(conv.get('req-00016')).toMatchObject({ status: 'failed', error: 'hermes_unavailable' })
  expect(conv.retryable(conv.get('req-00016') as never)).toBe(false)
})

it('仕様9・10: 依頼の照会に delivery と retryable が出て、本人の家だけが POST requests/{id}/retry できる', async () => {
  const h = fakeHermes()
  h.s.up = false
  const owner = make(h, { baseMs: 5, maxMs: 10, windowMs: 300 })
  let principal: 'owner' | 'g2' | 'verifier' = 'owner'
  const server = createServer(
    createApp({
      authenticate: async () => principal,
      g2Mode: 'write',
      conversations: { owner, verifier: make(h) },
    }),
  )
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  try {
    const base = `http://127.0.0.1:${(server.address() as { port: number }).port}/kohako/api/v1/`
    const post = (path: string, body?: object) =>
      fetch(base + path, {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        ...(body ? { body: JSON.stringify(body) } : {}),
      })
    expect((await post('messages', text('req-00017'))).status).toBe(202)
    await until(() => owner.get('req-00017')?.delivery?.phase === 'reconnecting')
    const pending = await (await fetch(`${base}requests/req-00017`)).json()
    expect(pending).toMatchObject({ status: 'pending', delivery: { phase: 'reconnecting' }, retryable: true })
    expect(typeof pending.delivery.since).toBe('number')
    await until(() => owner.get('req-00017')?.status !== 'pending')
    const ended = await (await fetch(`${base}requests/req-00017`)).json()
    expect(ended).toMatchObject({ status: 'failed', error: 'hermes_unavailable', retryable: true })
    expect(ended.delivery).toBeUndefined()
    principal = 'g2'
    expect((await post('requests/req-00017/retry')).status).toBe(403)
    principal = 'verifier'
    expect((await post('requests/req-00017/retry')).status).toBe(403)
    principal = 'owner'
    h.s.up = true
    expect((await post('requests/req-00017/retry')).status).toBe(202)
    await until(() => owner.get('req-00017')?.status === 'done')
    expect((await post('requests/req-00017/retry')).status).toBe(409)
    expect(runsCreated(h)).toBe(1)
  } finally {
    server.closeAllConnections()
    await new Promise<void>((resolve) => server.close(() => resolve()))
  }
})

it('同じ発言の再送は本文の hash が変わらない（instructions・モデル指定を含めて固定）', async () => {
  const h = fakeHermes()
  h.s.loseAck = 2
  const conv = make(h)
  conv.submit(text('req-00018'), 'inst')
  await until(() => conv.get('req-00018')?.status !== 'pending')
  const hashes = h.s.posts.map((p) => createHash('sha256').update(p.body).digest('hex'))
  expect(new Set(hashes).size).toBe(1)
  expect(runsCreated(h)).toBe(1)
})

it('対象外: 検証用（verifier）の会話は照合せず、届かなければその場で failed/hermes_unavailable', async () => {
  const h = fakeHermes()
  h.s.up = false
  const conv = createConversation({
    now: Date.now,
    hermes: h.hermes,
    prefix: 'kohako-verify',
    delivery: { baseMs: 5, maxMs: 10, windowMs: 60_000 },
    cancelSettleMs: 20,
  })
  conv.submit(text('req-00027'), 'inst')
  await until(() => conv.get('req-00027')?.status !== 'pending', 500)
  expect(conv.get('req-00027')).toMatchObject({ status: 'failed', error: 'hermes_unavailable' })
  expect(conv.get('req-00027')?.delivery).toBeUndefined()
  expect(conv.retryable(conv.get('req-00027') as never)).toBe(false)
})

it('仕様7: 古い発言を後から再確認して返事を回収しても、その後に終わった新しい会話を「直前の会話」から上書きしない', async () => {
  const h = fakeHermes()
  h.s.up = false
  let t = 0
  const conv = make(h, { baseMs: 5, maxMs: 10, windowMs: 60 }, () => Date.now() + t)
  conv.submit(text('req-00028', '古い話'), 'inst')
  await until(() => conv.get('req-00028')?.status !== 'pending')
  expect(conv.get('req-00028')).toMatchObject({ status: 'failed', error: 'hermes_unavailable' })
  h.s.up = true
  t += 1000
  conv.submit(text('req-00029', '新しい話'), 'inst')
  await until(() => conv.get('req-00029')?.status === 'done')
  expect(conv.lastExchange?.text).toBe('新しい話')
  t += 1000
  expect(conv.retry('req-00028')).toBe('ok')
  await until(() => conv.get('req-00028')?.status === 'done')
  expect(conv.get('req-00028')?.reply?.text).toBeTruthy()
  expect(conv.lastExchange?.text).toBe('新しい話')
})

it.each([400, 422, 500])(
  '仕様8（類）: 送った可能性がある後の照合で受付前の失敗（%i）が返ったら failed で確定せず unknown/delivery_conflict、次の発言は別 session',
  async (code) => {
    const h = fakeHermes()
    h.s.loseAck = 1
    h.s.thenStatus = code
    const conv = make(h, { baseMs: 5, maxMs: 10, windowMs: 60 })
    conv.submit(text('req-00031'), 'inst')
    await until(() => conv.get('req-00031')?.status !== 'pending')
    // 500 は不通として照合を続け、期限で delivery_unconfirmed。それ以外は照合の食い違いとして delivery_conflict。
    expect(conv.get('req-00031')).toMatchObject({
      status: 'unknown',
      error: code === 500 ? 'delivery_unconfirmed' : 'delivery_conflict',
    })
    h.s.postStatus = null
    const next = conv.submit(text('req-00032', '次の話'), 'inst')
    if ('error' in next) throw Error()
    expect(next.sessionId).not.toBe(conv.get('req-00031')?.sessionId)
  },
)

it('仕様5: 照会の不通（Hermes 側で 3 分待つ）があっても、自動照合は送り始めから 8 分で打ち切る（家の画面の 11 分より前）', async () => {
  const h = fakeHermes()
  h.s.autoComplete = false
  const conv = make(h, { baseMs: 5, maxMs: 10, windowMs: 480_000 }, () => Date.now() + h.s.clock)
  conv.submit(text('req-00033'), 'inst')
  await until(() => conv.get('req-00033')?.runId === 'run1')
  h.s.up = false
  await new Promise((r) => setTimeout(r, 10))
  h.s.clock += 200_000
  await until(() => conv.get('req-00033')?.delivery?.phase === 'confirming')
  h.s.clock += 290_000
  await until(() => conv.get('req-00033')?.status !== 'pending')
  expect(conv.get('req-00033')).toMatchObject({ status: 'unknown', error: 'delivery_unconfirmed' })
  expect(runsCreated(h)).toBe(1)
})

it('仕様5: 実行が長引いた後に照会が不通になっても、Hermes 側の 3 分待ちを待たずに照合の期限で打ち切る', async () => {
  const h = fakeHermes()
  h.s.autoComplete = false
  const conv = make(h, { baseMs: 5, maxMs: 10, windowMs: 480_000 }, () => Date.now() + h.s.clock)
  conv.submit(text('req-00034'), 'inst')
  await until(() => conv.get('req-00034')?.runId === 'run1')
  // 9 分間は普通に実行中（照会は届く）
  h.s.clock += 540_000
  await new Promise((r) => setTimeout(r, 10))
  h.s.up = false
  await new Promise((r) => setTimeout(r, 10))
  // 不通になってから 3 分よりずっと短い時間で、期限切れとして受付不明で終える
  h.s.clock += 60_000
  await until(() => conv.get('req-00034')?.status !== 'pending')
  expect(conv.get('req-00034')).toMatchObject({ status: 'unknown', error: 'delivery_unconfirmed' })
  expect(runsCreated(h)).toBe(1)
})

it('仕様7: 古い発言の手動再確認が再び受付不明になっても、その間に別 session で終わった新しい会話の session は切り替えない', async () => {
  const h = fakeHermes()
  h.s.loseAck = 1
  h.s.thenStatus = 503
  const conv = make(h, { baseMs: 5, maxMs: 10, windowMs: 60 })
  conv.submit(text('req-00035', '古い話'), 'inst')
  await until(() => conv.get('req-00035')?.status !== 'pending')
  expect(conv.get('req-00035')).toMatchObject({ status: 'unknown', error: 'delivery_unconfirmed' })
  h.s.postStatus = null
  const fresh = conv.submit(text('req-00036', '新しい話'), 'inst')
  if ('error' in fresh) throw Error()
  await until(() => conv.get('req-00036')?.status === 'done')
  expect(fresh.sessionId).not.toBe(conv.get('req-00035')?.sessionId)
  h.s.postStatus = 503
  expect(conv.retry('req-00035')).toBe('ok')
  await until(() => conv.get('req-00035')?.status !== 'pending')
  expect(conv.get('req-00035')).toMatchObject({ status: 'unknown', error: 'delivery_unconfirmed' })
  h.s.postStatus = null
  const next = conv.submit(text('req-00037', '続きの話'), 'inst')
  if ('error' in next) throw Error()
  expect(next.sessionId).toBe(fresh.sessionId)
})

// BOXP-981: Hermes 再起動の後、受付再開から BFF の送信まで 5 秒以内（仕様 4: 1 秒から倍、最大 5 秒）。
// 待ち時間の既定値（delivery を指定しない）で、偽の時計を進めて確かめる。期待値は仕様の 1・2・4・5・5… 秒から。
it('仕様4（BOXP-981）: 既定の待ち時間は 1・2・4・5・5… 秒で、Hermes の受付再開から 5 秒以内に送る', async () => {
  const { vi } = await import('vitest')
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
  try {
    for (const upAt of [31_000, 61_000, 121_000, 145_000]) {
      const h = fakeHermes()
      h.s.up = false
      const calls: number[] = []
      const start = Date.now()
      const conv = make(h, {}, () => Date.now())
      const id = `req-981-${upAt}`
      conv.submit({ requestId: id, kind: 'text', text: '明日の天気は？', expiresAt: Date.now() + 600_000 }, 'inst')
      let seen = 0
      let postAt = Number.POSITIVE_INFINITY
      for (let t = 0; t < upAt + 10_000; t += 100) {
        if (Date.now() - start >= upAt) h.s.up = true
        await vi.advanceTimersByTimeAsync(100)
        if (h.s.toolsets !== seen) {
          seen = h.s.toolsets
          calls.push(Date.now() - start)
        }
        if (h.s.posts.length) {
          postAt = Date.now() - start
          break
        }
      }
      // 送る前の確認の間隔（最初の確認の後）: 1・2・4・5・5… 秒（±100ms の刻み）
      const gaps = calls.slice(1, 6).map((x, i) => Math.round((x - calls[i]) / 1000))
      expect(gaps).toEqual([1, 2, 4, 5, 5])
      // 受付再開から 5 秒以内に偽 Hermes が POST を受け（100ms 刻みで観測）、run は 1 つ
      expect(h.s.posts).toHaveLength(1)
      expect(postAt - upAt).toBeLessThanOrEqual(5_100)
      await vi.advanceTimersByTimeAsync(5_000)
      expect(conv.get(id)).toMatchObject({ status: 'done' })
      expect(runsCreated(h)).toBe(1)
    }
  } finally {
    vi.useRealTimers()
  }
})
