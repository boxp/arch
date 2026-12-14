import { describe, expect, it } from 'vitest'
import { createFilesReader, folderPathOk } from './files.js'

describe('資料の一覧', () => {
  it('root と安全な相対パスだけを受け付ける', () => {
    for (const p of ['', 'Projects/a']) expect(folderPathOk(p)).toBe(true)
    for (const p of ['../a', '/a', 'a//b', '.hidden', 'a\\b']) expect(folderPathOk(p)).toBe(false)
  })
  it('8091 に送り、名前と種類だけを返す', async () => {
    const read = createFilesReader({
      base: 'http://reader:8091',
      fetch: async (url) => {
        expect(url).toBe('http://reader:8091/folders?path=Projects%2Fa')
        return Response.json({
          entries: [{ name: 'x.md', kind: 'markdown', secret: 'x' }],
        })
      },
    })
    expect(await read('Projects/a')).toEqual({
      state: 'ok',
      entries: [{ name: 'x.md', kind: 'markdown' }],
    })
  })
  it('有効なファイル時刻だけを通し、旧版や不正値は省略する', async () => {
    const entries = [
      { name: 'a.md', kind: 'markdown', mtimeMs: 2000 },
      { name: 'b.pdf', kind: 'pdf', mtimeMs: 1000 },
      { name: 'old.md', kind: 'markdown' },
      ...[null, '12', 1.5, -1, Number.MAX_SAFE_INTEGER + 1].map((mtimeMs, i) => ({
        name: `${i}.md`,
        kind: 'markdown',
        mtimeMs,
      })),
      { name: 'D', kind: 'folder', mtimeMs: 1000 },
    ]
    const read = createFilesReader({ base: 'http://reader', fetch: async () => Response.json({ entries }) })
    const result = await read('')
    expect(result).toEqual({
      state: 'ok',
      entries: entries.map((entry, i) => (i < 2 ? entry : { name: entry.name, kind: entry.kind })),
    })
  })
  it('404 と 413 を区別する', async () => {
    for (const [status, state] of [
      [404, 'not_found'],
      [413, 'too_large'],
    ] as const) {
      const read = createFilesReader({
        base: 'http://reader',
        fetch: async () => new Response(null, { status }),
      })
      expect(await read('')).toEqual({ state })
    }
  })
})

it('HTTP は本人の一覧・画像と検証用の合成一覧を分離する', async () => {
  const { createServer } = await import('node:http')
  const { createApp } = await import('./app.js')
  const { createHermes } = await import('./hermes.js')
  let calls = 0
  const hermes = createHermes({
    url: 'http://hermes',
    key: 'key',
    fetch: async () => {
      calls++
      return Response.json({
        mime: 'image/png',
        data: Buffer.from('synthetic').toString('base64'),
      })
    },
  })
  const server = createServer(
    createApp({
      authenticate: async (h) => (h.authorization as 'owner' | 'verifier' | 'notifier' | 'g2') || null,
      files: async () => {
        calls++
        return { state: 'ok', entries: [{ name: 'a.md', kind: 'markdown' }] }
      },
      hermes,
    }),
  )
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  const base = `http://127.0.0.1:${(server.address() as { port: number }).port}/kohako/api/v1/`
  const call = (who: string, route: string, path: string) =>
    fetch(base + route, {
      method: 'POST',
      headers: { authorization: who, 'content-type': 'application/json' },
      body: JSON.stringify({ path }),
    })
  try {
    for (const who of ['notifier', 'g2'])
      for (const route of ['notes/files', 'notes/image']) expect((await call(who, route, '')).status).toBe(403)
    for (const [who, scope] of [
      ['owner', 'owner'],
      ['verifier', 'fixture'],
    ]) {
      const status = await fetch(base + 'notes/status', { headers: { authorization: who } })
      expect((await status.json()).files).toBe(scope)
    }
    const synthetic = await call('verifier', 'notes/files', '')
    expect(synthetic.status).toBe(200)
    expect(synthetic.headers.get('cache-control')).toBe('private, no-store')
    expect(calls).toBe(0)
    expect((await call('verifier', 'notes/files', 'private')).status).toBe(404)
    const list = await call('owner', 'notes/files', '')
    expect(await list.json()).toEqual({
      entries: [{ name: 'a.md', kind: 'markdown' }],
    })
    expect((await call('owner', 'notes/files', '../secret')).status).toBe(404)
    const image = await call('owner', 'notes/image', 'a.png')
    expect(image.status).toBe(200)
    expect(image.headers.get('cache-control')).toBe('private, no-store')
    expect(image.headers.get('x-content-type-options')).toBe('nosniff')
    expect(Buffer.from(await image.arrayBuffer()).toString()).toBe('synthetic')
    expect((await call('owner', 'notes/image', '../secret.png')).status).toBe(404)
    const sample = await call('verifier', 'notes/image', 'Projects/kohako-home/verify/sample.png')
    expect(sample.status).toBe(200)
    expect(sample.headers.get('content-type')).toBe('image/png')
    expect((await call('verifier', 'notes/image', 'private.png')).status).toBe(404)
  } finally {
    server.closeAllConnections()
    await new Promise<void>((resolve) => server.close(() => resolve()))
  }
})
