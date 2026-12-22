// BOXP-1327: 1 つの発言の読み上げの終わり方（仕様 vault Projects/kohako-home/read-aloud-skip-spec.md）。
// 自然に読み終えた時と「読み上げをスキップ」は同じ finish を通し、次の発言への進み方を分けない。
import type { HoldReason } from './queue'

/** 前に押してからこの時間内にもう一度押したら、同じ操作の連打とみなす。 */
const REPEAT_MS = 500

export function createSpeechTurn(deps: {
  speaking(): boolean
  /** 再生と合成を打ち切る（遅れて届く結果も鳴らさない）。 */
  silence(): void
  /** 残りの区切りと「続きから読む」を消す。 */
  clear(): void
  queue: { readonly held: HoldReason | null; resume(): void }
  done(): void
  now?(): number
}) {
  const now = deps.now ?? (() => performance.now())
  let pressed = Number.NEGATIVE_INFINITY
  /** 読み終えた。読み上げの途中で保留にした送信待ちは自動送信へ戻す（ほかの理由の保留は残す）。 */
  function finish() {
    deps.clear()
    if (deps.queue.held === 'speech') deps.queue.resume()
    if (deps.speaking()) deps.done()
  }
  /** 今の発言の残りの音だけを飛ばす。読み上げていない時（読み終わりとの重なり）と、連打の 2 回目以降（もう次の発言を読み始めていることがある）は何もしない。 */
  function skip() {
    const at = now(),
      repeated = at - pressed < REPEAT_MS
    pressed = at
    if (repeated || !deps.speaking()) return
    deps.silence()
    finish()
  }
  return { finish, skip }
}
