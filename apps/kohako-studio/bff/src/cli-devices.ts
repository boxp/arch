import { type KeyObject, randomBytes, verify } from 'node:crypto'
import { NONCE_MS, readDeviceKey, SKEW_MS, signedText } from './phone-relay.js'
import { isRecord } from './untrusted.js'

/**
 * BOXP-1557: kohako CLI の「登録した端末」の登録簿（家の BFF 側）。
 * 仕様: Obsidian Projects/is01/kohako-cui-trusted-device.md。並びの性質は
 * tests/codex-workspace/tla-kohako-cui-model/KohakoCliDevice.tla と同じ順序で守る。
 * 持つのは公開鍵と名前・時刻だけ。署名の対象と鍵の形はスマホ中継（phone-relay.ts）と同じ。
 */
const DAY = 86_400_000
export const MAX_DEVICES = 5
/** 登録（延長）からの期限と、使わないと切れるまでの長さ。 */
export const TTL_MS = 90 * DAY
export const IDLE_MS = 30 * DAY
/** 続けて使う間に「最後に使った時刻」を保存し直す間隔。 */
const TOUCH_MS = 3600_000
const ID = /^[0-9a-f]{16}$/

type Device = {
  id: string
  name: string
  publicKey: string
  createdAt: number
  renewedAt: number
  usedAt?: number
}
/** revoking: 断り始めたが、失効をまだ保存できていない。 */
type Live = Device & { key: KeyObject; revoking?: true }
export type CliDevice = { id: string; name: string; createdAt: number; usedAt?: number; expiresAt: number }
type Fail = { status: 400 | 404 | 409 | 503; error: string }
const fail = (status: Fail['status'], error: string): Fail => ({ status, error })

/** 端末が付ける見出しと、署名の対象。 */
export type SignedRequest = {
  id: unknown
  time: unknown
  nonce: unknown
  signature: unknown
  method: string
  path: string
  body: Buffer
}
export type Checked =
  | { ok: true; device: CliDevice }
  | { ok: false; error: 'device_refused' | 'bad_signature' }
  /** 時刻のずれ・家の再起動・番号の使い回し。正しい端末は now と epoch に合わせて署名し直せる。 */
  | { ok: false; error: 'stale'; now: number; epoch: string }

/** 画面に出す期限。使わないと、これより早く切れる（until）。 */
const expires = (d: Device) => d.renewedAt + TTL_MS
const until = (d: Device) => Math.min(expires(d), Math.max(d.renewedAt, d.usedAt ?? 0) + IDLE_MS)
const view = (d: Device): CliDevice => ({
  id: d.id,
  name: d.name,
  createdAt: d.createdAt,
  ...(d.usedAt === undefined ? {} : { usedAt: d.usedAt }),
  expiresAt: expires(d),
})
const NAME_MAX = 32
/** 一覧と履歴に出す名前。改行や文字の向きを変える文字は断る。 */
const readName = (v: unknown) => {
  const name = typeof v === 'string' ? v.trim() : ''
  return name && [...name].length <= NAME_MAX && !/[\p{C}\p{Zl}\p{Zp}]/u.test(name) ? name : undefined
}
function readSaved(x: unknown): Live[] {
  const items = isRecord(x) && Array.isArray(x.devices) ? x.devices : []
  return items.flatMap((d: unknown) => {
    if (!isRecord(d) || typeof d.id !== 'string' || !ID.test(d.id)) return []
    const { id, createdAt, renewedAt, usedAt, publicKey } = d
    const name = readName(d.name),
      key = readDeviceKey(publicKey)
    if (!name || !key || typeof createdAt !== 'number' || typeof renewedAt !== 'number') return []
    const used = typeof usedAt === 'number' ? { usedAt } : {}
    return [{ id, name, publicKey: publicKey as string, createdAt, renewedAt, ...used, key }]
  })
}

export async function createCliDevices(opts: {
  store: { load: () => Promise<unknown>; save: (v: { devices: Device[] }) => Promise<void> }
  now: () => number
}) {
  const { store, now } = opts
  let devices = readSaved(await store.load())
  /** この起動の印。番号の先頭に付けさせ、再起動より前に署名した要求の送り直しを断る（番号の控えはメモリだけのため）。 */
  const epoch = randomBytes(8).toString('hex')
  const nonces = new Map<string, number>()
  /** dirty: まだ保存していない変更がある。failed: 前の保存に失敗した。 */
  let savedAt = now(),
    dirty = false,
    failed = false

  // 保存は 1 本の列。書く時点の登録簿を書くので、前の控えが後から失効を消すことは無い。
  let queue: Promise<unknown> = Promise.resolve()
  const mutate = <T>(fn: () => Promise<T>): Promise<T> => {
    const result = queue.then(fn)
    queue = result.catch(() => undefined)
    return result
  }
  const save = async (next = devices) => {
    dirty = failed = false
    savedAt = now()
    try {
      await store.save({
        devices: next.filter((d) => !d.revoking).map(({ key: _, revoking: __, ...d }) => ({ ...d })),
      })
      return true
    } catch {
      dirty = failed = true
      return false
    }
  }
  const prune = () => {
    const t = now()
    devices = devices.filter((d) => t < until(d))
  }
  const live = (id: unknown) => devices.find((d) => d.id === id && !d.revoking && now() < until(d))

  /** ほかの端末と重なる名前には (2) から番号を付ける。失効する時に取り違えないため。 */
  const uniqueName = (name: string, self?: Live) => {
    const taken = devices.filter((d) => d !== self).map((d) => d.name)
    let shown = name
    for (let n = 2; taken.includes(shown); n++) shown = `${[...name].slice(0, NAME_MAX - 4).join('')} (${n})`
    return shown
  }

  return {
    epoch,
    list: () => devices.filter((d) => now() < until(d)).map(view),
    /** 会話へ入れる直前にも見る（確かめてから入れるまでの間の失効を拾う）。 */
    active: (id: string) => !!live(id),
    /**
     * 新しい鍵なら 201、同じ鍵なら期限を延ばして 200。renew は延ばすつもりの登録の番号で、その登録が生きていなければ断る
     * （失効と重なっても、失効した鍵を新しい登録として生き返らせない。端末は鍵を作り直して登録する）。
     */
    register: (x: unknown): Promise<{ status: 200 | 201; device: CliDevice } | Fail> =>
      mutate(async () => {
        if (!isRecord(x) || Object.keys(x).some((k) => !['name', 'publicKey', 'renew'].includes(k)))
          return fail(400, 'invalid')
        const name = readName(x.name),
          key = readDeviceKey(x.publicKey)
        if (!name || !key || !(x.renew === undefined || (typeof x.renew === 'string' && ID.test(x.renew))))
          return fail(400, 'invalid')
        prune()
        const t = now()
        const same = devices.find((d) => d.publicKey === x.publicKey && !d.revoking)
        if (x.renew !== undefined && same?.id !== x.renew) return fail(409, 'unknown_device')
        if (same) {
          // 保存できるまでは、延びた期限で通さない。
          const renewed = { name: uniqueName(name, same), renewedAt: t }
          if (!(await save(devices.map((d) => (d === same ? { ...d, ...renewed } : d)))))
            return fail(503, 'persist_failed')
          return { status: 200, device: view(Object.assign(same, renewed)) }
        }
        if (devices.length >= MAX_DEVICES) return fail(409, 'too_many')
        const id = randomBytes(8).toString('hex')
        const added: Live = {
          id,
          name: uniqueName(name),
          publicKey: x.publicKey as string,
          createdAt: t,
          renewedAt: t,
          key,
        }
        if (!(await save([...devices, added]))) return fail(503, 'persist_failed')
        devices.push(added)
        return { status: 201, device: view(added) }
      }),
    /**
     * 先にメモリで断り、保存できてから成功と答える。保存できなければ一覧に残し、押し直せるようにする。
     * 期限が来ていても受ける（期限を延ばす保存の途中なら、断らずに「もう無い」と答えると、その後に生き返る）。
     */
    revoke: async (id: string): Promise<{ status: 200 } | Fail> => {
      const target = devices.find((d) => d.id === id)
      if (!target) return fail(404, 'unknown_device')
      target.revoking = true
      return mutate(async () => {
        if (!(await save())) return fail(503, 'persist_failed')
        devices = devices.filter((d) => d !== target)
        return { status: 200 }
      })
    },
    /** 端末の要求 1 つを確かめる。通った番号は 2 度使えない。 */
    check: (r: SignedRequest): Checked => {
      const d = live(r.id)
      if (!d) return { ok: false, error: 'device_refused' }
      const { time, nonce, signature } = r
      const wellFormed =
        typeof time === 'string' &&
        /^[0-9]{1,16}$/.test(time) &&
        typeof nonce === 'string' &&
        /^[A-Za-z0-9_.-]{16,80}$/.test(nonce) &&
        typeof signature === 'string' &&
        /^[A-Za-z0-9_-]{16,200}$/.test(signature)
      if (
        !wellFormed ||
        !verify(
          'sha256',
          Buffer.from(signedText(r.method, r.path, time, nonce, r.body)),
          d.key,
          Buffer.from(signature, 'base64url'),
        )
      )
        return { ok: false, error: 'bad_signature' }
      const t = now()
      for (const [n, at] of nonces) if (t - at >= NONCE_MS) nonces.delete(n)
      if (Math.abs(t - Number(time)) > SKEW_MS || !nonce.startsWith(`${epoch}.`) || nonces.has(nonce))
        return { ok: false, error: 'stale', now: t, epoch }
      nonces.set(nonce, t)
      // 久しぶりに使った時はすぐに保存する（次の通信が無いまま家が落ちても、使わずに切れたことにしない）。
      const due = failed || Math.max(t - savedAt, t - (d.usedAt ?? 0)) >= TOUCH_MS
      d.usedAt = t
      dirty = true
      if (due) void mutate(() => save())
      return { ok: true, device: view(d) }
    },
    /** 書きかけと、まだ保存していない「最後に使った時刻」を書き終える。 */
    flush: async () => {
      if (dirty) await mutate(() => save())
      await queue
    },
  }
}
export type CliDevices = Awaited<ReturnType<typeof createCliDevices>>
