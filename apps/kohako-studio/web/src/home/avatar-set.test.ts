// BOXP-1364: 期待値は vault Projects/kohako-home/video-avatar-spec.md「第12版」の表から取る。
import { expect, it, vi } from 'vitest'
import { AVATAR_FILES } from '../../../bff/src/avatar-list'
import { AVATAR_SET, createAvatarSource, wantsLight } from './avatar-set'

const file = (c: string) => c.repeat(64),
  track = { track: [], end: [], next: [] }
const set = { rest: { std: [file('a'), 3], light: [file('b'), 2], track }, evil: { std: [file('e'), 1] } }
const serve = (over: Record<string, () => Response> = {}) =>
  vi.fn(async (input: unknown, _init?: RequestInit) => {
    const name = String(input).replace('/kohako/api/v1/avatar/', '')
    const bodies: Record<string, () => Response> = {
      [AVATAR_SET]: () => Response.json(set),
      [file('a')]: () => new Response('std'),
      [file('b')]: () => new Response('li'),
      ...over,
    }
    return bodies[name]?.() ?? new Response('', { status: 404 })
  })
const source = (fetcher: ReturnType<typeof serve>, light = false) =>
  createAvatarSource({ fetcher: fetcher as unknown as typeof fetch, light: () => light })

it('目録は 1 回だけ読み、表示に合う方の動画だけを本人の証明つきで読む', async () => {
  for (const [light, body, name] of [
    [false, 'std', file('a')],
    [true, 'li', file('b')],
  ] as const) {
    const fetcher = serve(),
      load = source(fetcher, light)
    const clip = await load('rest')
    expect(clip.name).toBe('rest')
    expect(clip.blob.type).toBe('video/webm')
    expect(await clip.blob.text()).toBe(body)
    await load('rest')
    expect(fetcher.mock.calls.map(([u]) => String(u).split('/').pop())).toEqual([AVATAR_SET, name, name])
    for (const [, init] of fetcher.mock.calls)
      expect(init).toMatchObject({ credentials: 'same-origin', redirect: 'error' })
  }
})
it('目録に無い動き・大きさの違う動画・未ログインは失敗し、目録は次に読み直す', async () => {
  await expect(source(serve())('talk')).rejects.toThrow('avatar_unknown')
  await expect(source(serve({ [file('a')]: () => new Response('st') }))('rest')).rejects.toThrow('avatar_size')
  let down = true
  const load = source(serve({ [AVATAR_SET]: () => (down ? new Response('', { status: 401 }) : Response.json(set)) }))
  await expect(load('rest')).rejects.toThrow('avatar_401')
  down = false
  expect((await load('rest')).name).toBe('rest')
})
it('応答が止まった読込は諦め、次に読み直せる', async () => {
  let stuck = true
  const good = serve(),
    fetcher = vi.fn((input: unknown, init?: RequestInit) =>
      stuck && String(input).endsWith(file('a'))
        ? new Promise<Response>((_, reject) =>
            init?.signal?.addEventListener('abort', () => reject(init.signal?.reason)),
          )
        : good(input),
    )
  const load = createAvatarSource({ fetcher: fetcher as unknown as typeof fetch, light: () => false, timeoutMs: 20 })
  await expect(load('rest')).rejects.toThrow(/timeout/i)
  stuck = false
  expect(await (await load('rest')).blob.text()).toBe('std')
})
it('小さい表示と通信量の節約では軽量版', () => {
  const pc = { width: 1280, height: 1200, ratio: 1, saveData: false }
  expect(wantsLight(pc)).toBe(false)
  expect(wantsLight({ ...pc, width: 600 })).toBe(true)
  expect(wantsLight({ ...pc, height: 1100 })).toBe(true)
  expect(wantsLight({ ...pc, height: 900, ratio: 2 })).toBe(false)
  expect(wantsLight({ ...pc, saveData: true })).toBe(true)
})
it('目録はサーバーが配る一覧にある', () => {
  expect(AVATAR_FILES).toHaveProperty(AVATAR_SET)
})
