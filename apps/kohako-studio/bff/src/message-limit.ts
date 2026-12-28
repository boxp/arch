// 家の本人の会話と通知への自由返信。JSON.stringify は制御文字を最大 6 バイトで表す。
// 本文以外（添付 ID 30 件、受付番号など）のため従来の通知枠も確保する。
const HOME_TEXT_LIMIT = 100_000
export const HOME_JSON_BYTES = HOME_TEXT_LIMIT * 6 + 16_384
export function fitsHomeText(text: string): boolean {
  if (text.length <= HOME_TEXT_LIMIT) return true
  if (text.length > 2 * HOME_TEXT_LIMIT) return false
  let count = 0
  for (const _char of text) if (++count > HOME_TEXT_LIMIT) return false
  return true
}
