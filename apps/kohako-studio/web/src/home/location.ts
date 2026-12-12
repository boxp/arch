// BOXP-1198（仕様: vault Projects/kohako-home/location-spec の決まり A・C・G）: この端末が共有に参加している（合い札を持つ）
// 間だけ、家の画面を開いた時・表示中（3 分ごと）・送信前（2 分より古ければ）に 1 回ずつ測り、家の BFF に最新 1 件として送る。
// 背景での追跡はしない（watchPosition を使わず、画面が隠れたら止める）。発言には位置を添えない。
/** 測れなかった理由。 */
export type LocationMiss = 'denied' | 'unavailable' | 'timeout' | 'unsupported'
export type Fix = { lat: number; lon: number; accuracy: number; capturedAt: number }
/** 送信の前に測り直すかの境目（直近の取得がこれより古ければ測る）。 */
export const REUSE_MS = 2 * 60_000
/** 表示中に測り直す間隔。 */
export const REFRESH_MS = 3 * 60_000
/** これより古い位置は「最後に分かっている位置」（現在地とは限らない）。plugin の道具と同じ境目。 */
export const FRESH_MS = 10 * 60_000
export const TIMEOUT_MS = 6000

const round = (v: number, digits: number) => Math.round(v * 10 ** digits) / 10 ** digits

/** GeolocationPositionError.code（1=拒否, 2=取得不可, 3=時間切れ）を理由へ変換する。 */
export function missOf(code: unknown): LocationMiss {
  return code === 1 ? 'denied' : code === 3 ? 'timeout' : 'unavailable'
}

/** 座標は丸めない（本人判断 J2: 可能な限り正確に）。精度は整数 m。範囲外・非数は捨てる。 */
export function fixOf(
  coords: { latitude: number; longitude: number; accuracy: number },
  timestamp: number,
): Fix | null {
  const { latitude: lat, longitude: lon, accuracy } = coords
  if (![lat, lon, accuracy, timestamp].every(Number.isFinite)) return null
  if (Math.abs(lat) > 90 || Math.abs(lon) > 180 || accuracy < 0) return null
  return { lat, lon, accuracy: Math.max(1, Math.round(accuracy)), capturedAt: timestamp }
}

/** 高精度（GPS）で取れなかった時の、端末が持つ低精度の位置（Wi-Fi/基地局）での取り直しの待ち時間。 */
export const COARSE_TIMEOUT_MS = 4000

type Geo = Pick<Geolocation, 'getCurrentPosition'>
type Acquired = { fix: Fix | null; miss: LocationMiss }
/**
 * 位置を取得する（watchPosition は使わない）。失敗は理由として返し、例外にしない。
 * BOXP-648 TD-01: 屋外・移動中のスマホは高精度測位が時間内に終わらないことがあるため、時間切れ・取得不可のときだけ
 * 低精度（端末が直近 FRESH_MS 以内に得た位置も可）で 1 回取り直す。拒否・非対応は取り直さない。
 */
export async function acquire(geo: Geo | undefined, now: () => number): Promise<Acquired> {
  if (!geo) return { fix: null, miss: 'unsupported' }
  const precise = await attempt(geo, now, { enableHighAccuracy: true, maximumAge: REUSE_MS, timeout: TIMEOUT_MS })
  if (precise.fix || (precise.miss !== 'timeout' && precise.miss !== 'unavailable')) return precise
  const coarse = await attempt(geo, now, {
    enableHighAccuracy: false,
    maximumAge: FRESH_MS,
    timeout: COARSE_TIMEOUT_MS,
  })
  return coarse.fix || coarse.miss === 'denied' ? coarse : precise
}

function attempt(geo: Geo, now: () => number, options: PositionOptions): Promise<Acquired> {
  return new Promise((resolve) => {
    let done = false
    const finish = (v: { fix: Fix | null; miss: LocationMiss }) => {
      if (done) return
      done = true
      clearTimeout(guard)
      resolve(v)
    }
    // 許可ダイアログが開いたまま放置されると timeout が効かないブラウザがあるため、送信を待たせすぎない上限を別に持つ。
    const guard = setTimeout(() => finish({ fix: null, miss: 'timeout' }), (options.timeout ?? TIMEOUT_MS) + 2000)
    try {
      geo.getCurrentPosition(
        (p) => {
          const fix = fixOf(p.coords, Number.isFinite(p.timestamp) ? p.timestamp : now())
          finish(fix ? { fix, miss: 'unavailable' } : { fix: null, miss: 'unavailable' })
        },
        (e) => finish({ fix: null, miss: missOf(e?.code) }),
        options,
      )
    } catch {
      finish({ fix: null, miss: 'unavailable' })
    }
  })
}

const clock = (t: number) =>
  new Intl.DateTimeFormat('ja-JP', { timeZone: 'Asia/Tokyo', hour: '2-digit', minute: '2-digit' }).format(t)
const meters = (m: number) => (m >= 1000 ? `約${round(m / 1000, 1)}km` : `約${m}m`)

/** 家の BFF が返す状態（座標は含まない）。 */
export type ShareView = {
  state: 'unset' | 'on' | 'off'
  capturedAt: number | null
  accuracy: number | null
  failure: { reason: LocationMiss; at: number } | null
}

/**
 * 画面を開いた時の、この端末の動き（決まり C・G）。参加中（合い札あり）なら共有 ON の間だけ測り、ON でなければ参加をやめる。
 * 旧設定 ON の端末は移行を求める（家の BFF が unset・ON かつ一度も明示 OFF していない時だけ引き継ぐ）。旧設定 OFF は何もしない。
 */
export function shareDecision(
  local: { token: string | null; legacy: boolean },
  view: Pick<ShareView, 'state'>,
): 'measure' | 'migrate' | 'forget' | 'idle' {
  if (local.token) return view.state === 'on' ? 'measure' : 'forget'
  if (!local.legacy) return 'idle'
  return view.state === 'off' ? 'forget' : 'migrate'
}

export function failureOf(miss: LocationMiss): LocationMiss {
  return miss
}

/** BOXP-1198 K2: 旧設定 ON の端末を引き継いだ時に 1 回だけ出すお知らせ（押す必要なし）。 */
export const SHARE_NOTICE =
  '位置の共有が新しくなりました。家の画面を開いている間に位置を更新し、最後の位置を 1 件だけ家に保存して、Even AI でも使います。止めるには設定で OFF にしてください。'

const ago = (ms: number) => {
  const minutes = Math.max(0, Math.floor(ms / 60_000))
  if (minutes < 1) return 'たった今'
  if (minutes < 60) return `${minutes}分前`
  if (minutes < 24 * 60) return `${Math.floor(minutes / 60)}時間前`
  return `${Math.floor(minutes / (24 * 60))}日前`
}
const MISS_TEXT: Record<LocationMiss, string> = {
  denied: '位置の利用がブラウザで許可されていません。ブラウザ（またはOS）のサイト設定で位置情報を許可してください。',
  unsupported: 'この端末・ブラウザでは位置情報を取得できません。',
  timeout: '位置を時間内に取得できませんでした。',
  unavailable: '位置を取得できませんでした。',
}
const recentFailure = (v: ShareView) =>
  v.failure && (v.capturedAt === null || v.failure.at > v.capturedAt) ? v.failure : null

/** 設定欄に出す状態文。座標の数値は画面に出さない（肩越しや画面共有で漏れないように）。 */
export function describeShare(participating: boolean, view: ShareView, now: number): string {
  if (!participating) return '位置を共有していません。コハコには位置を伝えません。'
  const failure = recentFailure(view)
  const tail = failure ? `直近の測位: ${MISS_TEXT[failure.reason]}` : ''
  if (view.capturedAt === null)
    return `この端末で位置の共有が ON です。家の画面を開いている間に位置を測ります（初回はブラウザの許可が必要です）。${tail}`
  const accuracy = view.accuracy ?? 0
  const where = `${clock(view.capturedAt)}取得（${ago(now - view.capturedAt)}）・精度${meters(accuracy)}${accuracy > 1000 ? '（おおまか）' : ''}`
  if (now - view.capturedAt <= FRESH_MS)
    return `位置を共有中: ${where}。家の画面を開いている間は 3 分ごとに更新し、最後の位置を 1 件だけ家に保存します。${tail}`
  return `最後に分かっている位置: ${where}。家の画面を開くと更新します（コハコには現在地と断定しないよう伝えます）。${tail}`
}

/** 入力欄の横に出す小さな表示（📍 + label、warn なら ⚠）。古い位置・直近の測位失敗は warn。 */
export function chipOf(view: ShareView, now: number): { label: string; warn: boolean } {
  const failure = recentFailure(view)
  if (view.capturedAt !== null)
    return { label: clock(view.capturedAt), warn: !!failure || now - view.capturedAt > FRESH_MS }
  if (failure?.reason === 'denied') return { label: '未許可', warn: true }
  if (failure?.reason === 'unsupported') return { label: '非対応', warn: true }
  if (failure) return { label: '取得失敗', warn: true }
  return { label: 'ON', warn: false }
}

/**
 * BOXP-648: 現場（見てきて）の依頼には位置を添えない。BFF の isVisitText（bff/src/visit.ts）と同じ言い回しで判定し、
 * ボタン・手入力・受理未確認の再送のどれでも同じ扱いにする（BFF 側でも捨てる）。
 */
export function isVisitText(text: string): boolean {
  const value = text
    .normalize('NFKC')
    .trim()
    .replace(/[。!]+$/u, '')
    .trim()
  return [
    'プラグイン',
    'プラグインして',
    '見てきて',
    '現場を見てきて',
    '自宅クラスタを見てきて',
    'クラスタを見てきて',
  ].includes(value)
}
