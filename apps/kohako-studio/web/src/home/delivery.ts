/**
 * BOXP-811: Hermes の一時不通の間、家の発言がどの段階にあるかの言い方と、確認できずに終わった時の言い方。
 * 仕様: vault Projects/kohako-home/delivery-recovery-spec.md
 */
export type Delivery = { phase: 'reconnecting' | 'confirming'; since: number; attempts: number }
/** 依頼の照会（GET requests/{id}）の delivery を検証して取り出す。形が違えば null。 */
export function parseDelivery(data: Record<string, unknown> | null): Delivery | null {
  const d = data?.delivery
  if (!d || typeof d !== 'object' || Array.isArray(d)) return null
  const x = d as Record<string, unknown>
  if (x.phase !== 'reconnecting' && x.phase !== 'confirming') return null
  if (typeof x.since !== 'number' || typeof x.attempts !== 'number') return null
  return { phase: x.phase, since: x.since, attempts: x.attempts }
}
/** 待ち中の表示。 */
export function deliveryLabel(d: Delivery): string {
  return d.phase === 'reconnecting'
    ? '再接続待ち（まだ届いていません。つながり次第送ります）'
    : '受付確認中（同じ発言として照合しています。二重には実行しません）'
}
/** 照合できずに終わった依頼の表示。照合と関係の無い終わり方なら null。 */
export function deliveryEndText(data: Record<string, unknown> | null): string | null {
  if (data?.error === 'delivery_unconfirmed') return 'コハコに届いたか確認できませんでした。発言は残っています。'
  if (data?.error === 'hermes_unavailable') return 'コハコにつながらず、送っていません。発言は残っています。'
  if (data?.error === 'delivery_conflict') return '同じ発言の照合で食い違いがあり、届いたか確認できませんでした。'
  return null
}
/** 「同じ発言で再確認」を出してよいか（BFF が retryable と言った時だけ。新しい発言としては送らない）。 */
export function canRedeliver(data: Record<string, unknown> | null): boolean {
  return data?.retryable === true
}
/**
 * 「同じ発言で再確認」を出す場面。BFF が retryable と言った時だけで、
 * 待ち中（delivery あり。押すと待ち時間を切り上げて照合する）・確認できずに終わった・未送信のまま取り消した時。
 */
export function redeliverOffered(state: string, data: Record<string, unknown> | null): boolean {
  if (!canRedeliver(data)) return false
  if (state === 'thinking') return parseDelivery(data) !== null
  return state === 'failed' || state === 'stopped'
}
/** 再読み込み後も「同じ発言で再確認」を戻すための控え（本文は持たない。照合し直せるかは BFF が決める）。 */
export type Redeliverable = { requestId: string; expiresAt: number }
const REQUEST_ID = /^[A-Za-z0-9-]{8,64}$/
export function parseRedeliverable(raw: string | null, now: number): Redeliverable | null {
  try {
    const v = JSON.parse(raw ?? 'null')
    return v &&
      typeof v.requestId === 'string' &&
      REQUEST_ID.test(v.requestId) &&
      typeof v.expiresAt === 'number' &&
      v.expiresAt > now
      ? { requestId: v.requestId, expiresAt: v.expiresAt }
      : null
  } catch {
    return null
  }
}
export const STOPPED_REDELIVER_TEXT = '送る前に取り消しました。発言は残っていて、同じ発言で再確認できます。'
/**
 * 再読み込み後、控えの依頼を照会した結果から再確認ボタンを戻すか。
 * 終わっていて retryable なら戻す。一時的な失敗・認証切れは控えを残し、それ以外は控えを消す。
 */
export function restoredRedeliver(
  status: number,
  data: Record<string, unknown> | null,
): { state: 'failed' | 'stopped'; text: string } | 'keep' | 'drop' {
  if (status === 401 || status === 403 || status === 408 || status === 429 || status >= 500) return 'keep'
  if (status !== 200 || !data) return 'drop'
  const state =
    data.status === 'failed' && data.error === 'cancelled'
      ? 'stopped'
      : data.status === 'pending' || data.status === 'done' || data.status === 'approval'
        ? ''
        : 'failed'
  if (!state || !redeliverOffered(state, data)) return 'drop'
  return {
    state,
    text:
      state === 'stopped' ? STOPPED_REDELIVER_TEXT : (deliveryEndText(data) ?? '処理の結果を確認できませんでした。'),
  }
}
