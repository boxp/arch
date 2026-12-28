import type { IncomingMessage, ServerResponse } from 'node:http'
import type { JwksProvider } from './jwks.js'
import { bearerMatches, sessionOwner } from './attachment-read.js'
import { verifyAccessServiceJwt } from './jwt.js'
import type { createPhoneRelay } from './phone-relay.js'
import { isRecord } from './untrusted.js'

/**
 * BOXP-1304: スマホ中継の HTTP の口（仕様 Projects/kohako-android-relay/relay-spec.md「HTTP の口」）。
 * 本人・Even の口は家の通常の認証のあと、端末の口はその前に Access の service token と端末の鍵の署名で判定する。
 */
export type PhoneRelay = Awaited<ReturnType<typeof createPhoneRelay>>
export type PhoneRelayAccess = { jwks: JwksProvider; issuer: string; audience: string; clientId: string }
export const PHONE_RELAY_BASE = '/kohako/api/v1/phone-relay'
export const DEVICE_PREFIX = `${PHONE_RELAY_BASE}/device/`
const DEVICE_BODY_MAX = 4096
const OWNER_BODY_MAX = 1024
const ID = '[A-Za-z0-9-]{8,64}'

type Json = (status: number, data: unknown) => void

async function readBody(req: IncomingMessage, max: number): Promise<Buffer | 'too_large'> {
  const chunks: Buffer[] = []
  let size = 0
  for await (const chunk of req) {
    const b = Buffer.from(chunk)
    size += b.length
    if (size > max) return 'too_large'
    chunks.push(b)
  }
  return Buffer.concat(chunks)
}
const isJson = (req: IncomingMessage) => /^application\/json(?:;|$)/i.test(req.headers['content-type'] ?? '')
const parse = (b: Buffer): { ok: true; x: unknown } | { ok: false } => {
  try {
    return { ok: true, x: JSON.parse(b.toString()) }
  } catch {
    return { ok: false }
  }
}
const reply = (json: Json, r: { status: number; error?: string } & Record<string, unknown>) => {
  const { status, error, ...rest } = r
  json(status, error ? { error } : Object.keys(rest).length ? rest : { status: 'ok' })
}

/** 端末の口。client id が無い・依頼箱が無い時は開けない（404）。 */
export async function handleDevice(
  req: IncomingMessage,
  res: ServerResponse,
  path: string,
  relay: PhoneRelay | undefined,
  access: PhoneRelayAccess | undefined,
  now: () => number,
  json: Json,
) {
  const route = path.slice(DEVICE_PREFIX.length)
  const result = new RegExp(`^result/(${ID})$`).exec(route)
  if (!relay || !access?.clientId) return json(404, { error: 'not_found' })
  if (!(route === 'register' || route === 'claim' || route === 'report' || result))
    return json(404, { error: 'not_found' })
  if (req.method !== 'POST') return json(405, { error: 'method_not_allowed' })
  const assertion = req.headers['cf-access-jwt-assertion']
  if (typeof assertion !== 'string' || !(await verifyAccessServiceJwt(assertion, { ...access, now })))
    return json(401, { error: 'unauthenticated' })
  if (!isJson(req)) return json(415, { error: 'content_type' })
  const body = await readBody(req, DEVICE_BODY_MAX)
  if (body === 'too_large') return json(413, { error: 'too_large' })
  const h = {
    time: req.headers['x-kohako-relay-time'],
    nonce: req.headers['x-kohako-relay-nonce'],
    signature: req.headers['x-kohako-relay-signature'],
  }
  const raw = body.toString()
  if (route === 'register') {
    const r = await relay.register(h, 'POST', path, raw)
    return reply(json, r)
  }
  if (!relay.verifyDevice(h, 'POST', path, body)) return json(401, { error: 'unauthenticated' })
  const p = parse(body)
  if (!p.ok) return json(400, { error: 'invalid' })
  if (route === 'claim') {
    if (!isRecord(p.x) || Object.keys(p.x).length) return json(400, { error: 'invalid' })
    // 端末が切断したら待つのをやめる（渡さない）。
    const ac = new AbortController()
    const onClose = () => {
      if (!res.writableEnded) ac.abort()
    }
    res.on('close', onClose)
    try {
      const got = await relay.claim(undefined, ac.signal)
      if (ac.signal.aborted) return
      if (!got) {
        res.writeHead(204, { 'cache-control': 'no-store' })
        return res.end()
      }
      return json(200, got)
    } finally {
      res.off('close', onClose)
    }
  }
  if (route === 'report') return reply(json, await relay.reportDevice(p.x))
  return reply(json, await relay.result((result as RegExpExecArray)[1], p.x))
}

/** 本人・Even の口。Even は依頼を置くのと Even 起点の依頼を見るだけ。 */
export async function handleOwner(
  req: IncomingMessage,
  route: string,
  principal: string,
  relay: PhoneRelay | undefined,
  json: Json,
) {
  const method = req.method
  if (principal !== 'owner' && principal !== 'evenai') return json(403, { error: 'forbidden' })
  const one = new RegExp(`^phone-relay/requests/(${ID})$`).exec(route)
  const act = new RegExp(`^phone-relay/requests/(${ID})/(approve|cancel)$`).exec(route)
  const evenOk = (method === 'POST' && route === 'phone-relay/requests') || (method === 'GET' && one)
  if (principal === 'evenai' && !evenOk) return json(403, { error: 'forbidden' })
  if (!relay) return json(503, { error: 'phone_relay_disabled' })
  if (method === 'GET') {
    if (route === 'phone-relay') return json(200, await relay.view())
    if (!one) return json(404, { error: 'not_found' })
    const r = await relay.get(one[1])
    if (r.status !== 200 || (principal === 'evenai' && r.request.origin !== 'evenai'))
      return json(404, { error: 'not_found' })
    return json(200, r.request)
  }
  const posts = [
    'phone-relay/requests',
    'phone-relay/stop',
    'phone-relay/features',
    'phone-relay/pair',
    'phone-relay/unregister',
  ]
  if (method !== 'POST' || !(act || posts.includes(route))) return json(404, { error: 'not_found' })
  if (!isJson(req)) return json(415, { error: 'content_type' })
  const body = await readBody(req, OWNER_BODY_MAX)
  if (body === 'too_large') return json(413, { error: 'too_large' })
  const p = parse(body)
  if (!p.ok) return json(400, { error: 'invalid' })
  const x = p.x
  const empty = isRecord(x) && Object.keys(x).length === 0
  if (route === 'phone-relay/requests')
    return reply(json, await relay.create(principal === 'evenai' ? 'evenai' : 'home', x))
  if (route === 'phone-relay/stop') {
    if (!isRecord(x) || Object.keys(x).length !== 1 || typeof x.stopped !== 'boolean')
      return json(400, { error: 'invalid' })
    return reply(json, await relay.setStopped(x.stopped))
  }
  if (route === 'phone-relay/features') {
    if (!isRecord(x) || Object.keys(x).some((k) => k !== 'verb' && k !== 'on')) return json(400, { error: 'invalid' })
    return reply(json, await relay.setFeature(x.verb, x.on))
  }
  if (!empty) return json(400, { error: 'invalid' })
  if (route === 'phone-relay/pair') return reply(json, await relay.pair())
  if (route === 'phone-relay/unregister') return reply(json, await relay.unregister())
  const [, id, what] = act as RegExpExecArray
  return reply(json, what === 'approve' ? await relay.approve(id) : await relay.cancel(id))
}

export const HERMES_PATH = '/internal/v1/phone-relay'

/** Hermes の session id → 依頼の起点。本人の家の会話は kohako、本人の Even AI の会話は evenai、ほかは undefined。 */
function hermesOrigin(sessionId: unknown): 'kohako' | 'evenai' | undefined {
  if (sessionOwner(sessionId)?.principal === 'owner') return 'kohako'
  const even = typeof sessionId === 'string' ? /^kohako-web-evenai-([0-9a-z]+)$/.exec(sessionId) : null
  return even && sessionOwner(`kohako-web-${even[1]}`) ? 'evenai' : undefined
}

/**
 * コハコ（Hermes）の口。Hermes の API キーで認証し、本人の家の会話（kohako-web-<開始時刻>）と、
 * BOXP-1505 で本人の Even AI の会話（kohako-web-evenai-<開始時刻>、再生の操作 media だけ）から、
 * 依頼を置く・同じ起点の依頼を見る。許可・取消・停止・機能の切り替えはできない。
 */
export async function handleHermes(
  req: IncomingMessage,
  relay: PhoneRelay | undefined,
  key: string | undefined,
  json: Json,
) {
  if (!relay || !key) return json(404, { error: 'not_found' })
  if (req.method !== 'POST') return json(405, { error: 'method_not_allowed' })
  if (!bearerMatches(req.headers.authorization, key)) return json(401, { error: 'unauthenticated' })
  if (!isJson(req)) return json(415, { error: 'content_type' })
  const body = await readBody(req, OWNER_BODY_MAX)
  if (body === 'too_large') return json(413, { error: 'too_large' })
  const p = parse(body)
  if (!p.ok || !isRecord(p.x)) return json(400, { error: 'invalid' })
  const { sessionId, op, ...rest } = p.x
  const from = hermesOrigin(sessionId)
  if (!from) return json(403, { error: 'forbidden' })
  if (op === 'create') {
    if (Object.keys(rest).some((k) => k !== 'verb' && k !== 'args')) return json(400, { error: 'invalid' })
    if (from === 'evenai' && rest.verb !== 'media') return json(403, { error: 'forbidden' })
    return reply(json, await relay.create(from, rest))
  }
  if (op === 'get') {
    const id = rest.id
    if (Object.keys(rest).length !== 1 || typeof id !== 'string' || !new RegExp(`^${ID}$`).test(id))
      return json(400, { error: 'invalid' })
    const r = await relay.get(id)
    if (r.status !== 200 || r.request.origin !== from) return json(404, { error: 'not_found' })
    return json(200, r.request)
  }
  return json(400, { error: 'invalid' })
}
