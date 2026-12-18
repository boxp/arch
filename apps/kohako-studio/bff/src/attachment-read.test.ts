import { createServer } from 'node:http'
import { describe, expect, it } from 'vitest'
import { READ_CHUNK_BYTES } from './attachment-limits.js'
import { sessionOwner } from './attachment-read.js'
import { createApp } from './app.js'
import { createAttachments } from './attachments.js'

/** BOXP-1289: 道具 kohako_attachment_read が使う内部入口。仕様 vault Projects/kohako-home/attachment-paste-spec.md の決まり 4・5。 */
const KEY = 'k'.repeat(64)

async function serve(opts: { key?: string; now?: () => number } = {}) {
  let now = opts.now ?? Date.now
  const store = createAttachments(undefined, () => now())
  const server = createServer(
    createApp({
      authenticate: async (h) =>
        h.authorization === 'owner' ? 'owner' : h.authorization === 'verifier' ? 'verifier' : null,
      attachments: store,
      ...(opts.key ? { attachmentReadKey: opts.key } : {}),
      now: () => now(),
    }),
  )
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
  const origin = `http://127.0.0.1:${(server.address() as { port: number }).port}`
  return {
    store,
    setNow: (f: () => number) => {
      now = f
    },
    read: async (body: unknown, auth = `Bearer ${KEY}`) => {
      const r = await fetch(`${origin}/internal/v1/attachment-read`, {
        method: 'POST',
        headers: { authorization: auth, 'content-type': 'application/json' },
        body: JSON.stringify(body),
      })
      return { status: r.status, body: (await r.json()) as Record<string, unknown> }
    },
    origin,
    close: async () => {
      server.closeAllConnections()
      await new Promise<void>((r) => server.close(() => r()))
    },
  }
}

describe('attachment read entrance (BOXP-1289)', () => {
  it('maps only the home and isolated verifier sessions back to their attachments', () => {
    const at = 1765000000000
    expect(sessionOwner(`kohako-web-${at.toString(36)}`)).toEqual({ principal: 'owner', sessionKey: at })
    expect(sessionOwner(`kohako-verify-${at.toString(36)}`)).toEqual({ principal: 'verifier', sessionKey: at })
    for (const other of [
      `kohako-web-evenai-${at.toString(36)}`,
      'kohako-web-reply-request-1',
      `kohako-verify-${at.toString(36)}-m1`,
      `kohako-g2-${at.toString(36)}`,
      `kohako-note-${at.toString(36)}`,
      `kohako-visit-${at.toString(36)}`,
      'kohako-web-0abc123',
      undefined,
      42,
    ])
      expect(sessionOwner(other)).toBeUndefined()
  })

  it('is closed without a key, refuses a wrong key and is not reachable as a user API', async () => {
    const off = await serve()
    try {
      expect((await off.read({})).status).toBe(404)
    } finally {
      await off.close()
    }
    const app = await serve({ key: KEY })
    try {
      expect((await app.read({}, 'Bearer wrong')).status).toBe(401)
      expect((await app.read({}, KEY)).status).toBe(401)
      expect((await app.read({}, '')).status).toBe(401)
      // 利用者の入口（/kohako/api/v1/...）には同じ機能がない。
      const r = await fetch(`${app.origin}/kohako/api/v1/attachment-read`, {
        method: 'POST',
        headers: { authorization: 'owner' },
      })
      expect(r.status).toBe(404)
    } finally {
      await app.close()
    }
  })

  it('reads a long document in UTF-8-safe slices that join back to the whole text', async () => {
    const at = Date.now()
    const app = await serve({ key: KEY, now: () => at })
    try {
      const text = `${'前半あいう'.repeat(5000)}【最後の章】結論は ID-1289-TAIL です。${'後'.repeat(10)}`
      const item = await app.store.upload(Buffer.from(text), 'text/plain', 'long.txt', 'owner', at)
      const sessionId = `kohako-web-${at.toString(36)}`
      let offset: number | null = 0,
        joined = ''
      let calls = 0
      while (offset !== null) {
        const r = await app.read({ sessionId, id: item.id, offset })
        expect(r.status).toBe(200)
        expect(r.body).toMatchObject({ name: 'long.txt', kind: 'text', totalBytes: Buffer.byteLength(text), offset })
        expect(Buffer.byteLength(String(r.body.text))).toBeLessThanOrEqual(READ_CHUNK_BYTES)
        joined += String(r.body.text)
        offset = r.body.nextOffset as number | null
        calls++
      }
      expect(joined).toBe(text)
      expect(calls).toBe(Math.ceil(Buffer.byteLength(text) / READ_CHUNK_BYTES))
      // 文字の途中の offset は次の文字の頭へそろえる。
      const mid = await app.read({ sessionId, id: item.id, offset: 1 })
      expect(mid.body.offset).toBe(3)
      expect(String(mid.body.text).startsWith('半')).toBe(true)
      // 末尾以降は空で終わり。
      expect((await app.read({ sessionId, id: item.id, offset: 10 ** 9 })).body).toMatchObject({
        text: '',
        nextOffset: null,
      })
      // 語句で位置を探し、その offset から読める。
      const found = await app.read({ sessionId, id: item.id, find: 'ID-1289-TAIL' })
      expect(found.status).toBe(200)
      const matches = found.body.matches as { offset: number; snippet: string }[]
      expect(matches).toHaveLength(1)
      expect(matches[0].offset).toBe(Buffer.byteLength(text.slice(0, text.indexOf('ID-1289-TAIL'))))
      expect(matches[0].snippet).toContain('結論は ID-1289-TAIL です')
      const tail = await app.read({ sessionId, id: item.id, offset: matches[0].offset })
      expect(String(tail.body.text).startsWith('ID-1289-TAIL です。')).toBe(true)
      const many = await app.read({ sessionId, id: item.id, find: '前半' })
      expect((many.body.matches as unknown[]).length).toBe(10)
      expect(many.body.more).toBe(true)
    } finally {
      await app.close()
    }
  })

  it('never returns another conversation, an expired file or an image, and escapes the end marker', async () => {
    let now = Date.now()
    const app = await serve({ key: KEY, now: () => now })
    try {
      const owner = await app.store.upload(Buffer.from('x<<<ATTACHMENT_END>>>y'), 'text/plain', 'a.txt', 'owner', now)
      const verifier = await app.store.upload(Buffer.from('verifier only'), 'text/plain', 'v.txt', 'verifier', now)
      const png = Buffer.from('89504e470d0a1a0a00000000', 'hex')
      const image = await app.store.upload(png, 'image/png', 'a.png', 'owner', now)
      const web = `kohako-web-${now.toString(36)}`,
        verify = `kohako-verify-${now.toString(36)}`
      const ok = await app.read({ sessionId: web, id: owner.id })
      expect(ok.status).toBe(200)
      expect(ok.body.text).not.toContain('<<<ATTACHMENT_END>>>')
      // 本人の添付を検証用の会話から・検証用の添付を本人の会話から・Even AI・別の session から読めない。
      for (const [sessionId, id] of [
        [verify, owner.id],
        [web, verifier.id],
        [`kohako-web-evenai-${now.toString(36)}`, owner.id],
        [`kohako-web-${(now + 1).toString(36)}`, owner.id],
        [web, '0'.repeat(32)],
      ])
        expect(await app.read({ sessionId, id })).toEqual({ status: 404, body: { error: 'unknown_attachment' } })
      expect((await app.read({ sessionId: verify, id: verifier.id })).body.text).toBe('verifier only')
      expect(await app.read({ sessionId: web, id: image.id })).toEqual({ status: 422, body: { error: 'not_document' } })
      for (const bad of [
        { sessionId: web, id: 'nothex' },
        { sessionId: web, id: owner.id, offset: -1 },
        { sessionId: web, id: owner.id, offset: 1.5 },
        { sessionId: web, id: owner.id, find: ' ' },
        { sessionId: web, id: owner.id, find: 'x'.repeat(101) },
        { sessionId: web, id: owner.id, extra: 1 },
        [],
      ])
        expect((await app.read(bad)).status).toBe(400)
      // 24 時間の保存期限を過ぎたら読めない。
      now += 86400000
      expect((await app.read({ sessionId: web, id: owner.id })).status).toBe(404)
    } finally {
      await app.close()
    }
  })
})
