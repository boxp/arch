import { createHash, createPublicKey, type KeyObject, randomInt, randomUUID, verify } from 'node:crypto'
import { isRecord } from './untrusted.js'

/**
 * BOXP-1304: コハコ用 Android 中継アプリの依頼箱（家の BFF 側）。
 * 仕様: Obsidian Projects/kohako-android-relay/relay-spec.md（spec_feature: kohako-android-relay）。
 * 状態の決まりは contract/phone-relay-model/（Lean）と照合する。
 * 動詞と引数は下の一覧だけ。任意の URL・パッケージ名・座標・コマンドは受け付けない。
 */
export const VERBS = ['status', 'media', 'search'] as const
export type Verb = (typeof VERBS)[number]
export const MEDIA_ACTIONS = ['play', 'pause', 'next', 'previous'] as const
export type MediaAction = (typeof MEDIA_ACTIONS)[number]
/** 依頼を置く起点。home=家の画面（本人）、evenai=Even AI、kohako=家の会話でコハコ（Hermes）が置いた。 */
export type Origin = 'home' | 'evenai' | 'kohako'
export const APPROVE_MS = 120_000
export const DELIVER_MS = 30_000
export const RESULT_MS = 10_000
export const PAIR_MS = 300_000
export const SKEW_MS = 60_000
export const NONCE_MS = 300_000
export const KEEP_MS = 300_000
export const POLL_MS = 25_000
export const HISTORY = 50
export const HOURLY: Readonly<Record<Verb, number>> = Object.freeze({ media: 30, status: 60, search: 10 })
const HOUR = 3600_000
const CODE_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789'

export type Open = 'awaiting' | 'pending' | 'running'
export type Ended = 'done' | 'refused' | 'unknown' | 'expired' | 'cancelled'
export type RelayState = Open | Ended
export type Args = Record<string, never> | { action: MediaAction } | { query: string }
export type Delivery = { id: string; verb: Verb; args: Args; expiresAt: string }
type Entry = {
  id: string
  verb: Verb
  origin: Origin
  state: RelayState
  createdAt: number
  endedAt?: number
  reason?: string
}
type Current = Entry & { state: Open; deadline: number; args: Args }
type Saved = {
  stopped: boolean
  features: Record<Verb, boolean>
  device?: { publicKey: string; registeredAt: number }
  history: Entry[]
  created: Record<Verb, number[]>
  /** 未完了の依頼の、引数を除いた控え（再起動の時に取消・結果不明として履歴に残すため）。 */
  open?: Omit<Current, 'args'>
}
type Fail = { status: 400 | 401 | 403 | 404 | 409 | 429; error: string }
const fail = (status: Fail['status'], error: string): Fail => ({ status, error })
/** TD-01: 最後の登録の試みの結果（仕様「登録の結果と見え方」）。 */
export type RegisterResult =
  'ok' | 'invalid' | 'pairing_none' | 'pairing_expired' | 'pairing_mismatch' | 'unauthenticated'

const isVerb = (v: unknown): v is Verb => typeof v === 'string' && (VERBS as readonly string[]).includes(v)
const STATES: readonly string[] = [
  'awaiting',
  'pending',
  'running',
  'done',
  'refused',
  'unknown',
  'expired',
  'cancelled',
]
const ORIGINS: readonly string[] = ['home', 'evenai', 'kohako']
const isEntry = (r: unknown): r is Entry =>
  isRecord(r) &&
  typeof r.id === 'string' &&
  isVerb(r.verb) &&
  ORIGINS.includes(r.origin as string) &&
  STATES.includes(r.state as string) &&
  typeof r.createdAt === 'number'

/** 引数を一覧と照らして、決まった形に作り直す。合わなければ undefined。 */
export function parseArgs(verb: Verb, args: unknown): Args | undefined {
  const a = args === undefined ? {} : args
  if (!isRecord(a)) return undefined
  const keys = Object.keys(a)
  if (verb === 'status') return keys.length === 0 ? {} : undefined
  if (verb === 'media')
    return keys.length === 1 && (MEDIA_ACTIONS as readonly unknown[]).includes(a.action)
      ? { action: a.action as MediaAction }
      : undefined
  const q = a.query
  return keys.length === 1 &&
    typeof q === 'string' &&
    q.trim().length > 0 &&
    [...q].length <= 100 &&
    // biome-ignore lint/suspicious/noControlCharactersInRegex: 改行・制御文字を断るための判定
    !/[\u0000-\u001f\u007f-\u009f\u2028\u2029]/.test(q)
    ? { query: q }
    : undefined
}

/** 端末の鍵（P-256 の公開鍵、SPKI DER の base64url）を読む。P-256 でなければ undefined。 */
export function readDeviceKey(spki: unknown): KeyObject | undefined {
  if (typeof spki !== 'string' || !/^[A-Za-z0-9_-]{40,400}$/.test(spki)) return undefined
  try {
    const key = createPublicKey({ key: Buffer.from(spki, 'base64url'), format: 'der', type: 'spki' })
    return key.asymmetricKeyType === 'ec' && key.asymmetricKeyDetails?.namedCurve === 'prime256v1' ? key : undefined
  } catch {
    return undefined
  }
}

/** 署名の対象: `方法\nパス\n時刻(ms)\n1回限りの番号\n本文のSHA-256(hex)`。 */
export const signedText = (method: string, path: string, time: string, nonce: string, body: string | Buffer) =>
  `${method}\n${path}\n${time}\n${nonce}\n${createHash('sha256').update(body).digest('hex')}`

export type SignedHeaders = { time?: unknown; nonce?: unknown; signature?: unknown }

function parse(x: unknown): Saved {
  const off = { status: false, media: false, search: false }
  const none = { status: [], media: [], search: [] }
  if (!isRecord(x)) return { stopped: false, features: off, history: [], created: none }
  const f = isRecord(x.features) ? x.features : {}
  const c = isRecord(x.created) ? x.created : {}
  const nums = (v: unknown) => (Array.isArray(v) ? v.filter((n): n is number => typeof n === 'number') : [])
  const d = x.device
  const o = x.open
  return {
    // 決まり 5: 停止が読めない時は停止中に倒す。
    stopped: x.stopped !== false,
    features: { status: f.status === true, media: f.media === true, search: f.search === true },
    ...(isRecord(d) && readDeviceKey(d.publicKey) && typeof d.registeredAt === 'number'
      ? { device: { publicKey: d.publicKey as string, registeredAt: d.registeredAt } }
      : {}),
    history: Array.isArray(x.history) ? x.history.filter(isEntry) : [],
    created: { status: nums(c.status), media: nums(c.media), search: nums(c.search) },
    ...(isEntry(o) &&
    ['awaiting', 'pending', 'running'].includes(o.state) &&
    typeof (o as { deadline?: unknown }).deadline === 'number'
      ? { open: o as Omit<Current, 'args'> }
      : {}),
  }
}

export async function createPhoneRelay(opts: {
  store: { load: () => Promise<unknown>; save: (v: Saved) => Promise<void> }
  now: () => number
  id?: () => string
  code?: () => string
  /** 決まり 9: 見回りの間隔（ms）。指定した時だけ、操作が無くても期限切れと「5 分で消す」を進める。 */
  sweepMs?: number
}) {
  const raw = await opts.store.load()
  const data = raw === undefined || raw === null ? parse({ stopped: false }) : parse(raw)
  const newId = opts.id ?? randomUUID
  const newCode =
    opts.code ?? (() => Array.from({ length: 8 }, () => CODE_ALPHABET[randomInt(CODE_ALPHABET.length)]).join(''))
  const bootAt = opts.now()
  let cur: Current | undefined
  let pairing: { code: string; expiresAt: number } | undefined
  let deviceKey = data.device ? readDeviceKey(data.device.publicKey) : undefined
  let deviceStopped: boolean | undefined
  /** TD-01: 最後の登録の試みと、署名の通った端末の要求が最後に届いた時刻（メモリだけ）。 */
  let lastRegister: { at: number; result: RegisterResult } | undefined
  let deviceSeenAt: number | undefined
  const nonces = new Map<string, number>()
  /** 決まり 9: 検索語・端末の状態の値はメモリ上だけ。依頼が終わって 5 分で消す。 */
  const kept = new Map<string, { args: Args; result?: unknown; endedAt: number }>()
  const waiters = new Set<() => void>()
  /** 知らせの回数。受け取り待ちは確認の前の値と比べて、待ちの登録より前の知らせも取り逃さない。 */
  let wakes = 0
  /** BOXP-1422: 家の BFF が終わり始めた。以後は依頼を渡さない。 */
  let draining = false
  const wake = () => {
    wakes++
    for (const w of waiters) w()
    waiters.clear()
  }

  let queue = Promise.resolve()
  const mutate = <T>(fn: () => Promise<T>): Promise<T> => {
    const result = queue.then(fn)
    queue = result.then(
      () => {},
      () => {},
    )
    return result
  }
  const save = () => opts.store.save({ ...data, ...(cur ? { open: openCopy(cur) } : { open: undefined }) })
  const openCopy = ({ args: _, ...rest }: Current) => rest
  const record = (e: Entry) => {
    const i = data.history.findIndex((h) => h.id === e.id)
    if (i >= 0) data.history[i] = e
    else data.history.push(e)
    while (data.history.length > HISTORY) data.history.shift()
  }
  const finish = (state: Ended, at: number, reason?: string, result?: unknown) => {
    if (!cur) return
    const { args, deadline: _, ...entry } = cur
    record({ ...entry, state, endedAt: at, ...(reason ? { reason } : {}) })
    kept.set(cur.id, { args, ...(result !== undefined ? { result } : {}), endedAt: at })
    cur = undefined
  }
  /** 決まり 3・4: 期限を過ぎた未完了は、見た時に終える（確認待ち・配達待ちは期限切れ、実行中は結果不明）。 */
  const norm = () => {
    const t = opts.now()
    for (const [id, k] of kept) if (t - k.endedAt >= KEEP_MS) kept.delete(id)
    if (cur && t >= cur.deadline) {
      finish(cur.state === 'running' ? 'unknown' : 'expired', cur.deadline)
      return true
    }
    return false
  }

  // 決まり 8: 再起動。前の未完了は、期限を過ぎていれば期限切れ・結果不明、実行中は結果不明、確認待ち・配達待ちは取消
  //（引数をメモリにしか持たないので配達できない）。
  if (data.open) {
    const o = data.open
    const late = bootAt >= o.deadline
    const { deadline: _, ...entry } = o
    record({
      ...entry,
      state: o.state === 'running' ? 'unknown' : late ? 'expired' : 'cancelled',
      endedAt: late ? o.deadline : bootAt,
    })
    data.open = undefined
    await save()
  }

  const view = () => ({
    registered: !!data.device,
    stopped: data.stopped,
    features: { ...data.features },
    ...(deviceStopped !== undefined ? { deviceStopped } : {}),
    ...(data.device ? { registeredAt: new Date(data.device.registeredAt).toISOString() } : {}),
    ...(lastRegister
      ? { lastRegister: { at: new Date(lastRegister.at).toISOString(), result: lastRegister.result } }
      : {}),
    ...(deviceSeenAt !== undefined ? { deviceSeenAt: new Date(deviceSeenAt).toISOString() } : {}),
    ...(pairing && pairing.expiresAt > opts.now()
      ? { pairing: { code: pairing.code, expiresAt: new Date(pairing.expiresAt).toISOString() } }
      : {}),
    requests: [...data.history, ...(cur ? [openCopy(cur)] : [])].map(
      ({ deadline: _d, ...e }: Entry & { deadline?: number }) => ({
        ...e,
        createdAt: new Date(e.createdAt).toISOString(),
        ...(e.endedAt !== undefined ? { endedAt: new Date(e.endedAt).toISOString() } : {}),
      }),
    ),
  })

  /** 端末の登録の 1 回分（mutate の中で呼ぶ）。合い言葉の無し・期限切れ・違いと署名の失敗を分けて返す。 */
  const registerOnce = async (
    h: SignedHeaders,
    method: string,
    path: string,
    body: string,
  ): Promise<{ status: 200 } | Fail> => {
    let x: unknown
    try {
      x = JSON.parse(body)
    } catch {
      return fail(400, 'invalid')
    }
    if (!isRecord(x) || Object.keys(x).some((k) => k !== 'code' && k !== 'publicKey')) return fail(400, 'invalid')
    const key = readDeviceKey(x.publicKey)
    if (!key || typeof x.code !== 'string') return fail(400, 'invalid')
    const t = opts.now()
    if (!pairing) return fail(401, 'pairing_none')
    if (pairing.expiresAt <= t) {
      pairing = undefined
      return fail(401, 'pairing_expired')
    }
    if (x.code.toUpperCase() !== pairing.code) return fail(401, 'pairing_mismatch')
    if (!checkSigned(key, method, path, h, body)) return fail(401, 'unauthenticated')
    pairing = undefined
    norm()
    dropAll(t)
    data.device = { publicKey: x.publicKey as string, registeredAt: t }
    deviceKey = key
    deviceStopped = undefined
    deviceSeenAt = undefined
    await save()
    return { status: 200 }
  }

  /** 端末を置き換える・取り消す。未完了は、実行中なら結果不明、それ以外は取消。 */
  const dropAll = (t: number) => {
    if (cur) finish(cur.state === 'running' ? 'unknown' : 'cancelled', t)
  }
  /** 決まり 5・6: 確認待ち・配達待ちだけを取消（実行中は呼び戻せない）。 */
  const cancelWaiting = (t: number, p: (v: Verb) => boolean) => {
    if (cur && cur.state !== 'running' && p(cur.verb)) finish('cancelled', t)
  }

  /** 決まり 10: 端末の資格（Access は route の前で確かめる）に加えて、端末の鍵の署名・時刻・番号を確かめる。 */
  const checkSigned = (
    key: KeyObject | undefined,
    method: string,
    path: string,
    h: SignedHeaders,
    body: string | Buffer,
  ): boolean => {
    const { time, nonce, signature } = h
    if (!key || typeof time !== 'string' || typeof nonce !== 'string' || typeof signature !== 'string') return false
    if (
      !/^[0-9]{1,16}$/.test(time) ||
      !/^[A-Za-z0-9_-]{16,64}$/.test(nonce) ||
      !/^[A-Za-z0-9+/_=-]{16,200}$/.test(signature)
    )
      return false
    const t = opts.now(),
      ts = Number(time)
    // 再起動より前の時刻は断る（番号の記録はメモリ上なので、再起動をまたいだ送り直しを防ぐ）。
    if (Math.abs(t - ts) > SKEW_MS || ts < bootAt - 1000) return false
    for (const [n, at] of nonces) if (t - at >= NONCE_MS) nonces.delete(n)
    if (nonces.has(nonce)) return false
    let ok = false
    try {
      ok = verify(
        'sha256',
        Buffer.from(signedText(method, path, time, nonce, body)),
        key,
        Buffer.from(signature, 'base64'),
      )
    } catch {
      ok = false
    }
    if (ok) nonces.set(nonce, t)
    return ok
  }

  const claimOnce = (signal?: AbortSignal) =>
    mutate(async (): Promise<Delivery | undefined> => {
      const changed = norm()
      // 処理待ちの間に切断した受け取りにも渡さない（実行中にする直前に、同じ直列の中で確かめる）。
      if (data.stopped || cur?.state !== 'pending' || signal?.aborted || draining) {
        if (changed) await save()
        return undefined
      }
      const t = opts.now()
      cur = { ...cur, state: 'running', deadline: t + RESULT_MS }
      await save()
      return { id: cur.id, verb: cur.verb, args: cur.args, expiresAt: new Date(cur.deadline).toISOString() }
    })

  const sweep = opts.sweepMs
    ? setInterval(() => {
        void mutate(async () => {
          if (norm()) await save()
        }).catch(() => {})
      }, opts.sweepMs)
    : undefined
  sweep?.unref?.()

  return {
    flush: () => queue,
    /** 受け取り待ちをすぐ返し、以後は待たせず依頼も渡さない（入替を延ばさないため）。 */
    drain: () => {
      draining = true
      wake()
    },
    close: () => clearInterval(sweep),
    view: () =>
      mutate(async () => {
        if (norm()) await save()
        return view()
      }),
    /** 依頼 1 件（置いた側が結果を見る）。値は終わって 5 分だけ。 */
    get: (id: string) =>
      mutate(async () => {
        if (norm()) await save()
        const e = cur?.id === id ? openCopy(cur) : data.history.find((h) => h.id === id)
        if (!e) return fail(404, 'not_found')
        const k = kept.get(id)
        const { deadline: _d, ...rest } = e as Entry & { deadline?: number }
        return {
          status: 200 as const,
          request: {
            ...rest,
            createdAt: new Date(rest.createdAt).toISOString(),
            ...(rest.endedAt !== undefined ? { endedAt: new Date(rest.endedAt).toISOString() } : {}),
            ...(k?.result !== undefined ? { result: k.result } : {}),
          },
        }
      }),
    /** 受付（表の順に見て最初に当たったもの）。 */
    create: (origin: string, x: unknown) =>
      mutate(async (): Promise<{ status: 201; id: string; state: Open } | Fail> => {
        if (!isRecord(x) || Object.keys(x).some((k) => k !== 'verb' && k !== 'args') || !isVerb(x.verb))
          return fail(400, 'invalid')
        const verb = x.verb
        const args = parseArgs(verb, x.args)
        if (!args) return fail(400, 'invalid')
        if (!ORIGINS.includes(origin) || (origin === 'evenai' && verb === 'search')) return fail(403, 'forbidden')
        const changed = norm(),
          t = opts.now()
        const created = data.created[verb].filter((c) => t - c < HOUR)
        const refuse = !data.device
          ? fail(409, 'no_device')
          : data.stopped
            ? fail(409, 'stopped')
            : !data.features[verb]
              ? fail(409, 'feature_off')
              : cur
                ? fail(409, 'busy')
                : created.length >= HOURLY[verb]
                  ? fail(429, 'too_many')
                  : undefined
        if (refuse) {
          if (changed) await save()
          return refuse
        }
        // コハコが置いた search だけ、家の画面で本人が 1 回ごとに許可する。
        const ask = origin === 'kohako' && verb === 'search'
        cur = {
          id: newId(),
          verb,
          origin: origin as Origin,
          state: ask ? 'awaiting' : 'pending',
          createdAt: t,
          deadline: t + (ask ? APPROVE_MS : DELIVER_MS),
          args,
        }
        data.created[verb] = [...created, t]
        await save()
        if (!ask) wake()
        return { status: 201, id: cur.id, state: cur.state }
      }),
    /** 決まり 6: 許可は家（本人）だけ。route 側で本人だけに開ける。確認待ちにだけ効く。 */
    approve: (id: string) =>
      mutate(async (): Promise<{ status: 200 } | Fail> => {
        const changed = norm()
        if (cur?.id === id && cur.state === 'awaiting') {
          const t = opts.now()
          cur = { ...cur, state: 'pending', deadline: t + DELIVER_MS }
          await save()
          wake()
          return { status: 200 }
        }
        if (changed) await save()
        return cur?.id === id || data.history.some((h) => h.id === id)
          ? fail(409, 'not_waiting')
          : fail(404, 'not_found')
      }),
    cancel: (id: string) =>
      mutate(async (): Promise<{ status: 200 } | Fail> => {
        const changed = norm()
        if (cur?.id === id && cur.state === 'awaiting') {
          finish('cancelled', opts.now())
          await save()
          return { status: 200 }
        }
        if (changed) await save()
        return cur?.id === id || data.history.some((h) => h.id === id)
          ? fail(409, 'not_waiting')
          : fail(404, 'not_found')
      }),
    setStopped: (stopped: boolean) =>
      mutate(async () => {
        const t = opts.now()
        norm()
        if (stopped) cancelWaiting(t, () => true)
        data.stopped = stopped
        await save()
        return { status: 200 as const }
      }),
    setFeature: (verb: unknown, on: unknown) =>
      mutate(async (): Promise<{ status: 200 } | Fail> => {
        if (!isVerb(verb) || typeof on !== 'boolean') return fail(400, 'invalid')
        const t = opts.now()
        norm()
        if (!on) cancelWaiting(t, (v) => v === verb)
        data.features[verb] = on
        await save()
        return { status: 200 }
      }),
    /** 家の画面: 1 回だけ使える合い言葉（期限 5 分）。出した時点では前の端末は残る。 */
    pair: () =>
      mutate(async () => {
        const t = opts.now()
        pairing = { code: newCode(), expiresAt: t + PAIR_MS }
        return { status: 200 as const, code: pairing.code, expiresAt: new Date(pairing.expiresAt).toISOString() }
      }),
    /**
     * 端末の登録。本文は `{ code, publicKey }`、署名は送られた公開鍵で確かめる（鍵を持っていることの確認）。
     * 前の端末は置き換わり、前の端末の未完了の依頼は取消（実行中は結果不明）。
     */
    register: (h: SignedHeaders, method: string, path: string, body: string) =>
      mutate(async (): Promise<{ status: 200 } | Fail> => {
        const r = await registerOnce(h, method, path, body)
        lastRegister = { at: opts.now(), result: r.status === 200 ? 'ok' : (r.error as RegisterResult) }
        return r
      }),
    unregister: () =>
      mutate(async () => {
        const t = opts.now()
        norm()
        dropAll(t)
        data.device = undefined
        deviceKey = undefined
        deviceStopped = undefined
        deviceSeenAt = undefined
        await save()
        wake()
        return { status: 200 as const }
      }),
    /** 端末の要求の署名を確かめる（受け取り・結果・停止の知らせの前に route が呼ぶ）。 */
    verifyDevice: (h: SignedHeaders, method: string, path: string, body: string | Buffer) => {
      const ok = checkSigned(deviceKey, method, path, h, body)
      if (ok) deviceSeenAt = opts.now()
      return ok
    },
    /** 決まり 1: 受け取り。配達待ちの依頼を渡した時点で実行中にする。無ければ最長 waitMs 待つ。 */
    claim: async (waitMs = POLL_MS, signal?: AbortSignal): Promise<Delivery | undefined> => {
      const until = opts.now() + waitMs
      for (;;) {
        // 切断した受け取りには渡さない（渡すと実行中になり、結果不明で終わるため）。
        if (signal?.aborted) return undefined
        const seen = wakes
        const got = await claimOnce(signal)
        if (got || !data.device || draining) return got
        const left = until - opts.now()
        if (left <= 0 || signal?.aborted) return undefined
        // 確認から待ちの登録までの間に知らせがあったら、待たずにもう一度確かめる。
        if (wakes !== seen) continue
        await new Promise<void>((resolve) => {
          const timer = setTimeout(done, Math.min(left, cur?.state === 'pending' ? cur.deadline - opts.now() : left))
          function done() {
            clearTimeout(timer)
            waiters.delete(done)
            signal?.removeEventListener('abort', done)
            resolve()
          }
          waiters.add(done)
          signal?.addEventListener('abort', done, { once: true })
        })
      }
    },
    /** 決まり 4: 結果。実行中で期限内の依頼だけ受け取る。 */
    result: (id: string, x: unknown) =>
      mutate(async (): Promise<{ status: 200 } | Fail> => {
        const changed = norm()
        if (cur?.id === id && cur.state === 'running') {
          const t = opts.now()
          if (isRecord(x) && x.outcome === 'done' && Object.keys(x).every((k) => k === 'outcome' || k === 'result')) {
            const result = parseResult(cur.verb, x.result)
            if (result === undefined) return fail(400, 'invalid')
            finish('done', t, undefined, result)
          } else if (
            isRecord(x) &&
            x.outcome === 'refused' &&
            Object.keys(x).every((k) => k === 'outcome' || k === 'reason') &&
            (x.reason === 'device_stopped' || x.reason === 'unsupported')
          )
            finish('refused', t, x.reason)
          else return fail(400, 'invalid')
          await save()
          return { status: 200 }
        }
        if (changed) await save()
        return cur?.id === id || data.history.some((h) => h.id === id)
          ? fail(409, 'not_running')
          : fail(404, 'not_found')
      }),
    /** 端末側の停止状態の知らせ（表示だけ。家の停止とは別）。 */
    reportDevice: (x: unknown) =>
      mutate(async (): Promise<{ status: 200 } | Fail> => {
        if (!isRecord(x) || Object.keys(x).some((k) => k !== 'stopped') || typeof x.stopped !== 'boolean')
          return fail(400, 'invalid')
        deviceStopped = x.stopped
        return { status: 200 }
      }),
  }
}

const RINGER = ['normal', 'vibrate', 'silent'] as const
const NETWORK = ['wifi', 'cellular', 'none', 'other'] as const
/** 端末から返る結果を、決まった項目だけに作り直す（Wi-Fi 名・端末 ID・位置などは捨てる）。 */
export function parseResult(verb: Verb, r: unknown): unknown {
  if (!isRecord(r)) return undefined
  const num = (v: unknown, lo: number, hi: number) => typeof v === 'number' && Number.isFinite(v) && v >= lo && v <= hi
  const bool = (v: unknown) => typeof v === 'boolean'
  if (verb === 'media')
    return bool(r.musicActive) && r.sent === true ? { sent: true, musicActive: r.musicActive } : undefined
  if (verb === 'search') return r.notified === true ? { notified: true } : undefined
  const v = isRecord(r.volume) ? r.volume : {}
  if (
    !num(r.battery, 0, 100) ||
    !bool(r.charging) ||
    !bool(r.powerSave) ||
    !num(v.music, 0, 100) ||
    !num(v.max, 1, 100) ||
    !(RINGER as readonly unknown[]).includes(r.ringer) ||
    !bool(r.dnd) ||
    !bool(r.screenOn) ||
    !bool(r.locked) ||
    !(NETWORK as readonly unknown[]).includes(r.network) ||
    !num(r.freeGb, 0, 100_000)
  )
    return undefined
  return {
    battery: r.battery,
    charging: r.charging,
    powerSave: r.powerSave,
    volume: { music: v.music, max: v.max },
    ringer: r.ringer,
    dnd: r.dnd,
    screenOn: r.screenOn,
    locked: r.locked,
    network: r.network,
    freeGb: r.freeGb,
  }
}
