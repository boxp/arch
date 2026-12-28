import { createServer } from 'node:http'
import { expect, it } from 'vitest'
import { createApp } from './app.js'
import { createMediaReader, mediaType, syntheticMedia } from './media.js'

// 期待値は vault の note-preview-spec.md「素材置き場（vault の外）」（BOXP-1441）から。
const MiB = 1024 * 1024
const pad = (head: Buffer | string, size: number) => {
  const b = Buffer.alloc(size)
  Buffer.from(head as string, 'latin1').copy(b)
  return b
}
const HEAD: Record<string, string> = {
  png: '\x89PNG\r\n\x1a\n',
  jpg: '\xff\xd8\xff',
  jpeg: '\xff\xd8\xff',
  gif: 'GIF89a',
  webp: 'RIFF0000WEBP',
  webm: '\x1a\x45\xdf\xa3',
  mp4: '0000ftypisom',
  wav: 'RIFF0000WAVE',
  mp3: 'ID3',
  ogg: 'OggS',
  m4a: '0000ftypM4A ',
}
const reader = (respond: () => Response, seen: string[] = []) =>
  createMediaReader({
    base: 'http://reader:8091/',
    fetch: async (input) => {
      seen.push(String(input))
      return respond()
    },
  })

it('対象の形式と vault 相対のパスだけを通す', () => {
  for (const p of ['Projects/a/media/x.png', '資料/例.WEBM', 'a.wav']) expect(mediaType(p)).toBeTruthy()
  for (const p of [
    '',
    '/home/boxp/x.png',
    '../x.png',
    'a/../x.png',
    'a/.ssh/x.png',
    'a//x.png',
    'a\\x.png',
    'a\n.png',
    'a.svg',
    'a.html',
    'a.md',
    'a.constructor',
    'png',
    `${'d'.repeat(1498)}.png`,
  ])
    expect(mediaType(p)).toBeUndefined()
})
it.each(Object.keys(HEAD))('%s: 上限ちょうどは読め、1 バイト超は too_large、中身が違えば not_found', async (ext) => {
  const max = (/png|jpe?g|gif|webp/.test(ext) ? 5 : 30) * MiB
  const seen: string[] = []
  const ok = await reader(() => new Response(pad(HEAD[ext], max)), seen)(`Projects/a/media/x.${ext}`)
  expect(ok.state).toBe('ok')
  expect(seen).toEqual([`http://reader:8091/media?path=Projects%2Fa%2Fmedia%2Fx.${ext}`])
  expect((await reader(() => new Response(pad(HEAD[ext], max + 1)))(`x.${ext}`)).state).toBe('too_large')
  expect((await reader(() => new Response('<script>'))(`x.${ext}`)).state).toBe('not_found')
})
it('読み取り口の応答を分け、不正なパスでは行かない', async () => {
  const seen: string[] = []
  expect((await reader(() => new Response('x'), seen)('../x.png')).state).toBe('invalid')
  expect(seen).toEqual([])
  for (const [status, state] of [
    [404, 'not_found'],
    [413, 'too_large'],
    [500, 'unavailable'],
  ] as const)
    expect((await reader(() => new Response('', { status }))('x.png')).state).toBe(state)
  expect((await createMediaReader({ base: ' ', fetch })('x.png')).state).toBe('unavailable')
  const down = reader(() => {
    throw Error('down')
  })
  expect((await down('x.png')).state).toBe('unavailable')
})
it('検証用は固定の合成画像だけ', () => {
  expect(syntheticMedia('Projects/kohako-home/verify/media/sample.png').state).toBe('ok')
  expect(syntheticMedia('Projects/a/media/x.png').state).toBe('not_found')
})
it('POST notes/media: 本人だけ・クエリ不可・応答ヘッダー', async () => {
  const calls: string[] = []
  const states = { 'big.png': 'too_large', 'down.png': 'unavailable', 'none.png': 'not_found' } as const
  const server = createServer(
    createApp({
      authenticate: async (h) => h.authorization as 'owner' | 'verifier' | 'g2' | 'telop' | 'notifier',
      g2Mode: 'write',
      media: async (path) => {
        calls.push(path)
        return path in states
          ? { state: states[path as keyof typeof states] }
          : { state: 'ok', bytes: Buffer.from('movie'), mime: 'video/webm' }
      },
    }),
  )
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  const url = `http://127.0.0.1:${(server.address() as { port: number }).port}/kohako/api/v1/notes/media`
  const post = (authorization: string, path = 'a/v.webm', suffix = '') =>
    fetch(url + suffix, {
      method: 'POST',
      headers: { authorization, 'content-type': 'application/json' },
      body: JSON.stringify({ path }),
    })
  try {
    for (const role of ['g2', 'telop', 'notifier']) expect((await post(role)).status).toBe(403)
    expect((await post('verifier')).status).toBe(404)
    expect((await post('verifier', 'Projects/kohako-home/verify/media/sample.png')).status).toBe(200)
    expect((await post('owner', '../v.webm')).status).toBe(400)
    expect((await post('owner', 'a/v.svg')).status).toBe(400)
    expect((await post('owner', 'a/v.webm', '?path=a/v.webm')).status).toBe(400)
    expect((await fetch(url, { headers: { authorization: 'owner' } })).status).toBe(405)
    expect(calls).toEqual([])
    const r = await post('owner')
    expect(r.status).toBe(200)
    expect(r.headers.get('content-type')).toBe('video/webm')
    expect(r.headers.get('cache-control')).toBe('private, no-store')
    expect(r.headers.get('x-content-type-options')).toBe('nosniff')
    expect(r.headers.get('content-security-policy')).toBe("default-src 'none'; sandbox")
    expect(await r.text()).toBe('movie')
    expect((await post('owner', 'big.png')).status).toBe(413)
    expect((await post('owner', 'down.png')).status).toBe(503)
    expect((await post('owner', 'none.png')).status).toBe(404)
  } finally {
    server.close()
  }
})
