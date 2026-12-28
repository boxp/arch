// BOXP-1304: スマホ中継の HTTP の口。期待値は Obsidian の Projects/kohako-android-relay/relay-spec.md
// 「HTTP の口（家の BFF）」の表と箇条から取る（実装を読んで写さない）。
import { generateKeyPairSync, type KeyObject, sign } from 'node:crypto'
import { createServer } from 'node:http'
import { expect, it } from 'vitest'
import { createApp } from './app.js'
import { createPhoneRelay, signedText } from './phone-relay.js'

const ISSUER = 'https://team.cloudflareaccess.com'
const AUD = 'abc123'
const DEVICE_AUD = 'def456'
const CLIENT_ID = 'relay-client.access'
const rsa = generateKeyPairSync('rsa', { modulusLength: 2048 })
const jwt = (claims: Record<string, unknown>, key: KeyObject = rsa.privateKey) => {
  const h = Buffer.from(JSON.stringify({ alg: 'RS256', kid: 'k' })).toString('base64url'),
    p = Buffer.from(JSON.stringify(claims)).toString('base64url')
  return `${h}.${p}.${sign('RSA-SHA256', Buffer.from(`${h}.${p}`), key).toString('base64url')}`
}
const serviceJwt = (over: Record<string, unknown> = {}) =>
  jwt({
    iss: ISSUER,
    aud: [DEVICE_AUD],
    exp: Date.now() / 1000 + 600,
    common_name: CLIENT_ID,
    type: 'app',
    ...over,
  })

type Who = 'owner' | 'verifier' | 'notifier' | 'g2' | 'telop' | 'evenai'

async function setup(o: { relay?: boolean; clientId?: string; hermesKey?: string } = {}) {
  const m: { value: unknown } = { value: undefined }
  const relay =
    o.relay === false
      ? undefined
      : await createPhoneRelay({
          store: {
            load: async () => m.value,
            save: async (v) => {
              m.value = JSON.parse(JSON.stringify(v))
            },
          },
          now: Date.now,
        })
  const who: { v: Who | null } = { v: 'owner' }
  const app = createApp({
    authenticate: async (h) => (h['cf-access-jwt-assertion'] ? null : who.v),
    ...(relay ? { phoneRelay: relay } : {}),
    ...(o.hermesKey ? { phoneRelayHermesKey: o.hermesKey } : {}),
    phoneRelayAccess: {
      jwks: { getKey: async () => rsa.publicKey.export({ format: 'jwk' }) },
      issuer: ISSUER,
      audience: DEVICE_AUD,
      clientId: o.clientId ?? CLIENT_ID,
    },
  })
  const server = createServer((req, res) => void app(req, res))
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
  const origin = `http://127.0.0.1:${(server.address() as { port: number }).port}`
  const base = '/kohako/api/v1/phone-relay'
  const call = (method: string, path: string, body?: unknown, headers: Record<string, string> = {}) =>
    fetch(`${origin}${base}${path}`, {
      method,
      headers: { ...(body !== undefined ? { 'content-type': 'application/json' } : {}), ...headers },
      ...(body !== undefined ? { body: typeof body === 'string' ? body : JSON.stringify(body) } : {}),
    })
  const ec = generateKeyPairSync('ec', { namedCurve: 'prime256v1' })
  const spki = ec.publicKey.export({ format: 'der', type: 'spki' }).toString('base64url')
  let n = 0
  /** 端末の要求（Access の資格と端末の鍵の署名つき）。 */
  const device = (
    path: string,
    body: unknown,
    o2: { key?: KeyObject; jwt?: string; ct?: string; signal?: AbortSignal } = {},
  ) => {
    const raw = typeof body === 'string' ? body : JSON.stringify(body)
    const full = `${base}/device/${path}`,
      time = String(Date.now()),
      nonce = `nonce-${String(n++).padStart(12, '0')}-x`
    const signature = sign('sha256', Buffer.from(signedText('POST', full, time, nonce, raw)), o2.key ?? ec.privateKey)
    return fetch(`${origin}${full}`, {
      method: 'POST',
      headers: {
        'content-type': o2.ct ?? 'application/json',
        'cf-access-jwt-assertion': o2.jwt ?? serviceJwt(),
        'x-kohako-relay-time': time,
        'x-kohako-relay-nonce': nonce,
        'x-kohako-relay-signature': signature.toString('base64'),
      },
      body: raw,
      ...(o2.signal ? { signal: o2.signal } : {}),
    })
  }
  const register = async () => {
    const { code } = (await (await call('POST', '/pair', {})).json()) as { code: string }
    return device('register', { code, publicKey: spki })
  }
  /** コハコ（Hermes）の内部入口。 */
  const hermes = (body: unknown, key: string | undefined = o.hermesKey, method = 'POST') =>
    fetch(`${origin}/internal/v1/phone-relay`, {
      method,
      headers: { 'content-type': 'application/json', ...(key ? { authorization: `Bearer ${key}` } : {}) },
      ...(method === 'POST' ? { body: typeof body === 'string' ? body : JSON.stringify(body) } : {}),
    })
  return { who, call, device, register, hermes, relay, close: () => server.close() }
}

it('本人: 状態を見る・端末を登録・機能 ON・依頼 → 端末が受け取り・結果 → 本人が結果を見る', async () => {
  const s = await setup()
  try {
    expect(await (await s.call('GET', '')).json()).toMatchObject({ registered: false, stopped: false })
    expect((await s.register()).status).toBe(200)
    expect((await s.call('POST', '/features', { verb: 'media', on: true })).status).toBe(200)
    const created = await s.call('POST', '/requests', { verb: 'media', args: { action: 'pause' } })
    expect(created.status).toBe(201)
    const { id, state } = (await created.json()) as { id: string; state: string }
    expect(state).toBe('pending')
    const got = await s.device('claim', {})
    expect(got.status).toBe(200)
    expect(await got.json()).toMatchObject({ id, verb: 'media', args: { action: 'pause' } })
    expect(
      (await s.device(`result/${id}`, { outcome: 'done', result: { sent: true, musicActive: false } })).status,
    ).toBe(200)
    expect(await (await s.call('GET', `/requests/${id}`)).json()).toMatchObject({
      id,
      state: 'done',
      origin: 'home',
      result: { sent: true, musicActive: false },
    })
    // 状態の一覧には結果の値を含めない。
    const view = (await (await s.call('GET', '')).json()) as { registered: boolean; requests: unknown[] }
    expect(view.registered).toBe(true)
    expect(JSON.stringify(view)).not.toContain('musicActive')
    // 同じ結果をもう一度は 409 not_running。
    expect(await (await s.device(`result/${id}`, { outcome: 'refused', reason: 'unsupported' })).json()).toEqual({
      error: 'not_running',
    })
  } finally {
    s.close()
  }
})

it('受付の表の応答をそのまま返す（no_device・feature_off・stopped・invalid）', async () => {
  const s = await setup()
  try {
    expect(await (await s.call('POST', '/requests', { verb: 'status' })).json()).toEqual({ error: 'no_device' })
    expect((await s.register()).status).toBe(200)
    const off = await s.call('POST', '/requests', { verb: 'status' })
    expect(off.status).toBe(409)
    expect(await off.json()).toEqual({ error: 'feature_off' })
    expect((await s.call('POST', '/requests', { verb: 'open_url', args: { url: 'https://x' } })).status).toBe(400)
    expect((await s.call('POST', '/stop', { stopped: true })).status).toBe(200)
    expect(await (await s.call('POST', '/requests', { verb: 'status' })).json()).toEqual({ error: 'stopped' })
    expect((await s.call('POST', '/stop', { stopped: 'yes' })).status).toBe(400)
    expect((await s.call('POST', '/features', { verb: 'gps', on: true })).status).toBe(400)
  } finally {
    s.close()
  }
})

it('検証用・通知用・眼鏡・ひとことは全部 403。Even は依頼を置くのと自分の依頼を見るだけ', async () => {
  const s = await setup()
  try {
    expect((await s.register()).status).toBe(200)
    for (const f of ['status', 'media', 'search']) await s.call('POST', '/features', { verb: f, on: true })
    for (const p of ['verifier', 'notifier', 'g2', 'telop'] as const) {
      s.who.v = p
      expect((await s.call('GET', '')).status).toBe(403)
      expect((await s.call('POST', '/requests', { verb: 'status' })).status).toBe(403)
      expect((await s.call('POST', '/stop', { stopped: false })).status).toBe(403)
    }
    s.who.v = 'evenai'
    expect((await s.call('GET', '')).status).toBe(403)
    expect((await s.call('POST', '/stop', { stopped: true })).status).toBe(403)
    expect((await s.call('POST', '/features', { verb: 'search', on: false })).status).toBe(403)
    expect((await s.call('POST', '/pair', {})).status).toBe(403)
    expect((await s.call('POST', '/unregister', {})).status).toBe(403)
    // 例 4: Even から search は 403 forbidden。
    expect(await (await s.call('POST', '/requests', { verb: 'search', args: { query: 'x' } })).json()).toEqual({
      error: 'forbidden',
    })
    // 例 3: Even から media は受付（起点 evenai）。
    const c = await s.call('POST', '/requests', { verb: 'media', args: { action: 'next' } })
    expect(c.status).toBe(201)
    const { id } = (await c.json()) as { id: string }
    expect(await (await s.call('GET', `/requests/${id}`)).json()).toMatchObject({ id, origin: 'evenai' })
    expect((await s.call('POST', `/requests/${id}/cancel`, {})).status).toBe(403)
    expect((await s.call('POST', `/requests/${id}/approve`, {})).status).toBe(403)
    // 本人の依頼は Even からは見えない（404）。
    s.who.v = 'owner'
    await s.device('claim', {})
    await s.device(`result/${id}`, { outcome: 'done', result: { sent: true, musicActive: true } })
    const mine = (await (await s.call('POST', '/requests', { verb: 'status' })).json()) as { id: string }
    s.who.v = 'evenai'
    expect((await s.call('GET', `/requests/${mine.id}`)).status).toBe(404)
  } finally {
    s.close()
  }
})

it('依頼箱が無い時は本人の口が 503 phone_relay_disabled、端末の口は 404', async () => {
  const s = await setup({ relay: false })
  try {
    const r = await s.call('GET', '')
    expect(r.status).toBe(503)
    expect(await r.json()).toEqual({ error: 'phone_relay_disabled' })
    expect((await s.device('claim', {})).status).toBe(404)
  } finally {
    s.close()
  }
})

it('client id が未設定なら端末の口は 404（開けない）', async () => {
  const s = await setup({ clientId: '' })
  try {
    expect((await s.device('claim', {})).status).toBe(404)
  } finally {
    s.close()
  }
})

it('端末の資格: common_name 違い・audience 違い・期限切れ・別の鍵の JWT・本人の JWT は 401', async () => {
  const s = await setup()
  try {
    expect((await s.register()).status).toBe(200)
    const other = generateKeyPairSync('rsa', { modulusLength: 2048 })
    for (const bad of [
      serviceJwt({ common_name: 'someone-else' }),
      serviceJwt({ aud: [AUD] }),
      serviceJwt({ exp: Date.now() / 1000 - 1 }),
      serviceJwt({ iss: 'https://evil.cloudflareaccess.com' }),
      jwt({ iss: ISSUER, aud: [DEVICE_AUD], exp: Date.now() / 1000 + 600, common_name: CLIENT_ID }, other.privateKey),
      jwt({ iss: ISSUER, aud: [DEVICE_AUD], exp: Date.now() / 1000 + 600, email: 'owner@example.com' }),
    ])
      expect((await s.device('claim', {}, { jwt: bad })).status).toBe(401)
    // 署名が登録した鍵でなければ 401。
    const ec2 = generateKeyPairSync('ec', { namedCurve: 'prime256v1' })
    expect((await s.device('claim', {}, { key: ec2.privateKey })).status).toBe(401)
    // 署名の header が無ければ 401。
    const r = await fetch((await s.call('GET', '')).url.replace(/\/phone-relay$/, '/phone-relay/device/claim'), {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'cf-access-jwt-assertion': serviceJwt() },
      body: '{}',
    })
    expect(r.status).toBe(401)
  } finally {
    s.close()
  }
})

it('端末の本文: application/json 以外は 415、4 KiB を超えたら 413', async () => {
  const s = await setup()
  try {
    expect((await s.register()).status).toBe(200)
    expect((await s.device('claim', '{}', { ct: 'text/plain' })).status).toBe(415)
    expect((await s.device('report', { stopped: true, pad: 'x'.repeat(5000) })).status).toBe(413)
  } finally {
    s.close()
  }
})

it('端末側の停止の知らせは本人の状態に出る', async () => {
  const s = await setup()
  try {
    expect((await s.register()).status).toBe(200)
    expect((await s.device('report', { stopped: true })).status).toBe(200)
    expect(await (await s.call('GET', '')).json()).toMatchObject({ deviceStopped: true })
  } finally {
    s.close()
  }
})

it('受け取り待ちの最中に置かれた依頼はすぐ返る（25 秒待たない）', async () => {
  const s = await setup()
  try {
    expect((await s.register()).status).toBe(200)
    await s.call('POST', '/features', { verb: 'status', on: true })
    const started = Date.now()
    const waiting = s.device('claim', {})
    await new Promise((r) => setTimeout(r, 200))
    const c = (await (await s.call('POST', '/requests', { verb: 'status' })).json()) as { id: string }
    const got = await waiting
    expect(got.status).toBe(200)
    expect(await got.json()).toMatchObject({ id: c.id, verb: 'status' })
    expect(Date.now() - started).toBeLessThan(5_000)
  } finally {
    s.close()
  }
})

it('受け取りの途中で端末が切断したら、後から置かれた依頼を渡さない（配達待ちのまま）', async () => {
  const s = await setup()
  try {
    expect((await s.register()).status).toBe(200)
    await s.call('POST', '/features', { verb: 'status', on: true })
    const ac = new AbortController()
    const waiting = s.device('claim', {}, { signal: ac.signal }).catch(() => 'aborted')
    await new Promise((r) => setTimeout(r, 200))
    ac.abort()
    expect(await waiting).toBe('aborted')
    await new Promise((r) => setTimeout(r, 200))
    const c = (await (await s.call('POST', '/requests', { verb: 'status' })).json()) as { id: string }
    await new Promise((r) => setTimeout(r, 200))
    expect(await (await s.call('GET', `/requests/${c.id}`)).json()).toMatchObject({ id: c.id, state: 'pending' })
  } finally {
    s.close()
  }
})

// 「コハコ（Hermes）の口」の例 K1〜K7。
const HKEY = 'k'.repeat(40)
const HOME_SESSION = 'kohako-web-abc123'

it('K1: 鍵なし・違う鍵は 401', async () => {
  const s = await setup({ hermesKey: HKEY })
  try {
    const body = { sessionId: HOME_SESSION, op: 'create', verb: 'status' }
    expect((await s.hermes(body, '')).status).toBe(401)
    expect((await s.hermes(body, 'x'.repeat(40))).status).toBe(401)
  } finally {
    s.close()
  }
})

it('K2: 家の会話以外（検証用・Even AI・そのほか）は 403 forbidden', async () => {
  const s = await setup({ hermesKey: HKEY })
  try {
    for (const sessionId of ['kohako-verify-abc123', 'kohako-web-evenai-abc123', 'cli-abc', 123]) {
      const r = await s.hermes({ sessionId, op: 'create', verb: 'status' })
      expect(r.status).toBe(403)
      expect(await r.json()).toEqual({ error: 'forbidden' })
    }
  } finally {
    s.close()
  }
})

it('K3: 家の会話から media pause（ON・登録済み）は配達待ち・起点 kohako、get で見える', async () => {
  const s = await setup({ hermesKey: HKEY })
  try {
    expect((await s.register()).status).toBe(200)
    expect((await s.call('POST', '/features', { verb: 'media', on: true })).status).toBe(200)
    const r = await s.hermes({ sessionId: HOME_SESSION, op: 'create', verb: 'media', args: { action: 'pause' } })
    expect(r.status).toBe(201)
    const { id, state } = (await r.json()) as { id: string; state: string }
    expect(state).toBe('pending')
    const g = await s.hermes({ sessionId: HOME_SESSION, op: 'get', id })
    expect(g.status).toBe(200)
    expect(await g.json()).toMatchObject({ id, origin: 'kohako', verb: 'media', state: 'pending' })
  } finally {
    s.close()
  }
})

it('K4: 家の会話から search は確認待ち（本人の許可待ち）', async () => {
  const s = await setup({ hermesKey: HKEY })
  try {
    expect((await s.register()).status).toBe(200)
    expect((await s.call('POST', '/features', { verb: 'search', on: true })).status).toBe(200)
    const r = await s.hermes({ sessionId: HOME_SESSION, op: 'create', verb: 'search', args: { query: '夜に駆ける' } })
    expect(r.status).toBe(201)
    expect(await r.json()).toMatchObject({ state: 'awaiting' })
  } finally {
    s.close()
  }
})

it('K5: get で家の画面が置いた依頼・無い番号は 404', async () => {
  const s = await setup({ hermesKey: HKEY })
  try {
    expect((await s.register()).status).toBe(200)
    expect((await s.call('POST', '/features', { verb: 'status', on: true })).status).toBe(200)
    const { id } = (await (await s.call('POST', '/requests', { verb: 'status' })).json()) as { id: string }
    expect((await s.hermes({ sessionId: HOME_SESSION, op: 'get', id })).status).toBe(404)
    expect((await s.hermes({ sessionId: HOME_SESSION, op: 'get', id: 'zzzzzzzzzzzz' })).status).toBe(404)
  } finally {
    s.close()
  }
})

it('K6: 一覧にない操作・余計なキー・JSON でない本文は 400 invalid、受付の表の応答はそのまま', async () => {
  const s = await setup({ hermesKey: HKEY })
  try {
    for (const body of [
      { sessionId: HOME_SESSION, op: 'approve', id: 'zzzzzzzzzzzz' },
      { sessionId: HOME_SESSION, op: 'create', verb: 'status', extra: 1 },
      { sessionId: HOME_SESSION, op: 'get', id: 'zzzzzzzzzzzz', verb: 'status' },
      '{',
    ]) {
      const r = await s.hermes(body)
      expect(r.status).toBe(400)
      expect(await r.json()).toEqual({ error: 'invalid' })
    }
    expect(await (await s.hermes({ sessionId: HOME_SESSION, op: 'create', verb: 'status' })).json()).toEqual({
      error: 'no_device',
    })
    expect((await s.hermes({}, HKEY, 'GET')).status).toBe(405)
  } finally {
    s.close()
  }
})

it('K7: Hermes のキーが無い・依頼箱が無い時は 404', async () => {
  const a = await setup()
  const b = await setup({ hermesKey: HKEY, relay: false })
  try {
    expect((await a.hermes({ sessionId: HOME_SESSION, op: 'create', verb: 'status' }, HKEY)).status).toBe(404)
    expect((await b.hermes({ sessionId: HOME_SESSION, op: 'create', verb: 'status' })).status).toBe(404)
  } finally {
    a.close()
    b.close()
  }
})

// BOXP-1505: 本人の Even AI の会話からは再生の操作（media）だけ。例 K8〜K12。
const EVEN_SESSION = 'kohako-web-evenai-abc123'
const PLAY = { op: 'create', verb: 'media', args: { action: 'play' } }

it('K8・K9: Even AI の会話から media play は起点 evenai で 1 件だけ端末に渡り、結果が見える', async () => {
  const s = await setup({ hermesKey: HKEY })
  try {
    expect((await s.register()).status).toBe(200)
    expect((await s.call('POST', '/features', { verb: 'media', on: true })).status).toBe(200)
    const r = await s.hermes({ sessionId: EVEN_SESSION, ...PLAY })
    expect(r.status).toBe(201)
    const { id, state } = (await r.json()) as { id: string; state: string }
    expect(state).toBe('pending')
    const again = await s.hermes({ sessionId: EVEN_SESSION, ...PLAY })
    expect(again.status).toBe(409)
    expect(await again.json()).toEqual({ error: 'busy' })
    expect(await s.relay?.claim(0)).toMatchObject({ id, verb: 'media', args: { action: 'play' } })
    expect(await s.relay?.claim(0)).toBeUndefined()
    expect(await s.relay?.result(id, { outcome: 'done', result: { sent: true, musicActive: true } })).toEqual({
      status: 200,
    })
    const g = await s.hermes({ sessionId: EVEN_SESSION, op: 'get', id })
    expect(g.status).toBe(200)
    expect(await g.json()).toMatchObject({
      id,
      origin: 'evenai',
      verb: 'media',
      state: 'done',
      result: { sent: true, musicActive: true },
    })
  } finally {
    s.close()
  }
})

it('K2（Even AI）: status・search は機能 ON でも 403 で依頼を作らない', async () => {
  const s = await setup({ hermesKey: HKEY })
  try {
    expect((await s.register()).status).toBe(200)
    for (const verb of ['status', 'search'])
      expect((await s.call('POST', '/features', { verb, on: true })).status).toBe(200)
    for (const x of [{ verb: 'status' }, { verb: 'search', args: { query: '夜に駆ける' } }]) {
      const r = await s.hermes({ sessionId: EVEN_SESSION, op: 'create', ...x })
      expect(r.status).toBe(403)
      expect(await r.json()).toEqual({ error: 'forbidden' })
    }
    expect(await s.relay?.claim(0)).toBeUndefined()
  } finally {
    s.close()
  }
})

it('K10: Even AI の会話でも未登録・機能 OFF・家の停止は断る', async () => {
  const s = await setup({ hermesKey: HKEY })
  const refused = async () => {
    const r = await s.hermes({ sessionId: EVEN_SESSION, ...PLAY })
    return [r.status, await r.json()]
  }
  try {
    expect(await refused()).toEqual([409, { error: 'no_device' }])
    expect((await s.register()).status).toBe(200)
    expect(await refused()).toEqual([409, { error: 'feature_off' }])
    expect((await s.call('POST', '/features', { verb: 'media', on: true })).status).toBe(200)
    expect((await s.call('POST', '/stop', { stopped: true })).status).toBe(200)
    expect(await refused()).toEqual([409, { error: 'stopped' }])
  } finally {
    s.close()
  }
})

it('K11: Even AI の会話と家の会話は、互いの依頼や家の画面の依頼を get で見られない', async () => {
  const s = await setup({ hermesKey: HKEY })
  const status = async (sessionId: string, id: string) => (await s.hermes({ sessionId, op: 'get', id })).status
  const settle = (id: string) => s.relay?.result(id, { outcome: 'refused', reason: 'unsupported' })
  try {
    expect((await s.register()).status).toBe(200)
    expect((await s.call('POST', '/features', { verb: 'media', on: true })).status).toBe(200)
    const place = async (sessionId: string) => {
      const { id } = (await (await s.hermes({ sessionId, ...PLAY })).json()) as { id: string }
      await s.relay?.claim(0)
      await settle(id)
      return id
    }
    const even = await place(EVEN_SESSION)
    const home = await place(HOME_SESSION)
    const { id: screen } = (await (
      await s.call('POST', '/requests', { verb: 'media', args: { action: 'play' } })
    ).json()) as { id: string }
    expect(await status(EVEN_SESSION, even)).toBe(200)
    expect(await status(EVEN_SESSION, home)).toBe(404)
    expect(await status(EVEN_SESSION, screen)).toBe(404)
    expect(await status(HOME_SESSION, even)).toBe(404)
    expect(await status(HOME_SESSION, home)).toBe(200)
  } finally {
    s.close()
  }
})

it('K12: Even AI の会話に似た別の session は 403', async () => {
  const s = await setup({ hermesKey: HKEY })
  try {
    expect((await s.register()).status).toBe(200)
    expect((await s.call('POST', '/features', { verb: 'media', on: true })).status).toBe(200)
    for (const sessionId of [
      'kohako-web-evenai-',
      'kohako-web-evenai-ABC123',
      'kohako-web-evenai-abc123-x',
      'kohako-web-evenai-000abc',
      'kohako-verify-evenai-abc123',
      'kohako-verify-abc123',
      'kohako-g2-abc123',
    ])
      expect((await s.hermes({ sessionId, ...PLAY })).status).toBe(403)
    expect(await s.relay?.claim(0)).toBeUndefined()
  } finally {
    s.close()
  }
})

// TD-01: 登録の失敗の理由は端末に返す（仕様「登録の結果と見え方」）。
it('端末の登録: 合い言葉が無い・違うは理由つきの 401、Access の JWT が違えば unauthenticated', async () => {
  const s = await setup()
  try {
    const ec = generateKeyPairSync('ec', { namedCurve: 'prime256v1' })
    const spki = ec.publicKey.export({ format: 'der', type: 'spki' }).toString('base64url')
    const r1 = await s.device('register', { code: 'ABCD2345', publicKey: spki }, { key: ec.privateKey })
    expect(r1.status).toBe(401)
    expect(await r1.json()).toEqual({ error: 'pairing_none' })
    const { code } = (await (await s.call('POST', '/pair', {})).json()) as { code: string }
    const wrong = code === 'ZZZZ2222' ? 'YYYY3333' : 'ZZZZ2222'
    const r2 = await s.device('register', { code: wrong, publicKey: spki }, { key: ec.privateKey })
    expect(r2.status).toBe(401)
    expect(await r2.json()).toEqual({ error: 'pairing_mismatch' })
    const r3 = await s.device(
      'register',
      { code, publicKey: spki },
      { key: ec.privateKey, jwt: serviceJwt({ common_name: 'other.access' }) },
    )
    expect(r3.status).toBe(401)
    expect(await r3.json()).toEqual({ error: 'unauthenticated' })
    const view = (await (await s.call('GET', '')).json()) as Record<string, unknown>
    expect((view.lastRegister as { result: string }).result).toBe('pairing_mismatch')
    expect((await s.device('register', { code, publicKey: spki }, { key: ec.privateKey })).status).toBe(200)
    const v2 = (await (await s.call('GET', '')).json()) as Record<string, unknown>
    expect(v2).toMatchObject({ registered: true, lastRegister: { result: 'ok' } })
    expect(typeof v2.registeredAt).toBe('string')
  } finally {
    s.close()
  }
})
