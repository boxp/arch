import type { IncomingMessage } from 'node:http'
import { Readable } from 'node:stream'
import type { CliDevice, CliDevices } from './cli-devices.js'
import type { JwksProvider } from './jwks.js'
import { verifyAccessServiceJwt } from './jwt.js'
import { HOME_JSON_BYTES } from './message-limit.js'

/**
 * BOXP-1557: 「登録した端末」の HTTP の口（仕様 Projects/is01/kohako-cui-trusted-device.md）。
 * 端末の口は Access の専用の入口（service token）を通った要求だけが届く。家の BFF はその証明と端末の署名の両方を
 * 確かめ、下の一覧にある物だけを家の口（/kohako/api/v1/）と同じ処理へ渡す。
 */
export const CLI_DEVICE_PREFIX = '/kohako/cli-device/api/v1/'
export type CliDeviceAccess = {
  jwks: JwksProvider
  issuer: string
  audience: string
  clientId: string
  /** 登録した端末にだけ渡す（端末が入口を通るため）。 */
  clientSecret: string
}
type Json = (status: number, data: unknown) => void

const REQUEST = 'requests/[A-Za-z0-9-]{8,64}'
const GET = new RegExp(
  `^(?:me|conversation/transcript|${REQUEST}|board|board/tickets/BOXP-\\d{1,6}|incidents|incidents/INC-\\d{1,6}|voice-g)$`,
)
const POST = new RegExp(`^(?:messages|${REQUEST}/(?:cancel|retry)|cli-devices/[0-9a-f]{16}/revoke)$`)
/** 登録した端末に開ける口。ここに無い物は 403。 */
export const cliDeviceRoute = (method: string | undefined, route: string) =>
  method === 'GET' ? GET.test(route) : method === 'POST' && POST.test(route)

/** 発言は文字 1 件だけ。端末が付けられる欄はこれで全部。 */
export const CLI_DEVICE_MESSAGE_KEYS = ['requestId', 'kind', 'text', 'expiresAt', 'views']

/** 長すぎれば undefined。先に断ると、同じ接続の次の要求が読まれずに止まるので、残りも捨てながら読み切る。 */
async function readBody(req: IncomingMessage, max: number) {
  const chunks: Buffer[] = []
  let size = 0
  for await (const chunk of req) {
    const b = Buffer.from(chunk)
    size += b.length
    if (size <= max) chunks.push(b)
  }
  return size > max ? undefined : Buffer.concat(chunks)
}

/** 端末の要求を確かめる。通れば、家の口と同じ形に直した要求を返す。通らなければ応答まで済ませて undefined。 */
export async function enterCliDevice(
  req: IncomingMessage,
  devices: CliDevices | undefined,
  access: CliDeviceAccess | undefined,
  now: () => number,
  json: Json,
): Promise<{ device: CliDevice; req: IncomingMessage; route: string } | undefined> {
  if (!devices || !access) return void json(404, { error: 'not_found' })
  const assertion = req.headers['cf-access-jwt-assertion']
  if (typeof assertion !== 'string' || !(await verifyAccessServiceJwt(assertion, { ...access, now })))
    return void json(401, { error: 'unauthenticated' })
  const raw = req.url ?? '/',
    url = new URL(raw, 'http://localhost'),
    route = url.pathname.slice(CLI_DEVICE_PREFIX.length),
    method = req.method ?? ''
  // どの端末・どの依頼かは残さず、口の形と結果だけを記録する。
  const shape = route.replace(/^(requests|cli-devices|board\/tickets|incidents)\/[^/]+/, '$1/:id')
  const log = (result: string) =>
    console.log(
      `kohako_cli_device ${/^[A-Z]{3,7}$/.test(method) ? method : 'other'} ${/^[a-z0-9/:-]{1,60}$/.test(shape) ? shape : 'other'} ${result}`,
    )
  const body = await readBody(req, route === 'messages' ? HOME_JSON_BYTES : 4096)
  if (!body) {
    log('too_large')
    return void json(413, { error: 'too_large' })
  }
  const checked = devices.check({
    id: req.headers['x-kohako-device'],
    time: req.headers['x-kohako-device-time'],
    nonce: req.headers['x-kohako-device-nonce'],
    signature: req.headers['x-kohako-device-signature'],
    method,
    path: raw,
    body,
  })
  if (!checked.ok) {
    log(checked.error)
    const { ok: _, ...reason } = checked
    return void json(401, reason)
  }
  const allowed = cliDeviceRoute(method, route)
  log(allowed ? 'ok' : 'forbidden')
  if (!allowed) return void json(403, { error: 'forbidden' })
  // 本文は署名を確かめるために読み終えているので、読み直せる形で渡す。
  const inner = Object.assign(Readable.from(body.length ? [body] : []), {
    method,
    headers: req.headers,
    url: `/kohako/api/v1/${route}${url.search}`,
  }) as unknown as IncomingMessage
  return { device: checked.device, req: inner, route }
}

export const isCliDevicesRoute = (route: string) => route === 'cli-devices' || route.startsWith('cli-devices/')
const shown = ({ createdAt, usedAt, expiresAt, ...d }: CliDevice) => ({
  ...d,
  createdAt: new Date(createdAt).toISOString(),
  ...(usedAt === undefined ? {} : { usedAt: new Date(usedAt).toISOString() }),
  expiresAt: new Date(expiresAt).toISOString(),
})

/** 登録・一覧・失効。本人のログインだけ。登録した端末は自分を消すことだけできる。 */
export async function handleCliDevices(
  req: IncomingMessage,
  route: string,
  principal: string,
  opts: {
    devices: CliDevices | undefined
    access: CliDeviceAccess | undefined
    /** 登録した端末からの要求なら、その番号。 */
    self?: string
    /** 新しく登録された時に、受信箱へ知らせる。 */
    notify: (device: CliDevice) => Promise<unknown>
    /** 登録が消えた時に、その端末から始まった返事を止める。 */
    stop: (id: string) => void
  },
  json: Json,
) {
  const { devices, access, self } = opts
  const one = /^cli-devices\/([0-9a-f]{16})\/revoke$/.exec(route)
  if (principal === 'device' ? !one || one[1] !== self : principal !== 'owner') return json(403, { error: 'forbidden' })
  if (!devices || !access) return json(503, { error: 'cli_devices_disabled' })
  if (req.method === 'GET' && route === 'cli-devices') return json(200, { items: devices.list().map(shown) })
  if (req.method !== 'POST' || !(one || route === 'cli-devices')) return json(404, { error: 'not_found' })
  if (!/^application\/json(?:;|$)/i.test(req.headers['content-type'] ?? '')) return json(415, { error: 'content_type' })
  const body = await readBody(req, 4096)
  if (!body) return json(413, { error: 'too_large' })
  if (one) {
    const r = await devices.revoke(one[1])
    console.log(`kohako_cli_device ${'error' in r ? `not_revoked ${r.error}` : 'revoked'}`)
    if ('error' in r) return json(r.status, { error: r.error })
    opts.stop(one[1])
    return json(200, { status: 'ok' })
  }
  let x: unknown
  try {
    x = JSON.parse(body.toString())
  } catch {
    return json(400, { error: 'invalid' })
  }
  const r = await devices.register(x)
  console.log(
    `kohako_cli_device ${'error' in r ? `not_registered ${r.error}` : r.status === 201 ? 'registered' : 'renewed'}`,
  )
  if ('error' in r) return json(r.status, { error: r.error })
  if (r.status === 201) {
    // 知らせは待たない（Push の配信先が応答しなくても、登録の答えを遅らせない）。失敗しても、一覧には必ず出る。
    void opts.notify(r.device).catch(() => console.warn('kohako_cli_device notice_failed'))
  }
  return json(r.status, {
    ...shown(r.device),
    access: { id: access.clientId, secret: access.clientSecret },
  })
}
