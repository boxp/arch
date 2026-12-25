// 期待値は vault の Projects/kohako-home/access-keys-spec.md の決まりから書く（実装からは取らない）。
import { describe, expect, it, vi } from 'vitest'
import { createJwksProvider } from './jwks.js'

const MIN = 60_000
const body = (...kids: string[]) => new Response(JSON.stringify({ keys: kids.map((kid) => ({ kty: 'RSA', kid })) }))
function setup(respond: () => Response | Promise<Response>) {
  const clock = { t: 1_000_000 }
  const at: number[] = []
  const errors: string[] = []
  const jwks = createJwksProvider({
    url: 'https://team.example/certs',
    now: () => clock.t,
    fetch: (async () => {
      at.push(clock.t)
      return respond()
    }) as typeof fetch,
    onError: (reason) => errors.push(reason),
  })
  return { jwks, clock, at, errors }
}
/** 裏の取り直しが終わるまで回す。 */
const settle = () => new Promise((resolve) => setTimeout(resolve, 0))

describe('Access の公開鍵の控え', () => {
  it('5 分を過ぎた取り直しが失敗しても 10 分未満は通し、10 分で必ず止め、成功すればすぐ戻る', async () => {
    let up = true
    const s = setup(() => (up ? body('a') : new Response('', { status: 502 })))
    const start = s.clock.t
    expect(await s.jwks.getKey('a')).not.toBeNull()
    up = false
    s.clock.t = start + 5 * MIN
    expect(await s.jwks.getKey('a')).not.toBeNull()
    await settle()
    expect(s.at).toHaveLength(2)
    s.clock.t = start + 10 * MIN - 1
    expect(await s.jwks.getKey('a')).not.toBeNull()
    await settle()
    s.clock.t = start + 10 * MIN
    expect(await s.jwks.getKey('a')).toBeNull()
    up = true
    s.clock.t += 5_000
    expect(await s.jwks.getKey('a')).not.toBeNull()
  })

  it('起動直後の 1 回目が失敗しても 5 秒後の要求で通る', async () => {
    let up = false
    const s = setup(() => {
      if (!up) throw Error('getaddrinfo EAI_AGAIN')
      return body('a')
    })
    expect(await s.jwks.getKey('a')).toBeNull()
    up = true
    s.clock.t += 4_999
    expect(await s.jwks.getKey('a')).toBeNull()
    expect(s.at).toHaveLength(1)
    s.clock.t += 1
    expect(await s.jwks.getKey('a')).not.toBeNull()
  })

  it('使える鍵がある要求は、返事の来ない裏の取り直しを待たない。取得は同時に 1 本', async () => {
    let hang = false
    const s = setup(() => (hang ? new Promise<Response>(() => {}) : body('a')))
    await s.jwks.getKey('a')
    hang = true
    s.clock.t += 5 * MIN
    const results = await Promise.all([s.jwks.getKey('a'), s.jwks.getKey('a'), s.jwks.getKey('a')])
    expect(results.every(Boolean)).toBe(true)
    expect(s.at).toHaveLength(2)
  })

  it('要求が無くても maintain が起動時と 5 分ごとに取り直す', async () => {
    const s = setup(() => body('a'))
    await s.jwks.maintain()
    expect(s.at).toHaveLength(1)
    s.clock.t += 5 * MIN - 1
    await s.jwks.maintain()
    expect(s.at).toHaveLength(1)
    s.clock.t += 1
    await s.jwks.maintain()
    expect(s.at).toHaveLength(2)
  })

  it('知らない kid は成功から 60 秒は取りに行かず、過ぎれば取り直して新しい鍵で通す', async () => {
    let kids = ['a']
    const s = setup(() => body(...kids))
    await s.jwks.getKey('a')
    kids = ['a', 'b']
    s.clock.t += 59_999
    expect(await s.jwks.getKey('b')).toBeNull()
    expect(s.at).toHaveLength(1)
    s.clock.t += 1
    expect(await s.jwks.getKey('b')).not.toBeNull()
    expect(s.at).toHaveLength(2)
  })

  it.each([
    ['鍵の一覧でない', () => new Response('{}')],
    ['使える鍵が無い', () => new Response('{"keys":[]}')],
    ['JSON でない', () => new Response('<html>')],
  ])('応答が「%s」なら失敗とみなし、控えは期限まで残して理由を記録する', async (_, bad) => {
    const answer = vi
      .fn<() => Response>()
      .mockImplementationOnce(() => body('a'))
      .mockImplementation(bad)
    const s = setup(answer)
    await s.jwks.getKey('a')
    s.clock.t += 5 * MIN
    await s.jwks.maintain()
    expect(await s.jwks.getKey('a')).not.toBeNull()
    expect(s.errors).toHaveLength(1)
  })

  it('並びを列挙しても、期限切れの鍵を出さず、取得の間隔を破らず、使える間は締め出さない', async () => {
    // 1 手 = 時間の経過 × 取得の成否 × 要求の kid（8 種）。5 手の並びを全部 = 32768 通り。
    const moves = [5_000, 60_000, 5 * MIN, 10 * MIN].flatMap((dt) => [true, false].map((ok) => ({ dt, ok })))
    let cases = 0
    const run = async (seq: { dt: number; ok: boolean }[]) => {
      let ok = true
      const s = setup(() => (ok ? body('a') : new Response('', { status: 500 })))
      const outcomes: { t: number; ok: boolean }[] = []
      let lastOk = Number.NEGATIVE_INFINITY
      for (const [i, move] of seq.entries()) {
        s.clock.t += move.dt
        ok = move.ok
        const before = s.at.length
        const key = await s.jwks.getKey(i % 2 ? 'unknown' : 'a')
        await settleMicro()
        for (const t of s.at.slice(before)) {
          const last = outcomes.at(-1)
          if (last) expect(t - last.t).toBeGreaterThanOrEqual(last.ok ? MIN : 5_000)
          outcomes.push({ t, ok })
          if (ok) lastOk = t
        }
        expect(s.at.length - before).toBeLessThanOrEqual(1)
        const usable = s.clock.t - lastOk < 10 * MIN
        expect(key !== null).toBe(i % 2 ? false : usable)
      }
      cases++
    }
    const settleMicro = () => new Promise((resolve) => setImmediate(resolve))
    const walk = async (prefix: typeof moves): Promise<void> => {
      if (prefix.length === 5) return run(prefix)
      for (const move of moves) await walk([...prefix, move])
    }
    await walk([])
    expect(cases).toBe(8 ** 5)
  }, 60_000)
})
