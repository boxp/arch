import { createServer } from 'node:http'
import { afterEach, expect, it, vi } from 'vitest'
import { createApp } from './app.js'
import { createNoteChat, type NoteChatHermes } from './note-chat.js'
import { syntheticNote } from './notes.js'

// 期待値は現行仕様 vault Projects/kohako-home/note-consult-spec.md「BFF の口」の表と例 1・10 から。
const A = 'Projects/kohako-home/verify/note-preview-a.md'
const servers: ReturnType<typeof createServer>[] = []
afterEach(() => {
  for (const s of servers.splice(0)) {
    s.closeAllConnections()
    s.close()
  }
})
function setup(o: { chat?: boolean; notes?: boolean } = {}) {
  const inputs: string[] = []
  const hermes: NoteChatHermes = {
    run: vi.fn(async (_id: string, input: unknown, session: string) => {
      inputs.push(`${session}\n${String(input)}`)
      return { status: 'done' as const, text: '合成の返事' }
    }) as unknown as NoteChatHermes['run'],
    stop: async () => 'ok' as const,
    approve: async () => 'ok' as const,
  }
  let reads = 0
  const notes = {
    note: async (path: string) => {
      reads++
      const n = syntheticNote(path)
      return n
        ? { state: 'ok' as const, fetchedAt: '2026-12-05T00:00:00.000Z', note: n }
        : { state: 'not_found' as const }
    },
  }
  const mk = (prefix: string, read: typeof notes.note) =>
    createNoteChat({ hermes, readNote: read, now: Date.now, prefix, log: () => {} })
  const noteChat =
    o.chat === false
      ? undefined
      : {
          owner: o.notes === false ? undefined : mk('kohako-note', notes.note),
          verifier: mk('kohako-verify-note', async (p) => {
            const n = syntheticNote(p)
            return n ? { state: 'ok' as const, fetchedAt: '', note: n } : { state: 'not_found' as const }
          }),
        }
  const server = createServer(
    createApp({
      authenticate: async (h) => (h.authorization as 'owner' | 'verifier' | 'g2' | 'notifier' | 'telop') ?? null,
      g2Mode: 'write',
      ...(o.notes === false ? {} : { notes }),
      ...(noteChat ? { noteChat } : {}),
    }),
  )
  servers.push(server)
  const ready = new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
  const call = async (who: string, route: string, body?: unknown, query = '') => {
    await ready
    return fetch(`http://127.0.0.1:${(server.address() as { port: number }).port}/kohako/api/v1/${route}${query}`, {
      method: body === undefined ? 'GET' : 'POST',
      headers: { authorization: who, 'content-type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
    })
  }
  return { call, inputs, reads: () => reads }
}
const version = syntheticNote(A)?.version ?? ''
const send = (o: Record<string, unknown> = {}) => ({
  requestId: 'chat-0000001',
  path: A,
  version,
  text: '要点を 3 つで',
  expect: 'full',
  ...o,
})

it('notes/status は相談の設定の有無を chat で返す（本人は読み取り口と相談の両方がある時だけ）', async () => {
  for (const [opts, owner, verifier] of [
    [{}, { enabled: true, chat: true }, { enabled: true, chat: true }],
    [{ chat: false }, { enabled: true, chat: false }, { enabled: true, chat: false }],
    [{ notes: false }, { enabled: false, chat: false }, { enabled: true, chat: true }],
  ] as const) {
    const { call } = setup(opts)
    expect(await (await call('owner', 'notes/status')).json()).toEqual(owner)
    expect(await (await call('verifier', 'notes/status')).json()).toEqual(verifier)
  }
})
it('例 10: 眼鏡・通知・テロップは 403。無効なら 503。URL にクエリが付いた POST は 400', async () => {
  const { call, inputs } = setup()
  for (const who of ['g2', 'notifier', 'telop'])
    for (const [route, body] of [
      ['note-chat/thread', { path: A }],
      ['note-chat/messages', send()],
      ['note-chat/reset', { path: A }],
    ] as const)
      expect((await call(who, route, body)).status).toBe(403)
  expect((await call('owner', 'note-chat/messages', send(), '?path=x')).status).toBe(400)
  expect(inputs).toEqual([])
  const off = setup({ chat: false })
  expect((await off.call('owner', 'note-chat/thread', { path: A })).status).toBe(503)
})
it('例 1: thread は読み取り口にも Hermes にも行かない。応答は private, no-store', async () => {
  const { call, inputs, reads } = setup()
  const r = await call('owner', 'note-chat/thread', { path: A })
  expect([r.status, r.headers.get('cache-control'), await r.json()]).toEqual([
    200,
    'private, no-store',
    { messages: [], busy: false, delivered: null },
  ])
  expect(reads()).toBe(0)
  expect(inputs).toEqual([])
})
it('送信 → 照会 → やりとり。本人と検証用は別の相談（別 session の接頭辞・別のやりとり）', async () => {
  const { call, inputs } = setup()
  const a = await call('owner', 'note-chat/messages', send())
  expect(a.status).toBe(202)
  await vi.waitFor(async () =>
    expect(await (await call('owner', 'note-chat/requests/chat-0000001')).json()).toMatchObject({
      status: 'done',
      reply: { text: '合成の返事' },
      scope: 'full',
    }),
  )
  expect(inputs[0]).toMatch(/^kohako-note-/)
  expect((await call('verifier', 'note-chat/requests/chat-0000001')).status).toBe(404)
  expect(
    ((await (await call('verifier', 'note-chat/thread', { path: A })).json()) as { messages: unknown[] }).messages,
  ).toEqual([])
  expect((await call('verifier', 'note-chat/messages', send({ requestId: 'chat-0000002' }))).status).toBe(202)
  await vi.waitFor(() => expect(inputs[1]).toMatch(/^kohako-verify-note-/))
  expect(
    (await call('verifier', 'note-chat/messages', send({ requestId: 'chat-0000003', path: 'Projects/real.md' })))
      .status,
  ).toBe(404)
  expect(
    (await call('owner', 'note-chat/messages', send({ requestId: 'chat-0000004', version: '0'.repeat(64) }))).status,
  ).toBe(409)
  expect((await call('owner', 'note-chat/reset', { path: A })).status).toBe(200)
  expect(
    ((await (await call('owner', 'note-chat/thread', { path: A })).json()) as { messages: unknown[] }).messages,
  ).toEqual([])
  expect(await (await call('owner', 'note-chat/requests/chat-0000001/cancel', {})).json()).toEqual({
    result: 'not_pending',
  })
})
it('段 3: POST note-chat/requests/<id>/approval は本人・検証用だけ。形が違えば 400、今の求めでなければ stale', async () => {
  const { call } = setup()
  for (const who of ['g2', 'notifier', 'telop'])
    expect(
      (await call(who, 'note-chat/requests/chat-0000001/approval', { approvalId: 'a1', choice: 'once' })).status,
    ).toBe(403)
  expect(
    (await call('owner', 'note-chat/requests/chat-0000001/approval', { approvalId: 'a1', choice: 'always' })).status,
  ).toBe(400)
  expect((await call('owner', 'note-chat/requests/chat-0000001/approval', { choice: 'once' })).status).toBe(400)
  const r = await call('owner', 'note-chat/requests/chat-0000001/approval', { approvalId: 'a1', choice: 'once' })
  expect([r.status, await r.json()]).toEqual([200, { result: 'stale' }])
  expect((await call('owner', 'note-chat/requests/chat-0000001/approval')).status).toBe(405)
})
