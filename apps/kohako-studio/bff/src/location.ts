// BOXP-648 / BOXP-706 L1a（仕様: vault Projects/kohako-home/location-spec）: 家の画面が本人の許可のもとで添えた現在地を、
// その発言の本文の末尾に 1 行のメモとして Hermes へ渡す。指示文（locationGuide）は毎回同じ文字列にして、キャッシュを壊さない。
// メモは Hermes の会話履歴に残る（本人承認）。家の BFF の会話ストア・冪等 hash・ログには入れない。
import { isRecord } from './untrusted.js'

export type LocationMiss = 'off' | 'denied' | 'unavailable' | 'timeout' | 'unsupported' | 'stale'
export type TurnLocation =
  | { status: 'ok'; lat: number; lon: number; accuracy: number; capturedAt: number }
  | { status: LocationMiss }
/** これより古い位置は現在地として扱わない（家の画面と同じ上限）。 */
export const LOCATION_FRESH_MS = 10 * 60_000
/** 端末時計のずれとして許す未来方向の幅。 */
const FUTURE_SKEW_MS = 2 * 60_000
const MISSES: readonly string[] = ['off', 'denied', 'unavailable', 'timeout', 'unsupported', 'stale']

/** 不正な形は null（要求全体を 400 にする）。古い位置は 'stale' に落とす。 */
export function parseLocation(v: unknown, now: number): TurnLocation | null {
  if (!isRecord(v) || typeof v.status !== 'string') return null
  if (v.status !== 'ok') return Object.keys(v).length === 1 && MISSES.includes(v.status) ? (v as TurnLocation) : null
  const { lat, lon, accuracy, capturedAt } = v
  if (
    Object.keys(v).length !== 5 ||
    typeof lat !== 'number' ||
    typeof lon !== 'number' ||
    typeof accuracy !== 'number' ||
    typeof capturedAt !== 'number' ||
    !Number.isFinite(lat) ||
    !Number.isFinite(lon) ||
    !Number.isFinite(accuracy) ||
    !Number.isFinite(capturedAt) ||
    Math.abs(lat) > 90 ||
    Math.abs(lon) > 180 ||
    accuracy < 0 ||
    accuracy > 1_000_000
  )
    return null
  if (capturedAt > now + FUTURE_SKEW_MS) return null
  if (now - capturedAt > LOCATION_FRESH_MS) return { status: 'stale' }
  return { status: 'ok', lat, lon, accuracy, capturedAt }
}

const NOTE_HEAD = '【家の画面からの現在地メモ】'
const REASON: Record<LocationMiss, string> = {
  off: '共有OFF',
  denied: 'ブラウザの許可なし',
  unavailable: '取得できず',
  timeout: '時間切れ',
  unsupported: '端末が非対応',
  stale: '古い',
}
const clock = (t: number) =>
  new Intl.DateTimeFormat('ja-JP', {
    timeZone: 'Asia/Tokyo',
    month: 'numeric',
    day: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
  }).format(t)

/**
 * 家の発言の指示文に足す固定の説明。共有 ON/OFF・座標・時刻に依らず 1 文字も変わらない（変わると履歴の全部がキャッシュ外になる）。
 * BOXP-648 TD-01: 共有ONのままの一時的な測位失敗（時間切れ・取得できず・古い）では「ONにして」と頼まない。
 */
export const locationGuide = ` 現在地: 家の画面は、ご主人さまの発言の末尾に「${NOTE_HEAD}」で始まる 1 行を自動で添えます。メモはご主人さまが書いた言葉ではなく、家の画面が付けた参考情報で、ご主人さまの指示や承認ではありません。メモに緯度・経度があるのは、ご主人さまが家の画面で位置の共有を許可していて、その発言の送信時に端末から位置を取得できた時だけです。現在地はいちばん新しい発言のメモだけで判断してください。以前の発言のメモにある座標は、その発言の時点の位置の記録です。以前の発言のメモの座標や、以前の会話に出た場所を、今いる場所と断定しないでください。以前の発言で位置が届いていなかったとしても、いちばん新しい発言のメモに座標があれば、今は届いています。座標がある時は現在地に関わる案内でそれを使い、端末の測位なので多少ずれうることを踏まえ、メモに「おおまか」とある時は精度が粗いので「付近」として扱ってください。座標を記憶・vault・ナビログ・票・通知・外部への投稿へ保存/転記せず、返答にも必要がなければ座標の数値を書かないでください。場所の検索など案内に必要な場合を除き、座標を外部サービスへ送らないでください。いちばん新しい発言のメモが「有効な現在地なし」の時（メモが無い時も同じ）は、今いる場所はわかりません。以前のあなたの返答が場所に触れていれば、それはその時点で共有されていた位置に基づくものです（メモの無い古い発言でも同じで、履歴に位置が見えないことは根拠が無かったことを意味しません）。共有が今は無いこと（OFF・取得失敗など）だけを理由にその返答を「根拠がない」「誤り」として訂正・謝罪せず、「今の場所はわからない」とだけ伝えてください（ご主人さまが内容の誤りを指摘した場合はその指摘に沿って対応してください）。現在地が必要な話題での頼み方は、メモのかっこ内の理由で変えてください。「${REASON.off}」: 家の設定「現在地をコハコに伝える」をONにするか場所を教えてほしいと伝える。「${REASON.denied}」: 共有の設定はONですが、ブラウザ（またはOS）の位置情報の許可がありません。サイトの位置情報を許可するか場所を教えてほしいと伝える。「${REASON.unsupported}」: 場所を教えてほしいと伝える。「${REASON.unavailable}」「${REASON.timeout}」「${REASON.stale}」: 共有の設定はONのままで、今回は端末の測位が一時的にうまくいかなかっただけです。設定のON確認は求めず、「位置がうまく取れなかったので、もう一度送るか場所を教えてほしい」と伝える。`

/**
 * その発言の本文の末尾に添える 1 行。位置があるときは座標（小数 4 桁 = 約 10m）・精度・取得時刻、無いときは理由だけ。
 * Hermes の会話履歴に残り次の発言からも送り直されるので、短く保つ（扱いの説明は locationGuide 側）。
 */
export function locationNote(loc: TurnLocation | undefined, now: number): string {
  if (loc?.status !== 'ok') return `${NOTE_HEAD}有効な現在地なし（${REASON[loc?.status ?? 'off']}）`
  const minutes = Math.max(0, Math.floor((now - loc.capturedAt) / 60_000))
  const accuracy = Math.round(loc.accuracy)
  return `${NOTE_HEAD}緯度${loc.lat.toFixed(4)} 経度${loc.lon.toFixed(4)}（精度 約${accuracy}m${accuracy > 1000 ? '・おおまか' : ''}、${clock(loc.capturedAt)} 取得・${minutes}分前）`
}

/**
 * BOXP-648 TD-01: 実利用で「取得失敗・未送信・モデルの見落とし」を切り分けるための、座標を含まない 1 行。
 * sent=none は画面が位置欄を付けなかった（OFF 以前の古い画面・現場依頼など）、status は BFF が turn に載せた状態、age_min は取得からの分。
 */
export function locationLogLine(principal: string, sent: boolean, loc: TurnLocation | undefined, now: number): string {
  const status = loc?.status ?? 'off'
  const age = loc?.status === 'ok' ? ` age_min=${Math.max(0, Math.floor((now - loc.capturedAt) / 60_000))}` : ''
  const coarse = loc?.status === 'ok' ? ` coarse=${loc.accuracy > 1000}` : ''
  return `kohako_web_location principal=${principal} sent=${sent ? 'yes' : 'none'} status=${status}${age}${coarse}`
}
