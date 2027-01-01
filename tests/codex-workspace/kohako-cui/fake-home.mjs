// 「登録した端末」の試験で使う、家の BFF と入口（Cloudflare Access）の模擬。
// 決まりは仕様（vault Projects/is01/kohako-cui-trusted-device.md）から直接写す。CLI の実装は使わない。
import { createHash, createPublicKey, randomBytes, verify } from 'node:crypto'
import { createFakeAccess, ORIGIN } from './fake-access.mjs'
import { createFakeBff } from './fake-bff.mjs'

const DAY = 86_400_000
const json = (status, body) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } })

export function createFakeHome({ now }) {
  const access = createFakeAccess({ now }), bff = createFakeBff({ now })
  const seen = new Set()
  let epoch = randomBytes(8).toString('hex'), held = null
  const home = {
    access, bff,
    /** 番号 -> {name, publicKey, until} */
    devices: new Map(),
    /** 入口の合い鍵。替えると、前の合い鍵を持つ端末は入口で断られる。 */
    edge: { id: 'edge-1.access', secret: 'EDGE-SECRET-1' },
    enabled: true, down: false, alwaysStale: false, transcripts: true,
    /** false の間は、失効を保存できない（その端末は断り始めるが、登録は残る）。 */
    saves: true,
    /** 次に届くこの口の要求は、処理はするが応答が届かない。 */
    lose: null,
    /** 本人か端末かを確かめた後、処理の直前に呼ぶ。 */
    before: () => {},
    /** 家に届いた要求。by は 'owner' か端末の名前。 */
    log: [],
    restart() {
      epoch = randomBytes(8).toString('hex')
      seen.clear()
    },
    /** この口の答えを、処理は済ませたまま止めておく。返る関数を呼ぶと、止めていた分が届く。 */
    hold(route) {
      let release
      held = { route, gate: new Promise((r) => { release = r }) }
      return () => { held = null; release() }
    },
    async fetch(url, init) {
      const answer = await home.answer(url, init), mine = held
      if (mine && new URL(url).pathname.includes(`/api/v1/${mine.route}`)) await mine.gate
      return answer
    },
    async answer(url, init = {}) {
      const u = new URL(url), method = init.method ?? 'GET', headers = new Headers(init.headers), body = init.body ?? ''
      if (home.down) throw new TypeError('fetch failed')
      const device = u.pathname.startsWith('/kohako/cli-device/')
      // 読みのモデルは、入口の合い鍵だけで取れる静的なファイル。
      if (u.pathname.startsWith('/kohako/cli-device/chibi/') && headers.get('cf-access-client-secret') === home.edge.secret) return new Response('WORDS')
      if (u.origin !== ORIGIN || !(device || (u.pathname.startsWith('/kohako/api/v1/') && headers.has('cf-access-token')))) return access.fetch(url, init)
      let by = 'owner', route = u.pathname.slice('/kohako/api/v1/'.length)
      if (device) {
        if (!home.enabled) return json(404, { error: 'not_found' })
        if (headers.get('cf-access-client-id') !== home.edge.id || headers.get('cf-access-client-secret') !== home.edge.secret) return new Response('<html>Forbidden</html>', { status: 403 })
        const id = headers.get('x-kohako-device'), time = headers.get('x-kohako-device-time'), nonce = headers.get('x-kohako-device-nonce')
        const found = home.devices.get(id)
        if (!found || found.blocked || now() >= found.until) return json(401, { error: 'device_refused' })
        const text = [method, u.pathname + u.search, time, nonce, createHash('sha256').update(body).digest('hex')].join('\n')
        const key = createPublicKey({ key: Buffer.from(found.publicKey, 'base64url'), format: 'der', type: 'spki' })
        if (!verify('sha256', Buffer.from(text), key, Buffer.from(headers.get('x-kohako-device-signature') ?? '', 'base64url'))) return json(401, { error: 'bad_signature' })
        if (home.alwaysStale || Math.abs(now() - Number(time)) > 60_000 || !nonce.startsWith(`${epoch}.`) || seen.has(nonce)) return json(401, { error: 'stale', now: now(), epoch })
        seen.add(nonce)
        by = { ...found, id }
        route = u.pathname.slice('/kohako/cli-device/api/v1/'.length)
      } else if (!access.issued.some((t) => t === headers.get('cf-access-token') && JSON.parse(Buffer.from(t.split('.')[1], 'base64url')).exp * 1000 > now()))
        return access.fetch(url, init)
      home.log.push({ method, route, by: by.name ?? by, body })
      home.before(method, route)
      const answer = home.serve(method, route, by, body && JSON.parse(body))
      if (home.lose && route.startsWith(home.lose)) {
        home.lose = null
        throw new TypeError('fetch failed')
      }
      return answer
    },
    serve(method, route, by, data) {
      const one = /^cli-devices\/([0-9a-f]{16})\/revoke$/.exec(route)
      if (route.startsWith('cli-devices')) {
        if (by !== 'owner' && one?.[1] !== by.id) return json(403, { error: 'forbidden' })
        if (!home.enabled) return json(503, { error: 'cli_devices_disabled' })
        const view = ([id, d]) => ({ id, name: d.name, createdAt: new Date(now()).toISOString(), expiresAt: new Date(d.until).toISOString() })
        if (one && !home.saves && home.devices.has(one[1])) {
          home.devices.get(one[1]).blocked = true
          return json(503, { error: 'persist_failed' })
        }
        if (one) return home.devices.delete(one[1]) ? json(200, { status: 'ok' }) : json(404, { error: 'unknown_device' })
        if (method === 'GET') return json(200, { items: [...home.devices].map(view) })
        const known = [...home.devices].find(([, d]) => d.publicKey === data.publicKey)
        if (data.renew !== undefined && data.renew !== known?.[0]) return json(409, { error: 'unknown_device' })
        if (!known && home.devices.size >= 5) return json(409, { error: 'too_many' })
        const id = known?.[0] ?? randomBytes(8).toString('hex')
        const taken = [...home.devices].filter(([i]) => i !== id).map(([, d]) => d.name)
        let name = data.name
        for (let n = 2; taken.includes(name); n++) name = `${data.name} (${n})`
        home.devices.set(id, { name, publicKey: data.publicKey, until: now() + 90 * DAY })
        return json(known ? 200 : 201, { ...view([id, home.devices.get(id)]), access: { ...home.edge } })
      }
      if (route === 'me') return json(200, { authenticated: true, ...(by === 'owner' ? {} : { device: { name: by.name, expiresAt: new Date(by.until).toISOString() } }) })
      if (route.startsWith('conversation/transcript')) return json(200, bff.transcript().body)
      if (route === 'voice-g') return new Response('VOICE')
      if (route === 'board') return json(200, { board: { columns: [{ name: 'In Progress', count: 1, items: [{ type: 'ticket', id: 'BOXP-7', title: '盤のひみつ' }] }] } })
      if (route === 'messages') {
        const { status, body } = bff.receive(data)
        return json(status, body)
      }
      const { status, body } = bff.lookup(route.slice('requests/'.length))
      return json(status, body)
    },
  }
  return home
}
