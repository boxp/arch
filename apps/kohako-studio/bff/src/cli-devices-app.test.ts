// BOXP-1557: 「登録した端末」の HTTP の口。期待値は vault の Projects/is01/kohako-cui-trusted-device.md の決まりと例から
// 取る（実装を読んで写さない）。
import { generateKeyPairSync, type KeyObject, randomBytes, sign } from 'node:crypto'
import { mkdtemp, readFile, rm } from 'node:fs/promises'
import { createServer, request } from 'node:http'
import { connect } from 'node:net'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterEach, expect, it, vi } from 'vitest'
import { createApp, homeInstructions } from './app.js'
import { createCliDevices } from './cli-devices.js'
import { readConfig } from './config.js'
import { createConversation, DEVICE_ENTRY, G2_ENTRY } from './conversation.js'
import { createHermes } from './hermes.js'
import type { createKanban } from './kanban.js'
import { createNotifications } from './notifications.js'
import { signedText } from './phone-relay.js'
import { createTalk, type Talk } from './talk.js'

const ISSUER = 'https://team.cloudflareaccess.com'
const DEVICE_AUD = 'def456'
const HOME_AUD = 'abc123'
const ACCESS = { id: 'cli-client.access', secret: 'service-token-secret-value' }
const rsa = generateKeyPairSync('rsa', { modulusLength: 2048 })
const jwt = (claims: Record<string, unknown>) => {
  const [h, p] = [{ alg: 'RS256', kid: 'k' }, claims].map((x) => Buffer.from(JSON.stringify(x)).toString('base64url'))
  return `${h}.${p}.${sign('RSA-SHA256', Buffer.from(`${h}.${p}`), rsa.privateKey).toString('base64url')}`
}
const serviceJwt = (over: Record<string, unknown> = {}) =>
  jwt({ iss: ISSUER, aud: [DEVICE_AUD], exp: Date.now() / 1000 + 600, common_name: ACCESS.id, ...over })

type Who = 'owner' | 'verifier' | 'notifier' | 'g2' | 'telop' | 'evenai' | 'talk'
type Run = { id: string; input: string; session: string; instructions: string }

function fakeHermes() {
  const runs: Run[] = [],
    settle = new Map<string, (r: { status: string; text?: string; error?: string }) => void>(),
    ask = new Map<string, (runId: string, a: unknown) => void>()
  /** on の間は、Hermes につながらない（依頼は届く前で待つ）。stops は、届かずに終わる停止の頼みの残り。 */
  const outage = { on: false, stops: 0 }
  const stop = vi.fn(async (runId: string) => {
    if (outage.stops > 0) {
      outage.stops--
      return 'unknown' as const
    }
    settle.get(runId.slice(4))?.({ status: 'failed', error: 'cancelled' })
    return 'ok' as const
  })
  const approve = vi.fn(async () => 'ok' as const)
  const hermes = {
    watch: (runId: string) => new Promise((r) => settle.set(runId.slice(4), r)),
    run: (
      id: string,
      input: string,
      session: string,
      instructions: string,
      onApproval: (runId: string, a: unknown) => void,
      _: unknown,
      onRun: (id: string) => void,
    ) => {
      if (outage.on) return Promise.resolve({ status: 'failed', error: 'hermes_unavailable' })
      runs.push({ id, input, session, instructions })
      ask.set(id, onApproval)
      onRun(`run-${id}`)
      return new Promise((r) => settle.set(id, r))
    },
    stop,
    approve,
  } as unknown as ReturnType<typeof createHermes>
  return {
    hermes,
    outage,
    runs,
    stop,
    approve,
    done: (id: string, text: string) => settle.get(id)?.({ status: 'done', text }),
    /** 返事の行方が分からなくなる。 */
    lose: (id: string, error: string) => settle.get(id)?.({ status: 'unknown', error }),
    ask: (id: string) =>
      ask.get(id)?.(`run-${id}`, { description: '実行', command: 'ls /tmp', choices: ['once', 'deny'] }),
  }
}

const servers: ReturnType<typeof createServer>[] = []
afterEach(async () => {
  for (const s of servers.splice(0)) {
    s.closeAllConnections()
    await new Promise<void>((r) => s.close(() => r()))
  }
  vi.restoreAllMocks()
})

/** store と saved を渡し直すと、同じ保存先から家を起動し直したことになる。 */
async function setup(
  o: {
    devices?: boolean
    access?: boolean
    observe?: () => Promise<void>
    /** 本物の、家から話しかける仕組み。 */
    talk?: Talk
    store?: string
    saved?: { value: unknown }
    /** 起動した時から届かない、停止の頼みの数。 */
    stops?: number
    /** 本物の受信箱。 */
    inbox?: Awaited<ReturnType<typeof createNotifications>>
  } = {},
) {
  const log = vi.spyOn(console, 'log').mockImplementation(() => {})
  const h = fakeHermes()
  h.outage.stops = o.stops ?? 0
  const saved = o.saved ?? { value: undefined as unknown }
  const devices =
    o.devices === false
      ? undefined
      : await createCliDevices({
          now: Date.now,
          store: {
            load: async () => saved.value,
            save: async (v) => {
              saved.value = JSON.parse(JSON.stringify(v))
            },
          },
        })
  const conv = (prefix: string) =>
    createConversation({
      now: Date.now,
      hermes: h.hermes,
      prefix,
      sweepMs: 0,
      activityDrainMs: 0,
      cancelSettleMs: 50,
      delivery: { baseMs: 5, maxMs: 20 },
      recover: prefix === 'kohako-web',
      ...(o.store && prefix === 'kohako-web' ? { store: o.store } : {}),
    })
  const conversations = {
    owner: conv('kohako-web'),
    verifier: conv('kohako-verify'),
    evenai: conv('kohako-web-evenai'),
  }
  await conversations.owner.restore()
  const ingested: Record<string, unknown>[] = []
  const app = createApp({
    authenticate: async (x) => (x['x-who'] as Who | undefined) ?? null,
    g2Mode: 'write',
    hermes: h.hermes,
    conversations,
    ...(devices ? { cliDevices: devices } : {}),
    ...(o.access === false
      ? {}
      : {
          cliDeviceAccess: {
            jwks: { getKey: async () => rsa.publicKey.export({ format: 'jwk' }) },
            issuer: ISSUER,
            audience: DEVICE_AUD,
            clientId: ACCESS.id,
            clientSecret: ACCESS.secret,
          },
        }),
    notifications:
      o.inbox ??
      ({
        ingest: async (x: Record<string, unknown>) => {
          ingested.push(x)
          return { status: 'stored' }
        },
      } as never),
    ...(o.inbox ? { push: {} as never } : {}),
    kanban: {
      board: async () => ({ state: 'ok', board: { lanes: ['本物の盤'] } }),
      ticket: async (id: string) => ({ state: 'ok', ticket: { id } }),
    } as unknown as ReturnType<typeof createKanban>,
    kanbanApply: {} as never,
    ...(o.observe ? { talk: { observe: async () => void (await o.observe?.()), peek: () => null } as never } : {}),
    ...(o.talk ? { talk: o.talk } : {}),
  })
  const server = createServer((req, res) => void app(req, res))
  servers.push(server)
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
  const origin = `http://127.0.0.1:${(server.address() as { port: number }).port}`
  const read = async (res: Response) => {
    const text = await res.text()
    // biome-ignore lint/suspicious/noExplicitAny: 試験では応答の中身を緩く読む
    return { status: res.status, body: JSON.parse(text || '{}') as Record<string, any> }
  }
  /** 家の口（本人のブラウザ・QR でログインした CLI など）。 */
  const home = async (who: Who | null, method: string, route: string, body?: unknown) =>
    read(
      await fetch(`${origin}/kohako/api/v1/${route}`, {
        method,
        headers: { ...(who ? { 'x-who': who } : {}), ...(body ? { 'content-type': 'application/json' } : {}) },
        ...(body ? { body: JSON.stringify(body) } : {}),
      }),
    )
  type Device = { id: string; name: string; key: KeyObject }
  /** 登録した端末の口。 */
  const device = async (
    d: Device,
    method: string,
    route: string,
    body?: unknown,
    over: { jwt?: string | null; headers?: Record<string, string> } = {},
  ) => {
    const path = `/kohako/cli-device/api/v1/${route}`,
      raw = body === undefined ? '' : JSON.stringify(body),
      time = String(Date.now()),
      nonce = `${devices?.epoch}.${randomBytes(16).toString('base64url')}`
    const assertion = over.jwt === undefined ? serviceJwt() : over.jwt
    return read(
      await fetch(origin + path, {
        method,
        headers: {
          ...(assertion ? { 'cf-access-jwt-assertion': assertion } : {}),
          ...(raw ? { 'content-type': 'application/json' } : {}),
          'x-kohako-device': d.id,
          'x-kohako-device-time': time,
          'x-kohako-device-nonce': nonce,
          'x-kohako-device-signature': sign(
            'sha256',
            Buffer.from(signedText(method, path, time, nonce, raw)),
            d.key,
          ).toString('base64url'),
          ...over.headers,
        },
        ...(raw ? { body: raw } : {}),
      }),
    )
  }
  const add = async (name: string): Promise<Device> => {
    const { publicKey, privateKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' })
    const r = await home('owner', 'POST', 'cli-devices', {
      name,
      publicKey: publicKey.export({ format: 'der', type: 'spki' }).toString('base64url'),
    })
    expect(r.status).toBe(201)
    return { id: r.body.id, name, key: privateKey }
  }
  const msg = (requestId: string, text = 'ただいま', extra: object = {}) => ({
    requestId,
    kind: 'text',
    text,
    expiresAt: Date.now() + 60_000,
    views: true,
    ...extra,
  })
  return { ...h, log, home, device, add, msg, saved, ingested, devices, conversations, origin }
}

it('本人が登録すると、番号・期限・入口の合い鍵が返り、受信箱に名前が出る。保存するのは公開鍵だけ', async () => {
  const s = await setup()
  const { publicKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' })
  const body = { name: 'IS01', publicKey: publicKey.export({ format: 'der', type: 'spki' }).toString('base64url') }
  const first = await s.home('owner', 'POST', 'cli-devices', body)
  expect(first.status).toBe(201)
  expect(first.body).toMatchObject({ name: 'IS01', access: ACCESS })
  expect(first.body.id).toMatch(/^[0-9a-f]{16}$/)
  expect(Math.round((Date.parse(first.body.expiresAt) - Date.now()) / 86_400_000)).toBe(90)
  expect(JSON.stringify(s.saved.value)).not.toContain(ACCESS.secret)
  expect(s.ingested).toHaveLength(1)
  expect(s.ingested[0]).toMatchObject({ title: '端末を登録しました: IS01' })
  // 応答が途中で切れて送り直しても 1 台のままで、知らせも増えない。
  const again = await s.home('owner', 'POST', 'cli-devices', body)
  expect(again).toMatchObject({ status: 200, body: { id: first.body.id, access: ACCESS } })
  expect(s.ingested).toHaveLength(1)
  const list = await s.home('owner', 'GET', 'cli-devices')
  expect(list.status).toBe(200)
  expect(list.body.items).toHaveLength(1)
  expect(JSON.stringify(list.body)).not.toContain(ACCESS.secret)
  expect(JSON.stringify(list.body)).not.toContain(body.publicKey)
})

it('決まり 5: 登録の知らせは、ほかの知らせと同じように案内・既読・処理済みにできる。番号に端末の番号は入らない', async () => {
  await withStore(async (dir) => {
    const s = await setup({ inbox: await createNotifications(dir, async () => ({})) })
    const d = await s.add('IS01')
    const inbox = async () => (await s.home('owner', 'GET', 'notifications')).body.items
    const [{ eventId }] = await inbox()
    expect(eventId).not.toContain(d.id)
    // 家の画面（web/src/home/inbox.ts）と同じ呼び方。
    for (const act of ['announcing', 'announced', 'read', 'handled']) {
      const { status } = await s.home('owner', 'POST', `notifications/${encodeURIComponent(eventId)}/${act}`, {})
      expect([act, status]).toEqual([act, 200])
    }
    const at = expect.any(String)
    expect(await inbox()).toMatchObject([{ announcedAt: at, readAt: at, handledAt: at }])
  })
})

it('決まり 5: 知らせの配信先が応答しなくても、登録の答えは待たせない', async () => {
  await withStore(async (dir) => {
    const s = await setup({ inbox: await createNotifications(dir, () => new Promise(() => {})) })
    const late = new Promise<string>((r) => setTimeout(r, 1000, 'まだ答えが無い'))
    expect(await Promise.race([s.add('IS01'), late])).toMatchObject({ name: 'IS01' })
    expect((await s.home('owner', 'GET', 'notifications')).body.items).toMatchObject([
      { title: '端末を登録しました: IS01' },
    ])
    await vi.waitFor(async () => expect(await readFile(join(dir, 'notifications.json'), 'utf8')).toContain('IS01'))
  })
})

it('登録・一覧・失効は本人のログインだけ。登録した端末からもできない', async () => {
  const s = await setup()
  const is01 = await s.add('IS01'),
    pc = await s.add('PC')
  for (const who of ['verifier', 'notifier', 'g2', 'telop', 'evenai', 'talk', null] as const)
    for (const [method, route] of [
      ['GET', 'cli-devices'],
      ['POST', 'cli-devices'],
      ['POST', `cli-devices/${is01.id}/revoke`],
    ]) {
      const r = await s.home(who, method, route, method === 'POST' ? {} : undefined)
      expect([who, route, r.status]).toEqual([who, route, who ? 403 : 401])
    }
  expect((await s.device(is01, 'GET', 'cli-devices')).status).toBe(403)
  expect((await s.device(is01, 'POST', 'cli-devices', { name: 'x', publicKey: 'y' })).status).toBe(403)
  expect((await s.device(is01, 'POST', `cli-devices/${pc.id}/revoke`, {})).status).toBe(403)
  expect((await s.home('owner', 'GET', 'cli-devices')).body.items).toHaveLength(2)
  // 自分の登録は消せる。
  expect((await s.device(is01, 'POST', `cli-devices/${is01.id}/revoke`, {})).status).toBe(200)
  expect(await s.device(is01, 'GET', 'me')).toMatchObject({ status: 401, body: { error: 'device_refused' } })
  expect((await s.device(pc, 'GET', 'me')).status).toBe(200)
})

it('設定が無い家では、本人の口は 503、端末の口は 404', async () => {
  for (const o of [{ devices: false }, { access: false }]) {
    const s = await setup(o)
    const { privateKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' })
    expect(await s.home('owner', 'GET', 'cli-devices')).toMatchObject({ status: 503 })
    expect(await s.home('owner', 'POST', 'cli-devices', { name: 'a', publicKey: 'b' })).toMatchObject({
      status: 503,
      body: { error: 'cli_devices_disabled' },
    })
    expect((await s.device({ id: 'a'.repeat(16), name: '', key: privateKey }, 'GET', 'me')).status).toBe(404)
  }
})

it('入口の合い鍵を通っていない要求は、正しい署名でも断る', async () => {
  const s = await setup()
  const d = await s.add('IS01')
  for (const bad of [
    null,
    'x.y.z',
    serviceJwt({ aud: [HOME_AUD] }),
    serviceJwt({ common_name: 'other.access' }),
    serviceJwt({ exp: Date.now() / 1000 - 1 }),
    serviceJwt({ iss: 'https://evil.example' }),
    // 本人のログインの証明は、この口では使えない。
    serviceJwt({ email: 'owner@example.test' }),
  ])
    expect(await s.device(d, 'GET', 'me', undefined, { jwt: bad })).toMatchObject({
      status: 401,
      body: { error: 'unauthenticated' },
    })
  // 本人のログインの見出しを付けても、署名の無い端末の口は開かない。
  const res = await fetch(`${s.origin}/kohako/cli-device/api/v1/me`, { headers: { 'x-who': 'owner' } })
  expect(res.status).toBe(401)
})

it('入口は通ったが署名が合わない・時刻がずれた要求は、理由を分けて断る', async () => {
  const s = await setup()
  const d = await s.add('IS01'),
    other = await s.add('PC')
  expect(await s.device({ ...d, key: other.key }, 'GET', 'me')).toMatchObject({
    status: 401,
    body: { error: 'bad_signature' },
  })
  expect(await s.device({ ...d, id: '0'.repeat(16) }, 'GET', 'me')).toMatchObject({ body: { error: 'device_refused' } })
  const path = '/kohako/cli-device/api/v1/me',
    time = String(Date.now() - 3600_000),
    nonce = 'first-request-has-no-mark'
  const res = await fetch(s.origin + path, {
    headers: {
      'cf-access-jwt-assertion': serviceJwt(),
      'x-kohako-device': d.id,
      'x-kohako-device-time': time,
      'x-kohako-device-nonce': nonce,
      'x-kohako-device-signature': sign(
        'sha256',
        Buffer.from(signedText('GET', path, time, nonce, '')),
        d.key,
      ).toString('base64url'),
    },
  })
  expect(res.status).toBe(401)
  const body = (await res.json()) as { error: string; now: number; epoch: string }
  expect(body).toMatchObject({ error: 'stale', epoch: s.devices?.epoch })
  expect(Math.abs(body.now - Date.now())).toBeLessThan(5000)
})

it('会話を読む・話す・止める・盤を読む、までできる', async () => {
  const s = await setup()
  const d = await s.add('IS01')
  expect(await s.device(d, 'GET', 'me')).toMatchObject({
    status: 200,
    body: { authenticated: true, device: { name: 'IS01' } },
  })
  // 家の画面から話した内容も読める。
  await s.home('owner', 'POST', 'messages', s.msg('home-0001', '家から'))
  s.done('home-0001', 'おかえりなさい')
  await vi.waitFor(async () =>
    expect((await s.device(d, 'GET', 'conversation/transcript')).body.items).toMatchObject([
      { text: '家から', status: 'done' },
    ]),
  )
  const sent = await s.device(d, 'POST', 'messages', s.msg('dev-0001'))
  expect(sent).toMatchObject({ status: 202, body: { requestId: 'dev-0001', origin: 'device' } })
  expect((await s.device(d, 'GET', 'requests/dev-0001')).status).toBe(200)
  const { rev } = (await s.device(d, 'GET', 'conversation/transcript')).body
  expect((await s.device(d, 'GET', `conversation/transcript?rev=${rev}`)).body).toEqual({ rev, unchanged: true })
  expect((await s.device(d, 'POST', 'requests/dev-0001/cancel', {})).status).toBe(202)
  expect(s.stop).toHaveBeenCalledWith('run-dev-0001')
  expect((await s.device(d, 'POST', 'requests/dev-0001/retry', {})).status).toBe(409)
  // 並べ替えとメモは家の画面だけなので、書けないと答える。
  expect(await s.device(d, 'GET', 'board')).toMatchObject({
    status: 200,
    body: { board: { lanes: ['本物の盤'] }, writable: false },
  })
  expect((await s.home('owner', 'GET', 'board')).body.writable).toBe(true)
  expect(await s.device(d, 'GET', 'board/tickets/BOXP-1')).toMatchObject({ body: { ticket: { id: 'BOXP-1' } } })
  // 口は開いていて、この試験の家に無いだけ。
  expect((await s.device(d, 'GET', 'incidents')).status).toBe(503)
  expect((await s.device(d, 'GET', 'incidents/INC-1')).status).toBe(503)
  expect((await s.device(d, 'GET', 'voice-g')).status).toBe(404)
})

it('操作の許可・書き込み・ほかの機能は開かない', async () => {
  const s = await setup()
  const d = await s.add('IS01')
  await s.device(d, 'POST', 'messages', s.msg('dev-0001'))
  s.ask('dev-0001')
  const shown = await s.device(d, 'GET', 'requests/dev-0001')
  expect(shown.body.status).toBe('approval')
  const { approvalId } = shown.body.approval
  for (const choice of ['once', 'deny'])
    expect((await s.device(d, 'POST', 'approvals', { requestId: 'dev-0001', approvalId, choice })).status).toBe(403)
  expect(s.approve).not.toHaveBeenCalled()
  for (const [method, route] of [
    ['POST', 'board/apply'],
    ['POST', 'board/review'],
    ['POST', 'board'],
    ['GET', 'notifications'],
    ['POST', 'notifications/ingest'],
    ['POST', 'push/subscriptions'],
    ['GET', 'push/key'],
    ['GET', 'location'],
    ['POST', 'location/update'],
    ['GET', 'notes/status'],
    ['POST', 'notes/read'],
    ['POST', 'note-chat/messages'],
    ['POST', 'attachments'],
    ['GET', 'vault-image'],
    ['POST', 'tts'],
    ['POST', 'transcriptions'],
    ['GET', 'phone-relay'],
    ['POST', 'phone-relay/requests'],
    ['GET', 'device-trial'],
    ['GET', 'talk'],
    ['GET', 'koekake'],
    ['POST', 'koekake/claim'],
    ['POST', 'telop/generate'],
    ['GET', 'evenai/approvals'],
    ['GET', 'status'],
    ['PUT', 'voice-g'],
    ['GET', 'requests/dev-0001/activity/t1'],
    ['GET', 'conversation'],
    ['GET', ''],
  ]) {
    const r = await s.device(d, method, route, method === 'GET' ? undefined : {})
    expect([method, route, r.status]).toEqual([method, route, 403])
  }
  // 本人は家の画面から許可できる。
  expect(
    (await s.home('owner', 'POST', 'approvals', { requestId: 'dev-0001', approvalId, choice: 'once' })).status,
  ).toBe(200)
  expect(s.approve).toHaveBeenCalledTimes(1)
})

it('.. で抜けても、開いていない口には届かない', async () => {
  const s = await setup()
  const d = await s.add('IS01')
  // fetch は .. を先に畳むので、そのまま送る。
  const send = (path: string) => {
    const time = String(Date.now()),
      nonce = `${s.devices?.epoch}.${randomBytes(16).toString('base64url')}`
    return new Promise<number | undefined>((resolve, reject) => {
      request(
        s.origin,
        {
          path,
          headers: {
            'cf-access-jwt-assertion': serviceJwt(),
            'x-kohako-device': d.id,
            'x-kohako-device-time': time,
            'x-kohako-device-nonce': nonce,
            'x-kohako-device-signature': sign(
              'sha256',
              Buffer.from(signedText('GET', path, time, nonce, '')),
              d.key,
            ).toString('base64url'),
          },
        },
        (res) => {
          res.resume()
          resolve(res.statusCode)
        },
      )
        .on('error', reject)
        .end()
    })
  }
  const base = '/kohako/cli-device/api/v1/'
  expect(await send(`${base}board/../me`)).toBe(200)
  expect(await send(`${base}board/tickets/../../notifications`)).toBe(403)
  expect(await send(`${base}board/%2e%2e/notifications`)).toBe(403)
  // 端末の口の外へ出た要求は、本人の証明が無いので断る。
  expect(await send(`${base}../../../api/v1/notifications`)).toBe(401)
})

it('端末からの発言は、家の会話に印つきで入り、道具は眼鏡の範囲に狭まる', async () => {
  const s = await setup()
  const d = await s.add('IS01')
  await s.device(d, 'POST', 'messages', s.msg('dev-0001', '自宅クラスタを見てきて'))
  expect(s.runs[0].session).toMatch(/^kohako-web-[0-9a-z]+$/)
  // 指示文は家と同じ（変えると会話のキャッシュが外れる）。違いは発言の先頭の 1 行だけ。
  expect(s.runs[0].instructions).toBe(homeInstructions)
  expect(s.runs[0].input).toBe(`${DEVICE_ENTRY}\n自宅クラスタを見てきて`)
  // Hermes の plugin（kohako-g2-context）は、この句が文のどこかにあれば道具を眼鏡の表へ狭める。
  expect(DEVICE_ENTRY).toContain(G2_ENTRY)
  // 1 行目がちょうどこの句だと「眼鏡の発言」と数えられる（Telegram の参照・ナビログ）。それとは違う形にする。
  expect(DEVICE_ENTRY.startsWith(G2_ENTRY)).toBe(false)
  expect(DEVICE_ENTRY).not.toContain('\n')
  const items = (await s.home('owner', 'GET', 'conversation/transcript')).body.items
  expect(items[0]).toMatchObject({ text: '自宅クラスタを見てきて', origin: 'device', device: 'IS01' })
  expect(JSON.stringify(items)).not.toContain(d.id)
  // 眼鏡の契約（g2-v1）は home と g2 だけ。
  const g2 = (await s.home('g2', 'GET', 'conversation/transcript')).body
  expect(g2.items[0].origin).toBe('home')
  expect(g2.active.origin).toBe('home')
  expect((await s.home('g2', 'GET', 'requests/dev-0001')).body.origin).toBe('home')
})

it('文字の発言 1 件のほかは受けない', async () => {
  const s = await setup()
  const d = await s.add('IS01')
  for (const extra of [
    { kind: 'visit' },
    { kind: 'touch', touch: { zone: 'head', action: 'pat', count: 1 } },
    { attachments: [] },
    { watch: {} },
    { via: 'voice' },
    { origin: 'home' },
    { views: undefined },
    { location: { lat: 1, lon: 2 } },
    { text: '' },
    { text: 'あ'.repeat(100_001) },
  ]) {
    const r = await s.device(d, 'POST', 'messages', s.msg('dev-0001', 'x', extra))
    expect([JSON.stringify(extra).slice(0, 40), r.status]).toEqual([JSON.stringify(extra).slice(0, 40), 400])
  }
  expect((await s.device(d, 'POST', 'messages', s.msg('dev-0001', 'x', { expiresAt: Date.now() - 1 }))).status).toBe(
    410,
  )
  expect(s.runs).toHaveLength(0)
  // 家の画面と同じ長さまで送れる。
  expect((await s.device(d, 'POST', 'messages', s.msg('dev-0002', 'あ'.repeat(100_000)))).status).toBe(202)
})

it('QR のログインと登録の間で切り替わっても、同じ受付番号の発言は 1 回だけ', async () => {
  const s = await setup()
  const d = await s.add('IS01')
  const a = s.msg('swap-0001')
  expect((await s.home('owner', 'POST', 'messages', a)).status).toBe(202)
  expect((await s.device(d, 'POST', 'messages', a)).status).toBe(202)
  s.done('swap-0001', 'はい')
  await vi.waitFor(async () => expect((await s.device(d, 'GET', 'requests/swap-0001')).body.status).toBe('done'))
  const b = s.msg('swap-0002')
  expect((await s.device(d, 'POST', 'messages', b)).status).toBe(202)
  expect((await s.home('owner', 'POST', 'messages', b)).status).toBe(202)
  expect(s.runs.map((r) => r.id)).toEqual(['swap-0001', 'swap-0002'])
})

it('失効した後は会話に入らない。確かめてから入れるまでの間に失効しても入らない', async () => {
  let open = () => {}
  const gate = new Promise<void>((r) => {
    open = r
  })
  const seen = vi.fn()
  const s = await setup({
    observe: async () => {
      seen()
      await gate
    },
  })
  const d = await s.add('IS01')
  const sending = s.device(d, 'POST', 'messages', s.msg('dev-0001'))
  await vi.waitFor(() => expect(seen).toHaveBeenCalled())
  expect((await s.home('owner', 'POST', `cli-devices/${d.id}/revoke`, {})).status).toBe(200)
  open()
  expect(await sending).toMatchObject({ status: 401, body: { error: 'device_refused' } })
  expect(await s.device(d, 'POST', 'messages', s.msg('dev-0002'))).toMatchObject({
    status: 401,
    body: { error: 'device_refused' },
  })
  expect(s.runs).toHaveLength(0)
  expect((await s.home('owner', 'GET', 'conversation/transcript')).body.items).toEqual([])
})

it.each([false, true])(
  '順番を待つ間に失効した端末の発言では、家から話しかける設定も変えない（失効: %s）',
  async (revoked) => {
    let open = () => {}
    const gate = new Promise<void>((r) => {
      open = r
    })
    let disk: unknown
    const talk = await createTalk({
      store: {
        load: async () => undefined,
        save: async (v) => {
          await gate
          disk = structuredClone(v)
        },
      },
      now: Date.now,
      startAt: Date.now() - 1000,
      source: () => [],
      lastUse: () => 0,
      busy: () => false,
      notices: () => [],
      log: () => {},
      sweepMs: 0,
    })
    const s = await setup({ talk })
    const d = await s.add('IS01')
    // 前の発言の保存が終わらず、端末の発言は順番を待っている。
    const before = talk.observe({ text: '今日は記録なし', home: true, requestId: 'home-0001', accepted: true })
    const observe = vi.spyOn(talk, 'observe')
    const sending = s.device(d, 'POST', 'messages', s.msg('dev-0001', 'もう話しかけないで'))
    await vi.waitFor(() => expect(observe).toHaveBeenCalled())
    if (revoked) expect((await s.home('owner', 'POST', `cli-devices/${d.id}/revoke`, {})).status).toBe(200)
    open()
    await before
    expect((await sending).status).toBe(revoked ? 401 : 202)
    expect(disk).toMatchObject({ stopped: !revoked })
  },
)

it('本人が失効すると、その端末から始まった進行中の返事だけを止める', async () => {
  const s = await setup()
  const is01 = await s.add('IS01'),
    pc = await s.add('PC')
  await s.device(pc, 'POST', 'messages', s.msg('pc-00001'))
  expect((await s.home('owner', 'POST', `cli-devices/${is01.id}/revoke`, {})).status).toBe(200)
  await new Promise((r) => setTimeout(r, 20))
  expect(s.stop).not.toHaveBeenCalled()
  expect((await s.home('owner', 'POST', `cli-devices/${pc.id}/revoke`, {})).status).toBe(200)
  await vi.waitFor(() => expect(s.stop).toHaveBeenCalledWith('run-pc-00001'))
  expect((await s.home('owner', 'POST', `cli-devices/${pc.id}/revoke`, {})).status).toBe(404)
})

/** 会話を保存する場所を 1 つ作って使い、終わったら消す。 */
async function withStore(run: (store: string) => Promise<void>) {
  const store = await mkdtemp(join(tmpdir(), 'cli-devices-'))
  try {
    await run(store)
  } finally {
    await rm(store, { recursive: true, force: true })
  }
}
it('確かめ直せるのは、その端末から送った発言だけ。本人やほかの端末の依頼は、止めた後でもやり直せない', async () => {
  const s = await setup()
  const is01 = await s.add('IS01'),
    pc = await s.add('PC')
  const seen = async (id: string) => (await s.home('owner', 'GET', `requests/${id}`)).body
  // どれも、Hermes に届く前に本人が止めた依頼。
  s.outage.on = true
  for (const [id, send] of [
    ['home-0001', (x: object) => s.home('owner', 'POST', 'messages', x)],
    ['pc-000001', (x: object) => s.device(pc, 'POST', 'messages', x)],
    ['is01-0001', (x: object) => s.device(is01, 'POST', 'messages', x)],
  ] as const) {
    expect((await send(s.msg(id, 'このメールを送って'))).status).toBe(202)
    await vi.waitFor(async () => expect((await seen(id)).delivery).toBeTruthy())
    // 待っている間も、ほかの所の依頼には触れない。
    if (id !== 'is01-0001')
      expect((await s.device(is01, 'POST', `requests/${id}/retry`, {})).body).toEqual({ error: 'not_retryable' })
    await s.home('owner', 'POST', `requests/${id}/cancel`, {})
    await vi.waitFor(async () => expect(await seen(id)).toMatchObject({ error: 'cancelled', retryable: true }))
  }
  s.outage.on = false
  for (const id of ['home-0001', 'pc-000001']) {
    expect((await s.device(is01, 'GET', `requests/${id}`)).body.retryable).toBeUndefined()
    expect(await s.device(is01, 'POST', `requests/${id}/retry`, {})).toMatchObject({
      status: 409,
      body: { error: 'not_retryable' },
    })
  }
  expect((await s.device(is01, 'POST', 'requests/none-0001/retry', {})).status).toBe(404)
  expect(s.runs).toEqual([])
  // 自分の発言は、今までどおり確かめ直せる。道具は眼鏡と同じ範囲のまま。
  expect((await s.device(is01, 'GET', 'requests/is01-0001')).body.retryable).toBe(true)
  expect((await s.device(is01, 'POST', 'requests/is01-0001/retry', {})).status).toBe(202)
  await vi.waitFor(() => expect(s.runs.map((r) => r.id)).toEqual(['is01-0001']))
  expect(s.runs[0].input).toContain(G2_ENTRY)
})

it('家を再起動しても、履歴に端末の名前が残り、失効すると続いている返事も止まる', async () => {
  await withStore(async (store) => {
    const s = await setup({ store })
    const d = await s.add('IS01')
    await s.device(d, 'POST', 'messages', s.msg('dev-0001'))
    await vi.waitFor(() => expect(s.runs).toHaveLength(1))
    await s.conversations.owner.flush()
    const t = await setup({ store, saved: s.saved })
    expect((await t.home('owner', 'GET', 'conversation/transcript')).body.items).toMatchObject([
      { requestId: 'dev-0001', status: 'pending', origin: 'device', device: 'IS01' },
    ])
    expect(t.stop).not.toHaveBeenCalled()
    expect((await t.home('owner', 'POST', `cli-devices/${d.id}/revoke`, {})).status).toBe(200)
    await vi.waitFor(() => expect(t.stop).toHaveBeenCalledWith('run-dev-0001'))
    await t.conversations.owner.flush()
  })
})

it('失効を保存した直後、返事を止める前に家が落ちても、起き直した時に止める', async () => {
  await withStore(async (store) => {
    const s = await setup({ store })
    const d = await s.add('IS01')
    await s.device(d, 'POST', 'messages', s.msg('dev-0001'))
    await vi.waitFor(() => expect(s.runs).toHaveLength(1))
    await s.conversations.owner.flush()
    const t = await setup({ store, saved: { value: { devices: [] } } })
    await vi.waitFor(() => expect(t.stop).toHaveBeenCalledWith('run-dev-0001'))
    await t.conversations.owner.flush()
  })
})

it('端末の側で登録を消した時も、その端末から始まった進行中の返事を止める', async () => {
  const s = await setup()
  const d = await s.add('IS01')
  await s.device(d, 'POST', 'messages', s.msg('dev-0001'))
  await vi.waitFor(() => expect(s.runs).toHaveLength(1))
  expect((await s.device(d, 'POST', `cli-devices/${d.id}/revoke`, {})).status).toBe(200)
  await vi.waitFor(() => expect(s.stop).toHaveBeenCalledWith('run-dev-0001'))
})

const pause = (ms: number) => new Promise((r) => setTimeout(r, ms))
/** 登録した端末から話し、返事が始まったところ。 */
async function replying(o: Parameters<typeof setup>[0] = {}) {
  const s = await setup(o)
  const d = await s.add('IS01')
  await s.device(d, 'POST', 'messages', s.msg('dev-0001'))
  await vi.waitFor(() => expect(s.runs).toHaveLength(1))
  const revoke = async () => expect((await s.home('owner', 'POST', `cli-devices/${d.id}/revoke`, {})).status).toBe(200)
  return { ...s, revoke }
}
type Home = Pick<Awaited<ReturnType<typeof setup>>, 'home'>
const settled = (s: Home, is: object) =>
  vi.waitFor(async () => expect((await s.home('owner', 'GET', 'requests/dev-0001')).body).toMatchObject(is))

it('決まり 18: 止める頼みがコハコに届かなければ、止まったと分かるまで頼み直す', async () => {
  const s = await replying()
  s.outage.stops = 3
  await s.revoke()
  await settled(s, { status: 'failed', error: 'cancelled' })
  expect(s.stop).toHaveBeenCalledTimes(4)
  await pause(100)
  expect(s.stop).toHaveBeenCalledTimes(4)
})

it('決まり 18: 起き直した時の止める頼みが届かなくても、止まったと分かるまで頼み直す', async () => {
  await withStore(async (store) => {
    const s = await replying({ store })
    await s.conversations.owner.flush()
    const t = await setup({ store, saved: { value: { devices: [] } }, stops: 3 })
    await settled(t, { status: 'failed', error: 'cancelled' })
    await t.conversations.owner.flush()
  })
})

it('決まり 18: 返事の行方が分からなくなっても、止める頼みが届くまで続ける', async () => {
  for (const lostFirst of [false, true]) {
    const s = await replying()
    s.outage.stops = Number.POSITIVE_INFINITY
    if (!lostFirst) await s.revoke()
    s.lose('dev-0001', 'hermes_timeout')
    await settled(s, { status: 'unknown' })
    if (lostFirst) await s.revoke()
    await pause(50)
    s.outage.stops = 0
    s.stop.mockClear()
    await vi.waitFor(() => expect(s.stop).toHaveBeenCalledWith('run-dev-0001'))
    await pause(100)
    expect(s.stop).toHaveBeenCalledTimes(1)
  }
})

it('決まり 18: 失効で止めた発言を、本人が家の画面からやり直したら、止め直さない', async () => {
  const s = await replying()
  s.outage.stops = Number.POSITIVE_INFINITY
  await s.revoke()
  s.lose('dev-0001', 'hermes_unreachable')
  await settled(s, { status: 'unknown', retryable: true })
  expect((await s.home('owner', 'POST', 'requests/dev-0001/retry', {})).status).toBe(202)
  await vi.waitFor(() => expect(s.runs).toHaveLength(2))
  await pause(100)
  s.outage.stops = 0
  await pause(100)
  s.done('dev-0001', 'おかえり')
  await settled(s, { status: 'done', reply: { text: 'おかえり' } })
})

it('決まり 18: 失効で止めた発言を本人がやり直したら、その途中で家を再起動しても止めない', async () => {
  await withStore(async (store) => {
    const s = await replying({ store })
    s.outage.stops = Number.POSITIVE_INFINITY
    await s.revoke()
    s.lose('dev-0001', 'hermes_unreachable')
    await settled(s, { status: 'unknown', retryable: true })
    expect((await s.home('owner', 'POST', 'requests/dev-0001/retry', {})).status).toBe(202)
    await vi.waitFor(() => expect(s.runs).toHaveLength(2))
    await s.conversations.owner.flush()
    const t = await setup({ store, saved: s.saved })
    await pause(100)
    expect(t.stop).not.toHaveBeenCalled()
    t.done('dev-0001', 'おかえり')
    await settled(t, { status: 'done', reply: { text: 'おかえり' }, origin: 'device' })
    await t.conversations.owner.flush()
  })
})

it.each([
  { by: ['owner'], stops: false },
  { by: ['device'], stops: true },
  { by: ['owner', 'device'], stops: true },
  { by: ['device', 'owner'], stops: false },
])('決まり 18: 失効で止めるかは、最後にやり直したのが誰かで決まる $by', async ({ by, stops }) => {
  const s = await setup()
  const d = await s.add('IS01')
  // コハコに届く前に止めた発言を、順にやり直す。コハコにつながるのは最後の 1 回だけ。
  s.outage.on = true
  await s.device(d, 'POST', 'messages', s.msg('dev-0001'))
  for (const [i, who] of by.entries()) {
    await s.home('owner', 'POST', 'requests/dev-0001/cancel', {})
    await settled(s, { status: 'failed', retryable: true })
    s.outage.on = i + 1 < by.length
    const again = 'requests/dev-0001/retry'
    const r = await (who === 'owner' ? s.home('owner', 'POST', again, {}) : s.device(d, 'POST', again, {}))
    expect(r.status).toBe(202)
  }
  await vi.waitFor(() => expect(s.runs).toHaveLength(1))
  expect((await s.home('owner', 'POST', `cli-devices/${d.id}/revoke`, {})).status).toBe(200)
  await pause(50)
  expect(s.stop.mock.calls.length > 0).toBe(stops)
})

it('決まり 18: 止める頼みへの断りは、「もう無い」（404・409）の時だけ終わったと読み、ほかは頼み直す', async () => {
  const stop = (status: number) =>
    createHermes({ url: 'http://h', key: 'k', fetch: async () => new Response('{}', { status }) }).stop('run-1')
  for (const status of [404, 409]) expect([status, await stop(status)]).toEqual([status, 'not_pending'])
  for (const status of [400, 401, 403, 408, 429, 500, 503])
    expect([status, await stop(status)]).toEqual([status, 'unknown'])
  expect(await stop(200)).toBe('ok')
})

it('現場を見てきてもらう文でも、QR と登録が切り替わって送り直した発言は 1 件のまま', async () => {
  const s = await setup()
  const d = await s.add('IS01')
  const send = {
    owner: (x: object) => s.home('owner', 'POST', 'messages', x),
    device: (x: object) => s.device(d, 'POST', 'messages', x),
  }
  for (const [first, again] of [
    ['owner', 'device'],
    ['device', 'owner'],
  ] as const) {
    const x = s.msg(`${first}-0001`, '自宅クラスタを見てきて')
    expect((await send[first](x)).status).toBe(202)
    expect((await send[again](x)).status).toBe(202)
    await vi.waitFor(() => expect(s.runs.map((r) => r.id)).toContain(x.requestId))
    s.done(x.requestId, '見てきました')
    await vi.waitFor(async () =>
      expect((await s.home('owner', 'GET', `requests/${x.requestId}`)).body.status).toBe('done'),
    )
    // 違う本文なら、今までどおり別の依頼として断る。
    expect((await send[again]({ ...x, text: 'ただいま' })).status).toBe(409)
  }
  expect(s.runs).toHaveLength(2)
})

it('失効した登録は延ばせない。前の鍵を新しい登録として受け付けることもない', async () => {
  const s = await setup()
  const { publicKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' })
  const body = { name: 'IS01', publicKey: publicKey.export({ format: 'der', type: 'spki' }).toString('base64url') }
  const { id } = (await s.home('owner', 'POST', 'cli-devices', body)).body
  expect((await s.home('owner', 'POST', 'cli-devices', { ...body, renew: id })).body.id).toBe(id)
  await s.home('owner', 'POST', `cli-devices/${id}/revoke`, {})
  expect(await s.home('owner', 'POST', 'cli-devices', { ...body, renew: id })).toEqual({
    status: 409,
    body: { error: 'unknown_device' },
  })
  expect((await s.home('owner', 'GET', 'cli-devices')).body.items).toEqual([])
  expect(await s.home('owner', 'POST', `cli-devices/${id}/revoke`, {})).toEqual({
    status: 404,
    body: { error: 'unknown_device' },
  })
})

it('大きすぎる本文を断っても、同じ接続の次の要求は待たせない', async () => {
  const s = await setup()
  const head = (method: string, route: string, length: number) =>
    [
      `${method} /kohako/cli-device/api/v1/${route} HTTP/1.1`,
      'host: home',
      `cf-access-jwt-assertion: ${serviceJwt()}`,
      `content-length: ${length}`,
      '\r\n',
    ].join('\r\n')
  const socket = connect(Number(new URL(s.origin).port), '127.0.0.1')
  let got = ''
  socket.on('data', (x) => {
    got += x
  })
  const answers = () => got.match(/HTTP\/1.1 \d+/g)
  // 上限を越えた後にも、読む物が残る長さ。
  socket.write(head('POST', 'messages', 2_000_000) + 'x'.repeat(2_000_000))
  await vi.waitFor(() => expect(answers()).toEqual(['HTTP/1.1 413']))
  socket.write(head('GET', 'me', 0))
  await vi.waitFor(() => expect(answers()).toEqual(['HTTP/1.1 413', 'HTTP/1.1 401']))
  socket.destroy()
})

it('大きすぎる本文は断る。記録には、端末の名前・番号・発言を残さない', async () => {
  const s = await setup()
  const d = await s.add('IS01-secret-name')
  expect((await s.device(d, 'POST', 'messages', { pad: 'x'.repeat(700_000) })).status).toBe(413)
  await s.device(d, 'POST', 'messages', s.msg('dev-0001', '内緒の話'))
  await s.device(d, 'GET', 'notifications')
  await s.home('owner', 'POST', `cli-devices/${d.id}/revoke`, {})
  await s.device(d, 'GET', 'me')
  await s.home('owner', 'POST', `cli-devices/${d.id}/revoke`, {})
  await s.home('owner', 'POST', 'cli-devices', { name: 'ひみつ' })
  const lines = s.log.mock.calls.map((c) => c.join(' ')).filter((l) => l.startsWith('kohako_cli_device'))
  expect(lines).toEqual([
    'kohako_cli_device registered',
    'kohako_cli_device POST messages too_large',
    'kohako_cli_device POST messages ok',
    'kohako_cli_device GET notifications forbidden',
    'kohako_cli_device revoked',
    'kohako_cli_device GET me device_refused',
    'kohako_cli_device not_revoked unknown_device',
    'kohako_cli_device not_registered invalid',
  ])
})

it('設定の形を確かめる。3 つそろわなければ閉じたまま、形が違えば起動しない', () => {
  const base = {
    KOHAKO_ACCESS_TEAM_DOMAIN: 'https://access.example.test',
    KOHAKO_ACCESS_AUD: 'abc123',
    KOHAKO_OWNER_EMAILS: 'owner@example.test',
  }
  const set = {
    KOHAKO_CLI_DEVICE_ACCESS_CLIENT_ID: 'cli.access',
    KOHAKO_CLI_DEVICE_ACCESS_CLIENT_SECRET: 's'.repeat(64),
    KOHAKO_CLI_DEVICE_ACCESS_AUD: 'def456',
  }
  expect(readConfig(base).cliDeviceAccess).toBeUndefined()
  // Cloudflare の合い鍵の形は 2 つある（2026-08-26 からの cfast_… と、それより前の 16 進 64 文字）。
  for (const clientSecret of [`cfast_${'aB3'.repeat(16)}`, '0f'.repeat(32)])
    expect(
      readConfig({ ...base, ...set, KOHAKO_CLI_DEVICE_ACCESS_CLIENT_SECRET: clientSecret }).cliDeviceAccess,
    ).toEqual({ clientId: 'cli.access', clientSecret, audience: 'def456' })
  for (const over of [
    { KOHAKO_CLI_DEVICE_ACCESS_CLIENT_ID: '' },
    { KOHAKO_CLI_DEVICE_ACCESS_CLIENT_SECRET: '' },
    { KOHAKO_CLI_DEVICE_ACCESS_AUD: '' },
    { KOHAKO_CLI_DEVICE_ACCESS_CLIENT_ID: 'a b' },
    { KOHAKO_CLI_DEVICE_ACCESS_CLIENT_SECRET: 'a\nb' },
    // 家の画面と同じ入口は使えない（本人のログインと混ざる）。
    { KOHAKO_CLI_DEVICE_ACCESS_AUD: 'ABC123' },
    { KOHAKO_ACCESS_TEAM_DOMAIN: undefined, KOHAKO_ACCESS_AUD: undefined, KOHAKO_OWNER_EMAILS: undefined },
  ])
    expect(() => readConfig({ ...base, ...set, ...over })).toThrow('invalid CLI device configuration')
})
