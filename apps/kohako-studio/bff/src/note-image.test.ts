import { createHash } from 'node:crypto'
import { createServer, type RequestListener, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import { afterEach, beforeEach, expect, it } from 'vitest'
import { createApp } from './app.js'
import { createHermes } from './hermes.js'

// 期待値は vault Projects/kohako-home/note-preview-spec.md「資料の画像は 1 枚 30 MiB まで（BOXP-1485）」から。
const NOTE_MAX = 31_457_280
const CHAT_MAX = 5_242_880
const sha = (b: Uint8Array) => createHash('sha256').update(b).digest('hex')
const bytes = (size: number) => Buffer.alloc(size, 'kohako-1485')
const servers: Server[] = []
const listen = async (handler: RequestListener) => {
  const server = createServer(handler)
  servers.push(server)
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
  return `http://127.0.0.1:${(server.address() as AddressInfo).port}`
}
let upstream: RequestListener, api: string, seen: string[]
const raw =
  (data: Buffer, type = 'image/png'): RequestListener =>
  (_, res) => {
    res.writeHead(200, { 'content-type': type, 'content-length': data.length })
    res.end(data)
  }
beforeEach(async () => {
  seen = []
  const url = await listen((req, res) => {
    seen.push(req.url ?? '')
    upstream(req, res)
  })
  api = await listen(
    createApp({
      authenticate: async (h) =>
        ['owner', 'verifier', 'notifier'].includes(h.authorization ?? '')
          ? (h.authorization as 'owner' | 'verifier' | 'notifier')
          : null,
      hermes: createHermes({ url, key: 'k', fetch }),
    }),
  )
})
afterEach(async () => {
  for (const s of servers.splice(0)) {
    s.closeAllConnections()
    await new Promise<void>((r) => s.close(() => r()))
  }
})
const embed = (query: string, who = 'owner') =>
  fetch(`${api}/kohako/api/v1/vault-image?${query}`, { headers: { authorization: who } })
const open = (path: string) =>
  fetch(`${api}/kohako/api/v1/notes/image`, {
    method: 'POST',
    headers: { authorization: 'owner', 'content-type': 'application/json', 'x-kohako-request': '1' },
    body: JSON.stringify({ path }),
  })

for (const size of [CHAT_MAX + 1, NOTE_MAX])
  it(`資料は ${size} バイトの画像を原本のまま返す（埋め込み・画像単体）`, async () => {
    const data = bytes(size)
    upstream = raw(data)
    for (const r of [await embed('path=a%2F%E7%B5%B5.png&for=note'), await open('a/絵.png')]) {
      expect(r.status).toBe(200)
      expect(r.headers.get('content-length')).toBe(String(size))
      expect(r.headers.get('content-type')).toBe('image/png')
      expect(r.headers.get('cache-control')).toBe('private, no-store')
      expect(r.headers.get('x-content-type-options')).toBe('nosniff')
      expect(r.headers.get('content-security-policy')).toBe("default-src 'none'; sandbox")
      expect(sha(new Uint8Array(await r.arrayBuffer()))).toBe(sha(data))
    }
    expect(seen).toEqual(Array(2).fill('/v1/kohako/vault-image?path=a%2F%E7%B5%B5.png&raw=1'))
  })

it('30 MiB を 1 バイトでも超えたら 413（読み取り口が断っても、断り損ねても）', async () => {
  upstream = (_, res) => {
    res.writeHead(413, { 'content-type': 'application/json' })
    res.end('{"error":"too_large"}')
  }
  expect((await embed('path=a.png&for=note')).status).toBe(413)
  expect((await open('a.png')).status).toBe(413)
  upstream = raw(bytes(NOTE_MAX + 1))
  expect((await embed('path=a.png&for=note')).status).toBe(413)
})

it('会話・票の欄（for なし）は 5 MiB のまま', async () => {
  const json =
    (size: number): RequestListener =>
    (_, res) => {
      res.writeHead(200, { 'content-type': 'application/json' })
      res.end(JSON.stringify({ mime: 'image/png', data: bytes(size).toString('base64') }))
    }
  upstream = json(CHAT_MAX)
  const r = await embed('path=a.png')
  expect(r.status).toBe(200)
  expect((await r.arrayBuffer()).byteLength).toBe(CHAT_MAX)
  upstream = json(CHAT_MAX + 1)
  expect((await embed('path=a.png')).status).toBe(404)
  expect(seen).toEqual(Array(2).fill('/v1/kohako/vault-image?path=a.png'))
})

it('本人だけ・vault の中だけ・画像だけを通す', async () => {
  upstream = raw(bytes(10))
  for (const who of ['verifier', 'notifier']) expect((await embed('path=a.png&for=note', who)).status).toBe(403)
  expect((await embed('path=a.png&for=note', '')).status).toBe(401)
  for (const query of ['path=a.png&for=chat', 'path=a.png&for=', 'path=a.png&for=note&for=note', 'for=note'])
    expect((await embed(query)).status, query).toBe(400)
  for (const path of ['../a.png', '.obsidian/a.png', '/a.png', 'a\\b.png', ''])
    expect((await embed(`path=${encodeURIComponent(path)}&for=note`)).status, path).toBe(404)
  expect(seen).toEqual([])
  upstream = raw(bytes(10), 'text/html')
  expect((await embed('path=a.png&for=note')).status).toBe(404)
  upstream = (_, res) => {
    res.writeHead(404)
    res.end()
  }
  expect((await embed('path=a.png&for=note')).status).toBe(404)
  upstream = (_, res) => {
    res.writeHead(500)
    res.end()
  }
  expect((await embed('path=a.png&for=note')).status).toBe(502)
})

it('途中で切れた画像を完了として返さず、本人が閉じたら読み取り口もやめる', async () => {
  upstream = (_, res) => {
    res.writeHead(200, { 'content-type': 'image/png', 'content-length': 1000 })
    res.write(bytes(10))
    setTimeout(() => res.destroy(), 20)
  }
  await expect(embed('path=a.png&for=note').then((r) => r.arrayBuffer())).rejects.toThrow()
  let closed: () => void
  const stopped = new Promise<void>((r) => (closed = r))
  upstream = (_, res) => {
    res.once('close', () => closed())
    res.writeHead(200, { 'content-type': 'image/png', 'content-length': 1000 })
    res.write(bytes(10))
  }
  const leave = new AbortController()
  const r = await fetch(`${api}/kohako/api/v1/vault-image?path=a.png&for=note`, {
    headers: { authorization: 'owner' },
    signal: leave.signal,
  })
  expect(r.status).toBe(200)
  leave.abort()
  await stopped
})
