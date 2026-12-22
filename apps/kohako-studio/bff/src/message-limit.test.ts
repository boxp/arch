import { createServer } from 'node:http'
import { mkdtemp, rm } from 'node:fs/promises'
import { join } from 'node:path'
import { tmpdir } from 'node:os'
import { expect, it } from 'vitest'
import { createApp } from './app.js'
import { createNotifications } from './notifications.js'
import { createPush } from './push.js'
import type { createHermes } from './hermes.js'

it('preserves owner messages and free notification replies at the code point boundary', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'message-limit-'))
  const calls: unknown[] = []
  const hermes = {
    run: (_id: string, input: unknown) => {
      calls.push(input)
      return Promise.resolve({ status: 'done', text: 'ok' })
    },
  } as unknown as ReturnType<typeof createHermes>
  const push = await createPush(dir, { subject: 'https://example.com', quietHours: '2-9' })
  const notifications = await createNotifications(dir, push.send)
  await notifications.ingest({
    eventId: 'event-123456',
    source: 'task-board-report',
    eventType: 'run-finished',
    ticketId: 'BOXP-1',
    title: 't',
    body: 'b',
    choices: ['A'],
    createdAt: '2026-01-01T00:00:00Z',
  })
  const server = createServer(
    createApp({
      authenticate: async (h) => (h.authorization === 'verifier' ? 'verifier' : 'owner'),
      hermes,
      notifications,
      push,
    }),
  )
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
  try {
    const base = `http://127.0.0.1:${(server.address() as { port: number }).port}/kohako/api/v1/`
    const post = (path: string, body: object, who = 'owner') =>
      fetch(base + path, {
        method: 'POST',
        headers: { authorization: who, 'content-type': 'application/json' },
        body: JSON.stringify(body),
      })
    const text = ` ${'あ'.repeat(99996)}\n😀終`
    const msg = (text: string, requestId = 'message-123') => ({
      requestId,
      kind: 'text',
      text,
      views: true,
      expiresAt: Date.now() + 60000,
    })
    expect((await post('messages', msg(`${text}\n`))).status).toBe(400)
    expect((await post('messages', msg('あ'.repeat(210000)))).status).toBe(413)
    expect((await post('messages', { ...msg('x'.repeat(501)), views: false })).status).toBe(400)
    expect((await post('messages', msg('x'.repeat(501)), 'verifier')).status).not.toBe(202)
    const reply = (value: string) => ({ replyId: 'reply-123456', kind: 'text', value })
    expect((await post('notifications/event-123456/reply', reply(`${text}\n`))).status).toBe(400)
    expect((await post('notifications/event-123456/reply', reply(text))).status).toBe(202)
    expect(String(calls[0]).endsWith(`返信: ${text}`)).toBe(true)
    expect((await post('messages', msg(text))).status).toBe(202)
    expect(calls[1]).toBe(text)
    expect((await post('approvals', { requestId: 'x'.repeat(9000) })).status).toBe(413)
  } finally {
    server.closeAllConnections()
    await new Promise<void>((r) => server.close(() => r()))
    await rm(dir, { recursive: true, force: true })
  }
}, 20000)

it('puts the complete home text in the Hermes HTTP request and budgets attachment text using its actual bytes', async () => {
  const { createHermes } = await import('./hermes.js')
  const requests: { input: { content: { text: string }[] }[] }[] = []
  const hermes = createHermes({
    url: 'http://hermes.invalid',
    key: 'test',
    sleep: async () => {},
    fetch: (async (url: string, init?: RequestInit) => {
      if (url.endsWith('/v1/toolsets')) return Response.json({ data: [] })
      if (url.endsWith('/v1/runs')) {
        requests.push(JSON.parse(String(init?.body)))
        return Response.json({ run_id: 'run1' }, { status: 202 })
      }
      return Response.json({ status: 'completed', output: 'ok' })
    }) as typeof fetch,
  })
  const server = createServer(createApp({ authenticate: async () => 'owner', hermes }))
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
  try {
    const base = `http://127.0.0.1:${(server.address() as { port: number }).port}/kohako/api/v1/`
    const upload = await fetch(`${base}attachments`, {
      method: 'POST',
      headers: { 'content-type': 'text/plain', 'x-kohako-filename': 'a.txt' },
      body: 'z'.repeat(40000),
    })
    const { attachmentId } = (await upload.json()) as { attachmentId: string }
    const text = ` ${'あ'.repeat(99996)}\n😀 `
    const response = await fetch(`${base}messages`, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({
        requestId: 'message-456',
        kind: 'text',
        views: true,
        text,
        expiresAt: Date.now() + 60000,
        attachments: [attachmentId],
      }),
    })
    expect(response.status).toBe(202)
    for (let i = 0; i < 100 && !requests.length; i++) await new Promise((r) => setTimeout(r, 10))
    const parts = requests[0].input[0].content
    expect(parts[0].text).toBe(text)
    expect(parts[1].text).not.toContain('z'.repeat(100))
  } finally {
    server.closeAllConnections()
    await new Promise<void>((r) => server.close(() => r()))
  }
})
