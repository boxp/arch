// BOXP-1304: 家の画面の設定にある「スマホ中継」欄。Android 中継アプリへの依頼（状態・再生の操作・曲名検索の通知）と、
// 登録・停止・機能の ON/OFF をここから行う。仕様: vault Projects/kohako-android-relay/relay-spec.md「家の画面」。
type Call = (path: string, init?: RequestInit) => Promise<{ status: number; data: Record<string, unknown> | null }>
const object = (x: unknown): x is Record<string, unknown> => !!x && typeof x === 'object' && !Array.isArray(x)

export const VERBS = ['status', 'media', 'search'] as const
export type Verb = (typeof VERBS)[number]
const STATES = ['awaiting', 'pending', 'running', 'done', 'refused', 'unknown', 'expired', 'cancelled'] as const
export type RelayState = (typeof STATES)[number]
const ORIGINS = ['home', 'evenai', 'kohako'] as const
export type Origin = (typeof ORIGINS)[number]
export type RelayRequest = { id: string; verb: Verb; origin: Origin; state: RelayState; createdAt: number }
export type RelayView = {
  registered: boolean
  stopped: boolean
  features: Record<Verb, boolean>
  deviceStopped?: boolean
  pairing?: { code: string; expiresAt: number }
  registeredAt?: number
  deviceSeenAt?: number
  lastRegister?: { at: number; result: RegisterResult }
  requests: RelayRequest[]
}
const REGISTER_RESULTS = [
  'ok',
  'invalid',
  'pairing_none',
  'pairing_expired',
  'pairing_mismatch',
  'unauthenticated',
] as const
export type RegisterResult = (typeof REGISTER_RESULTS)[number]

const has = <T extends string>(list: readonly T[], v: unknown): v is T => (list as readonly unknown[]).includes(v)
const time = (v: unknown) => (typeof v === 'string' ? Date.parse(v) : Number.NaN)

/** GET phone-relay の応答を検証する。形が違えば null（欄を隠す）。知らない動詞・状態の依頼は読み飛ばす。 */
export function validateRelayView(data: unknown): RelayView | null {
  if (!object(data) || typeof data.registered !== 'boolean' || typeof data.stopped !== 'boolean') return null
  const f = data.features
  if (!object(f) || !VERBS.every((v) => typeof f[v] === 'boolean')) return null
  if (!Array.isArray(data.requests)) return null
  const requests: RelayRequest[] = []
  for (const r of data.requests.slice(-100)) {
    if (!object(r) || typeof r.id !== 'string' || !/^[A-Za-z0-9-]{8,64}$/.test(r.id)) continue
    if (!has(VERBS, r.verb) || !has(ORIGINS, r.origin) || !has(STATES, r.state)) continue
    const createdAt = time(r.createdAt)
    if (!Number.isFinite(createdAt)) continue
    requests.push({ id: r.id, verb: r.verb, origin: r.origin, state: r.state, createdAt })
  }
  const p = data.pairing
  const pairing =
    object(p) && typeof p.code === 'string' && /^[A-Z0-9]{8}$/.test(p.code) && Number.isFinite(time(p.expiresAt))
      ? { code: p.code, expiresAt: time(p.expiresAt) }
      : undefined
  const registeredAt = time(data.registeredAt),
    deviceSeenAt = time(data.deviceSeenAt)
  const lr = data.lastRegister
  const lastRegister =
    object(lr) && has(REGISTER_RESULTS, lr.result) && Number.isFinite(time(lr.at))
      ? { at: time(lr.at), result: lr.result }
      : undefined
  return {
    registered: data.registered,
    stopped: data.stopped,
    features: { status: f.status as boolean, media: f.media as boolean, search: f.search as boolean },
    ...(typeof data.deviceStopped === 'boolean' ? { deviceStopped: data.deviceStopped } : {}),
    ...(pairing ? { pairing } : {}),
    ...(Number.isFinite(registeredAt) ? { registeredAt } : {}),
    ...(Number.isFinite(deviceSeenAt) ? { deviceSeenAt } : {}),
    ...(lastRegister ? { lastRegister } : {}),
    requests,
  }
}

const REGISTER_TEXT: Record<RegisterResult, string> = {
  ok: '登録しました',
  pairing_none: '有効な合い言葉がありませんでした。「スマホを登録」で出し直してください',
  pairing_expired: '合い言葉の期限が切れていました。出し直してください',
  pairing_mismatch: '合い言葉が違いました。入れ直してください',
  unauthenticated: 'スマホの鍵を確かめられませんでした。スマホの時計（自動設定）を確かめて登録し直してください',
  invalid: '内容が正しくありませんでした。アプリを更新してください',
}
const SEEN_MS = 60_000
type Fmt = { time: (t: number) => string; dateTime: (t: number) => string }
const localFmt: Fmt = {
  time: (t) => new Date(t).toLocaleTimeString('ja-JP'),
  dateTime: (t) =>
    new Date(t).toLocaleString('ja-JP', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' }),
}

/** 登録の行（仕様「登録の結果と見え方」H1〜H6）。登録の状態と、その下に出す次の操作・最後の登録の試み。 */
export function registrationText(v: RelayView, now: number, fmt: Fmt = localFmt): { label: string; notes: string[] } {
  const notes: string[] = []
  let label = '未登録'
  if (v.registered) {
    label = v.registeredAt !== undefined ? `登録済み（${fmt.dateTime(v.registeredAt)}）` : '登録済み'
    if (v.deviceSeenAt === undefined)
      notes.push('登録後、まだスマホからの接続がありません。アプリで「開始」を押してください')
    else if (now - v.deviceSeenAt <= SEEN_MS) notes.push('スマホとつながっています')
    else notes.push(`スマホから最後に届いたのは ${fmt.time(v.deviceSeenAt)} です。アプリで「開始」を押すとつながります`)
  } else if (v.pairing) {
    notes.push(
      `合い言葉 ${v.pairing.code}（${fmt.time(v.pairing.expiresAt)} まで）。スマホのアプリに入れて「この端末を登録」を押してください。届かない時はアプリの表示を見てください`,
    )
  } else {
    notes.push('「スマホを登録」で合い言葉を出してください')
  }
  if (v.lastRegister)
    notes.push(`${fmt.time(v.lastRegister.at)} スマホからの登録: ${REGISTER_TEXT[v.lastRegister.result]}`)
  return { label, notes }
}

/** 最近の依頼 5 件を新しい順に。 */
export const recent = (rs: RelayRequest[]): RelayRequest[] =>
  [...rs].sort((a, b) => b.createdAt - a.createdAt).slice(0, 5)

/** 依頼の行に置く操作。確認待ちだけ許可と取消。 */
export const requestActions = (state: RelayState): ('approve' | 'cancel')[] =>
  state === 'awaiting' ? ['approve', 'cancel'] : []

const QUERY_MESSAGE = '曲名は 1〜100 文字で、改行なしで入れてください'
/** 曲名を家の画面で確かめる（BFF と同じ決まり: 前後の空白を除いて 1〜100 文字、改行・制御文字なし）。 */
export function checkQuery(input: string): { ok: true; query: string } | { ok: false; message: string } {
  const q = input.trim()
  const len = [...q].length
  // biome-ignore lint/suspicious/noControlCharactersInRegex: 改行・制御文字を断るための判定
  if (len < 1 || len > 100 || /[\u0000-\u001f\u007f-\u009f\u2028\u2029]/.test(q))
    return { ok: false, message: QUERY_MESSAGE }
  return { ok: true, query: q }
}

const RINGER: Record<string, string> = { normal: '通常', vibrate: 'バイブ', silent: '無音' }
const NETWORK: Record<string, string> = {
  wifi: 'Wi-Fi',
  cellular: 'モバイル回線',
  none: '回線なし',
  other: 'その他の回線',
}

/** status の結果を 1 行にする。 */
export function statusLine(r: Record<string, unknown>): string {
  const v = object(r.volume) ? r.volume : {}
  const parts = [
    `電池 ${r.battery}%${r.charging === true ? '（充電中）' : ''}`,
    ...(r.powerSave === true ? ['省電力'] : []),
    `音量 ${v.music}/${v.max}`,
    RINGER[String(r.ringer)] ?? '',
    ...(r.dnd === true ? ['おやすみモード'] : []),
    ...(r.locked === true ? ['ロック中'] : []),
    NETWORK[String(r.network)] ?? '',
    `空き ${r.freeGb} GB`,
  ]
  return parts.filter(Boolean).join('・')
}

/** 終わった依頼の結果の文。まだ終わっていなければ undefined。 */
export function outcomeText(r: {
  verb: Verb
  state: RelayState
  result?: unknown
  reason?: unknown
}): string | undefined {
  switch (r.state) {
    case 'done': {
      const x = object(r.result) ? r.result : {}
      if (r.verb === 'status') return statusLine(x)
      if (r.verb === 'media')
        return `スマホに送りました（音楽は${x.musicActive === true ? '再生中' : '止まっています'}）`
      return 'スマホに YouTube Music の検索を開く通知を出しました'
    }
    case 'refused':
      return r.reason === 'device_stopped' ? 'スマホ側で止まっています' : 'スマホでは実行できませんでした'
    case 'expired':
      return 'スマホに届きませんでした（つながっていないかもしれません）'
    case 'unknown':
      return 'スマホから返事がありませんでした（結果不明）'
    case 'cancelled':
      return '取り消しました'
    default:
      return undefined
  }
}

const CREATE_ERRORS: Record<string, string> = {
  no_device: 'スマホが登録されていません',
  stopped: '家で止めています',
  feature_off: 'この機能は OFF です',
  busy: '前の依頼がまだ終わっていません',
  too_many: '1 時間の回数の上限です',
  invalid: '内容が正しくありません',
}
/** 依頼を置けなかった時の文。 */
export const createErrorText = (status: number, data: Record<string, unknown> | null): string =>
  CREATE_ERRORS[String(data?.error)] ?? `送れませんでした（HTTP ${status}）`

/** 許可・取消が通らなかった時の文。 */
export const decisionErrorText = (status: number, data: Record<string, unknown> | null): string =>
  status === 409 && data?.error === 'not_waiting'
    ? 'この依頼はもう確認待ちではありません'
    : `送れませんでした（HTTP ${status}）`

const VERB_LABEL: Record<Verb, string> = { status: '状態', media: '再生の操作', search: '曲名検索' }
const ORIGIN_LABEL: Record<Origin, string> = { home: '家の画面', evenai: 'Even AI', kohako: 'コハコ' }
const STATE_LABEL: Record<RelayState, string> = {
  awaiting: '確認待ち',
  pending: '配達待ち',
  running: '実行中',
  done: '完了',
  refused: '断られた',
  unknown: '結果不明',
  expired: '期限切れ',
  cancelled: '取消',
}
const json = (body: unknown): RequestInit => ({
  method: 'POST',
  headers: { 'content-type': 'application/json' },
  body: JSON.stringify(body),
})

/** 欄を動かす。設定を開いている間（root が見えている間）だけ取り直す。 */
export function initPhoneRelay({
  call,
  root,
  isOpen,
  intervalMs = 5000,
  sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms)),
  confirmFn = (m: string) => confirm(m),
}: {
  call: Call
  root: HTMLElement
  isOpen: () => boolean
  intervalMs?: number
  sleep?: (ms: number) => Promise<void>
  confirmFn?: (m: string) => boolean
}) {
  const q = <T extends HTMLElement>(sel: string) => root.querySelector<T>(sel)
  const reg = q('[data-relay-registered]'),
    pairing = q('[data-relay-pairing]'),
    deviceStopped = q('[data-relay-device-stopped]'),
    stop = q<HTMLInputElement>('[data-relay-stop]'),
    list = q('[data-relay-list]'),
    message = q('[data-relay-message]'),
    registerNote = q('[data-relay-register-note]'),
    queryInput = q<HTMLInputElement>('[data-relay-query]')
  if (!reg || !registerNote || !pairing || !deviceStopped || !stop || !list || !message || !queryInput)
    return { refresh: async () => {} }
  let loading = false
  let current: RelayView | null = null
  const say = (t: string) => {
    message.textContent = t
  }

  const render = (v: RelayView) => {
    const rt = registrationText(v, Date.now())
    reg.textContent = rt.label
    registerNote.replaceChildren(
      ...rt.notes.map((t) => {
        const p = document.createElement('p')
        p.textContent = t
        return p
      }),
    )
    // 合い言葉は登録の行の下（registerNote）に出す。
    pairing.hidden = true
    pairing.textContent = v.pairing?.code ?? ''
    deviceStopped.hidden = v.deviceStopped !== true
    deviceStopped.textContent = 'スマホ側で止まっています。戻すのはスマホのアプリで'
    stop.checked = v.stopped
    for (const verb of VERBS) {
      const box = q<HTMLInputElement>(`[data-relay-feature="${verb}"]`)
      if (box) box.checked = v.features[verb]
    }
    list.replaceChildren()
    for (const r of recent(v.requests)) {
      const li = document.createElement('li')
      const text = document.createElement('span')
      text.textContent = `${new Date(r.createdAt).toLocaleTimeString('ja-JP')} ${VERB_LABEL[r.verb]}（${ORIGIN_LABEL[r.origin]}）: ${STATE_LABEL[r.state]}`
      li.append(text)
      for (const a of requestActions(r.state)) {
        const b = document.createElement('button')
        b.type = 'button'
        b.className = a === 'approve' ? '' : 'secondary'
        b.textContent = a === 'approve' ? '許可' : '取消'
        b.addEventListener('click', async () => {
          const res = await call(`phone-relay/requests/${r.id}/${a}`, json({})).catch(() => ({ status: 0, data: null }))
          say(
            res.status === 200
              ? a === 'approve'
                ? '許可しました'
                : '取り消しました'
              : decisionErrorText(res.status, res.data),
          )
          await refresh()
        })
        li.append(b)
      }
      list.append(li)
    }
  }

  async function refresh() {
    if (loading) return
    loading = true
    try {
      const res = await call('phone-relay').catch(() => ({ status: 0, data: null }))
      current = res.status === 200 ? validateRelayView(res.data) : null
      root.hidden = !current
      if (current) render(current)
    } finally {
      loading = false
    }
  }

  const post = async (path: string, body: unknown) => {
    const res = await call(path, json(body)).catch(() => ({ status: 0, data: null }))
    if (res.status !== 200) say(`送れませんでした（HTTP ${res.status}）`)
    await refresh()
    return res
  }

  /** 依頼を置いて、終わるまで 1 秒ごとに見る（最長 45 秒）。 */
  const ask = async (verb: Verb, args: Record<string, unknown>) => {
    const res = await call('phone-relay/requests', json({ verb, args })).catch(() => ({ status: 0, data: null }))
    if (res.status !== 201 || typeof res.data?.id !== 'string') return say(createErrorText(res.status, res.data))
    const id = res.data.id
    say('スマホに送っています…')
    await refresh()
    for (let i = 0; i < 45; i++) {
      await sleep(1000)
      const got = await call(`phone-relay/requests/${id}`).catch(() => ({ status: 0, data: null }))
      const d = got.data
      if (got.status === 200 && d && has(STATES, d.state)) {
        const text = outcomeText({ verb, state: d.state, result: d.result, reason: d.reason })
        if (text) {
          say(text)
          return refresh()
        }
      }
    }
    say('結果を確かめられませんでした')
  }

  root.addEventListener('click', async (e) => {
    const t = (e.target as HTMLElement).closest<HTMLElement>('[data-relay-action]')
    if (!t) return
    const action = t.dataset.relayAction
    if (action === 'pair') {
      await post('phone-relay/pair', {})
      return
    }
    if (action === 'unregister') {
      if (confirmFn('スマホの登録を取り消しますか？（未完了の依頼も取り消します）'))
        await post('phone-relay/unregister', {})
      return
    }
    if (action === 'status') return ask('status', {})
    if (action === 'play' || action === 'pause' || action === 'next' || action === 'previous')
      return ask('media', { action })
    if (action === 'search') {
      const c = checkQuery(queryInput.value)
      if (!c.ok) return say(c.message)
      return ask('search', { query: c.query })
    }
  })
  root.addEventListener('change', async (e) => {
    const t = e.target as HTMLInputElement
    if (t === stop) return void (await post('phone-relay/stop', { stopped: stop.checked }))
    const verb = t.dataset.relayFeature
    if (has(VERBS, verb)) await post('phone-relay/features', { verb, on: t.checked })
  })

  setInterval(() => {
    if (isOpen() && !document.hidden) void refresh()
  }, intervalMs)
  return { refresh, view: () => current }
}
