// BOXP-799: Hermes の toolset が許可リストと違っても送信は止めず警告だけにする（vault Projects/kohako-home/toolset-check-spec.md）
import { afterEach, expect, it, vi } from 'vitest'
import { createHermes } from './hermes.js'

const SURFACE = 'home'
const allowed = ['file', 'memory']
function fake(toolsets: () => Response | Promise<Response>) {
  const calls: string[] = []
  const fetcher = (async (url: string, init?: RequestInit) => {
    const path = new URL(url).pathname
    calls.push(`${init?.method ?? 'GET'} ${path}`)
    if (path === '/v1/toolsets') return toolsets()
    if (path === '/v1/runs') return Response.json({ run_id: 'run1' }, { status: 202 })
    return Response.json({ status: 'completed', output: 'ok' })
  }) as unknown as typeof fetch
  return { calls, fetcher }
}
const list = (...names: string[]) => Response.json({ data: names.map((name) => ({ name, enabled: true })) })
const run = { idempotencyKey: 'i', input: 'x', sessionId: 's', instructions: '' }
afterEach(() => vi.restoreAllMocks())

it('一致した時は警告なしで送る', async () => {
  const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
  const f = fake(() => list('memory', 'file'))
  const h = createHermes({
    url: 'http://h',
    key: 'k',
    fetch: f.fetcher,
    allowedToolsets: allowed,
    sleep: async () => {},
  })
  expect(await h.execute(run)).toEqual({ status: 'done', text: 'ok' })
  expect(f.calls.slice(0, 2)).toEqual(['GET /v1/toolsets', 'POST /v1/runs'])
  expect(warn).not.toHaveBeenCalled()
})
it('Hermes に toolset が増えた・減った時は警告を出して送る（toolsets_open にしない）', async () => {
  const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
  const f = fake(() => list('file', 'kohako-hikae'))
  const h = createHermes({
    url: 'http://h',
    key: 'k',
    fetch: f.fetcher,
    allowedToolsets: allowed,
    sleep: async () => {},
  })
  expect(await h.execute(run)).toEqual({ status: 'done', text: 'ok' })
  expect(f.calls).toContain('POST /v1/runs')
  expect(warn).toHaveBeenCalledTimes(1)
  expect(JSON.parse(String(warn.mock.calls[0][0]))).toEqual({
    level: 'warn',
    event: 'hermes_toolsets_warning',
    surface: SURFACE,
    reason: 'mismatch',
    added: 'kohako-hikae',
    missing: 'memory',
  })
})
it('応答の形が読めない時（404・data が配列でない）も警告を出して送る', async () => {
  for (const body of [() => new Response('{}', { status: 404 }), () => Response.json({ data: 'x' })]) {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    const f = fake(body)
    const h = createHermes({
      url: 'http://h',
      key: 'k',
      fetch: f.fetcher,
      allowedToolsets: allowed,
      sleep: async () => {},
    })
    expect(await h.execute(run)).toEqual({ status: 'done', text: 'ok' })
    expect(warn).toHaveBeenCalledTimes(1)
    expect(JSON.parse(String(warn.mock.calls[0][0]))).toMatchObject({
      event: 'hermes_toolsets_warning',
      surface: SURFACE,
      reason: 'unreadable',
    })
    vi.restoreAllMocks()
  }
})
it('Hermes に届かない時は従来どおり送らずに hermes_unavailable', async () => {
  const f = fake(() => {
    throw Error('network')
  })
  const h = createHermes({
    url: 'http://h',
    key: 'k',
    fetch: f.fetcher,
    allowedToolsets: allowed,
    sleep: async () => {},
  })
  expect(await h.execute(run)).toEqual({ status: 'failed', error: 'hermes_unavailable' })
  expect(f.calls).toEqual(['GET /v1/toolsets'])
})
it('確認と警告は 10 分に 1 回まで', async () => {
  const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
  let t = 0
  const f = fake(() => list('file', 'kohako-hikae'))
  const h = createHermes({
    url: 'http://h',
    key: 'k',
    fetch: f.fetcher,
    now: () => t,
    allowedToolsets: allowed,
    sleep: async () => {},
  })
  await h.execute(run)
  t = 5 * 60_000
  await h.execute(run)
  expect(f.calls.filter((c) => c === 'GET /v1/toolsets')).toHaveLength(1)
  expect(f.calls.filter((c) => c === 'POST /v1/runs')).toHaveLength(2)
  expect(warn).toHaveBeenCalledTimes(1)
  t = 11 * 60_000
  await h.execute(run)
  expect(f.calls.filter((c) => c === 'GET /v1/toolsets')).toHaveLength(2)
  expect(warn).toHaveBeenCalledTimes(2)
})
it('同時に来た発言でも確認と警告は 1 回だけ', async () => {
  const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
  let release: () => void = () => {}
  const gate = new Promise<void>((r) => {
    release = r
  })
  const f = fake(async () => {
    await gate
    return list('file', 'kohako-hikae')
  })
  const h = createHermes({
    url: 'http://h',
    key: 'k',
    fetch: f.fetcher,
    allowedToolsets: allowed,
    sleep: async () => {},
  })
  const a = h.execute(run)
  const b = h.execute(run)
  release()
  expect(await a).toEqual({ status: 'done', text: 'ok' })
  expect(await b).toEqual({ status: 'done', text: 'ok' })
  expect(f.calls.filter((c) => c === 'GET /v1/toolsets')).toHaveLength(1)
  expect(warn).toHaveBeenCalledTimes(1)
})
it('Hermes に届かない時は警告を出さず（接続障害と区別）、次の発言で確認し直す', async () => {
  const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
  let down = true
  const f = fake(() => {
    if (down) throw Error('network')
    return list('memory', 'file')
  })
  const h = createHermes({
    url: 'http://h',
    key: 'k',
    fetch: f.fetcher,
    allowedToolsets: allowed,
    sleep: async () => {},
  })
  expect(await h.execute(run)).toEqual({ status: 'failed', error: 'hermes_unavailable' })
  down = false
  expect(await h.execute(run)).toEqual({ status: 'done', text: 'ok' })
  expect(f.calls.filter((c) => c === 'GET /v1/toolsets')).toHaveLength(2)
  expect(warn).not.toHaveBeenCalled()
})
