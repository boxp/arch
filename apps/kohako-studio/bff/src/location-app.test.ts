import { reviewFollowup } from './review-delivery.js'
// BOXP-1198: 位置の API・発言の直前の同期・メモの廃止・Even への伏せ字。期待値は Obsidian の
// Projects/kohako-home/location-spec.md（決まり A5・B9・B10・D12・F19・F24、例 2・3・11・14・19）から書く。位置は架空。
import { afterEach, expect, it, vi } from 'vitest'
import { createServer } from 'node:http'
import { createApp, evenaiInstructions, instructions, ownerTaskInstructions, studioInstructions } from './app.js'
import { createConversation } from './conversation.js'
import type { createHermes } from './hermes.js'
import { createLocationStore, locationGuide, type PushBody } from './location-share.js'

const FIX = { lat: 35.681236, lon: 139.767125, accuracy: 25, capturedAt: Date.now() - 230_000 }

function memoryFile() {
  let text: string | undefined
  return {
    load: async () => text,
    save: async (t: string) => {
      text = t
    },
    remove: async () => {
      text = undefined
    },
  }
}
type Call = { id: string; input: unknown; session: string; instructions: string }
function fakeHermes(order: string[]) {
  const calls: Call[] = [],
    settle = new Map<string, (r: { status: 'done'; text: string }) => void>()
  const hermes = {
    run: (
      id: string,
      input: unknown,
      session: string,
      instructions: string,
      _onApproval: unknown,
      _retry: unknown,
      onRun: (runId: string) => void,
    ) => {
      order.push(`run ${id}`)
      calls.push({ id, input, session, instructions })
      onRun(`run-${id}`)
      return new Promise((r) => settle.set(id, r))
    },
    approve: vi.fn(async () => 'ok' as const),
    stop: vi.fn(async () => 'ok' as const),
  } as unknown as ReturnType<typeof createHermes>
  return { hermes, calls, done: (id: string, text: string) => settle.get(id)?.({ status: 'done', text }) }
}
const servers: ReturnType<typeof createServer>[] = []
afterEach(async () => {
  for (const s of servers.splice(0)) {
    s.closeAllConnections()
    await new Promise<void>((r) => s.close(() => r()))
  }
  vi.restoreAllMocks()
})
async function start() {
  const order: string[] = []
  const pushed: PushBody[] = []
  const h = fakeHermes(order)
  vi.spyOn(console, 'log').mockImplementation(() => {})
  const store = (slot: 'owner' | 'verifier') =>
    createLocationStore({
      slot,
      file: memoryFile(),
      now: Date.now,
      push: async (body) => {
        order.push(`push ${body.slot} ${body.state}`)
        pushed.push(body)
        return 'ok'
      },
    })
  const location = { owner: await store('owner'), verifier: await store('verifier') }
  const conv = (prefix: string, ignoreOrigin?: 'evenai') =>
    createConversation({ now: Date.now, hermes: h.hermes, prefix, sweepMs: 0, activityDrainMs: 0, ignoreOrigin })
  const conversations = {
    owner: conv('kohako-web', 'evenai'),
    verifier: conv('kohako-verify'),
    evenai: conv('kohako-web-evenai'),
  }
  const server = createServer(
    createApp({
      authenticate: async (x) =>
        ['owner', 'g2', 'verifier', 'evenai', 'notifier'].includes(String(x.authorization))
          ? (x.authorization as 'owner' | 'g2' | 'verifier' | 'evenai' | 'notifier')
          : null,
      g2Mode: 'write',
      hermes: h.hermes,
      conversations,
      location,
    }),
  )
  servers.push(server)
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  const base = `http://127.0.0.1:${(server.address() as { port: number }).port}/kohako/api/v1/`
  const call = async (who: string, path: string, body?: object, method = body ? 'POST' : 'GET') => {
    const res = await fetch(base + path, {
      method,
      headers: { authorization: who, 'content-type': 'application/json' },
      ...(body ? { body: JSON.stringify(body) } : {}),
    })
    // biome-ignore lint/suspicious/noExplicitAny: 試験では応答の中身を緩く読む
    return { status: res.status, body: (await res.json()) as Record<string, any> }
  }
  const msg = (requestId: string, text = 'こんにちは', extra: object = {}) => ({
    requestId,
    kind: 'text',
    text,
    expiresAt: Date.now() + 60_000,
    ...extra,
  })
  const share = async (who = 'owner') => {
    const token = (await call(who, 'location/sharing', { on: true })).body.token as string
    expect((await call(who, 'location/update', { token, fix: FIX })).body).toEqual({ state: 'on', applied: true })
    return token
  }
  return { ...h, order, pushed, call, msg, share, location, conversations }
}

it('例 11: 位置の API は本人と検証用だけ（evenai・g2・notifier は 403）。座標は返さない', async () => {
  const t = await start()
  await t.share()
  const view = await t.call('owner', 'location')
  expect(view).toEqual({ status: 200, body: { state: 'on', capturedAt: FIX.capturedAt, accuracy: 25, failure: null } })
  expect(JSON.stringify(view.body)).not.toContain('35.68')
  for (const who of ['evenai', 'g2', 'notifier']) {
    expect((await t.call(who, 'location')).status).toBe(403)
    expect((await t.call(who, 'location/sharing', { on: false })).status).toBe(403)
    expect((await t.call(who, 'location/migrate', {})).status).toBe(403)
  }
  expect(t.location.owner.view().state).toBe('on')
  // 検証用は自分の入れ物だけ
  expect((await t.call('verifier', 'location')).body.state).toBe('unset')
  expect((await t.call('verifier', 'location/sharing', { on: false })).status).toBe(200)
  expect(t.location.owner.view().state).toBe('on')
})

it('位置の API の形: 415・400・404・413', async () => {
  const t = await start()
  expect((await t.call('owner', 'location/sharing', { on: 'yes' })).status).toBe(400)
  expect((await t.call('owner', 'location/sharing', { on: true, x: 1 })).status).toBe(400)
  expect((await t.call('owner', 'location/migrate', { force: true })).status).toBe(400)
  expect((await t.call('owner', 'location/other', {})).status).toBe(404)
  expect((await t.call('owner', 'location', {}, 'DELETE')).status).toBe(404)
  const big = await t.call('owner', 'location/update', { token: 'x'.repeat(2000) })
  expect(big.status).toBe(413)
})

it('例 2・19: 家の発言の本文に現在地メモは付かず、location 欄は捨てる。指示文は固定、送信の直前に plugin へ同期', async () => {
  const t = await start()
  await t.share()
  t.order.length = 0
  const r = await t.call(
    'owner',
    'messages',
    t.msg('home-0001', '近くのカフェは？', {
      views: true,
      location: { status: 'ok', lat: 1, lon: 2, accuracy: 3, capturedAt: 4 },
    }),
  )
  expect(r.status).toBe(202)
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  expect(JSON.stringify(t.calls[0].input)).not.toContain('現在地メモ')
  expect(JSON.stringify(t.calls[0].input)).not.toMatch(/35\.68|139\.76/)
  expect(t.calls[0].instructions).toBe(instructions + locationGuide + reviewFollowup + ownerTaskInstructions)
  expect(t.order.indexOf('push owner on')).toBeGreaterThanOrEqual(0)
  expect(t.order.indexOf('push owner on')).toBeLessThan(t.order.indexOf('run home-0001'))
})

it('例 3: Even の発言も同じ固定の指示文を持ち、直前に本人の入れ物を同期する', async () => {
  const t = await start()
  await t.share()
  t.order.length = 0
  expect((await t.call('evenai', 'messages', t.msg('evenai-0001', 'ここから東京駅まで歩いて何分？'))).status).toBe(202)
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  expect(t.calls[0].instructions).toBe(studioInstructions + ownerTaskInstructions + evenaiInstructions + locationGuide)
  expect(t.order.slice(0, 2)).toEqual(['push owner on', 'run evenai-0001'])
  // Even から location 欄は今までどおり 400
  expect((await t.call('evenai', 'messages', t.msg('evenai-0002', 'x', { location: {} }))).status).toBe(400)
})

it('検証用の発言は検証用の入れ物を同期する', async () => {
  const t = await start()
  await t.share('verifier')
  t.order.length = 0
  await t.call('verifier', 'messages', t.msg('verify-0001', 'どこ？', { views: true }))
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  expect(t.order.slice(0, 2)).toEqual(['push verifier on', 'run verify-0001'])
})

it('眼鏡の発言・なでる・現場では同期しない', async () => {
  const t = await start()
  await t.share()
  t.order.length = 0
  await t.call('g2', 'messages', t.msg('g2-00001', '眼鏡から'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  expect(t.order).toEqual(['run g2-00001'])
})

it('例 14: Even の接続口へ返す返答から保存中の座標の数値を伏せる（家の画面では伏せない）', async () => {
  const t = await start()
  await t.share()
  await t.call('evenai', 'messages', t.msg('evenai-0001', 'いまどこ？'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  t.done('evenai-0001', '35.681236, 139.767125 付近（東京駅の近く）です')
  await vi.waitFor(async () => expect((await t.call('evenai', 'requests/evenai-0001')).body.status).toBe('done'))
  const even = (await t.call('evenai', 'requests/evenai-0001')).body
  expect(even.reply.text).toBe('［位置］, ［位置］ 付近（東京駅の近く）です')
  expect(JSON.stringify(even)).not.toMatch(/35\.681|139\.767/)
  const home = (await t.call('owner', 'requests/evenai-0001')).body
  expect(home.reply.text).toContain('35.681236')
})
