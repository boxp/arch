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
