// 期待値は現行仕様 Projects/kohako-home/video-avatar-spec.md「第12版: 素材の置き場所と配り方」の表から（BOXP-1364）。
import { afterEach, beforeEach, expect, it } from 'vitest'
import { createHash } from 'node:crypto'
import { mkdtemp, readdir, rm } from 'node:fs/promises'
import { createServer, type Server } from 'node:http'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createApp } from './app.js'
import { createAvatarFiles } from './avatar-files.js'
import { AVATAR_FILES } from './avatar-list.js'

const sha = (b: Buffer) => createHash('sha256').update(b).digest('hex')
const clip = Buffer.from('動画'.repeat(50_000)),
  other = Buffer.from('別の動画'),
  stranger = Buffer.from('一覧に無い')
type As = 'owner' | 'verifier' | 'notifier' | 'g2' | 'evenai' | 'telop' | 'talk' | null
let dir: string, servers: Server[]
beforeEach(async () => {
  dir = await mkdtemp(join(tmpdir(), 'avatar-'))
  servers = []
})
afterEach(async () => {
  for (const s of servers) s.close()
  await rm(dir, { recursive: true, force: true })
})
const start = async (as: As, dataDir: string | undefined = dir) => {
  const server = createServer(
    createApp({
      authenticate: async () => as,
      g2Mode: 'write',
      avatar: await createAvatarFiles(dataDir, { [sha(clip)]: clip.length, [sha(other)]: other.length }),
    }),
  )
  servers.push(server)
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
  const a = server.address()
  if (!a || typeof a === 'string') throw Error('no address')
  return (name: string) => `http://127.0.0.1:${a.port}/kohako/api/v1/avatar/${name}`
}
const put = async (url: string, body: Buffer) =>
  (await fetch(url, { method: 'PUT', body: new Uint8Array(body) })).status
const files = () => readdir(join(dir, 'avatar'))

it('検証用が置いた素材を、本人が名前どおりの内容で受け取り、本人の端末だけに残せる', async () => {
  const owner = await start('owner'),
    verifier = await start('verifier')
  expect((await fetch(owner(sha(clip)))).status).toBe(404)
  expect(await put(verifier(sha(clip)), clip)).toBe(201)
  const r = await fetch(owner(sha(clip)))
  expect(r.status).toBe(200)
  expect(sha(Buffer.from(await r.arrayBuffer()))).toBe(sha(clip))
  expect(r.headers.get('cache-control')).toBe('private, max-age=31536000, immutable, no-transform')
  expect(r.headers.get('content-type')).toBe('application/octet-stream')
  expect(r.headers.get('x-content-type-options')).toBe('nosniff')
  expect((await fetch(owner(sha(other)))).status).toBe(404)
})
it('未ログインは 401、家の外の入口は 403 で、中身を返さず置けもしない', async () => {
  await put((await start('verifier'))(sha(clip)), clip)
  for (const [as, status] of [
    [null, 401],
    ...(['notifier', 'g2', 'evenai', 'telop', 'talk'] as const).map((x) => [x, 403] as const),
  ] as const) {
    const url = (await start(as))(sha(clip)),
      r = await fetch(url)
    expect(r.status).toBe(status)
    expect(await r.text()).not.toContain('動画')
    expect(await put(url, clip)).toBe(status)
  }
})
it('本人は置けない。一覧に無い名前・違う内容・途中までの内容は残らない', async () => {
  expect(await put((await start('owner'))(sha(clip)), clip)).toBe(403)
  const url = await start('verifier')
  for (const name of [sha(stranger), sha(clip).toUpperCase(), '..%2f..%2fetc', '', '__proto__', 'constructor'])
    expect(await put(url(name), stranger)).toBe(404)
  expect(await put(url(sha(clip)), other)).toBe(400)
  expect(await put(url(sha(clip)), clip.subarray(0, 1000))).toBe(400)
  expect(await put(url(sha(other)), clip)).toBe(413)
  expect(await files()).toEqual([])
})
it('保存領域が無ければ 404', async () => {
  const server = createServer(createApp({ authenticate: async () => 'owner' }))
  servers.push(server)
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
  const a = server.address()
  if (!a || typeof a === 'string') throw Error('no address')
  expect((await fetch(`http://127.0.0.1:${a.port}/kohako/api/v1/avatar/${sha(clip)}`)).status).toBe(404)
  expect(await createAvatarFiles(undefined)).toBeUndefined()
})
it('一覧は SHA-256 と、受け取れる大きさのバイト数だけ', () => {
  expect(Object.keys(AVATAR_FILES).length).toBeGreaterThan(0)
  for (const [name, size] of Object.entries(AVATAR_FILES)) {
    expect(name).toMatch(/^[0-9a-f]{64}$/)
    expect(size).toBeGreaterThan(0)
    expect(size).toBeLessThanOrEqual(8 * 1024 * 1024)
  }
})
