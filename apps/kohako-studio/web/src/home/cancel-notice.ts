/** BOXP-1389: 本人が録音を取り消した時の案内。2 秒で消す。順序の決まりは web/contract/cancel-notice-model（Lean）。 */
export const CANCEL_NOTICE_TEXT = '録音を取り消しました（音声は破棄しました）。'
const CANCEL_NOTICE_MS = 2000

export function createCancelNotice(deps: {
  read: () => string
  write: (text: string) => void
  setTimeout: (fn: () => void, ms: number) => number
  clearTimeout: (id: number) => void
}) {
  let timer: number | undefined
  /** 取消の案内が出ている時だけ消す。録音中・エラーなど、後から出た別の表示には触れない。 */
  function dismiss() {
    if (timer !== undefined) deps.clearTimeout(timer)
    timer = undefined
    if (deps.read() === CANCEL_NOTICE_TEXT) deps.write('')
  }
  function show() {
    // 前の取消の時間切れが、この案内を早く消さないようにする。
    if (timer !== undefined) deps.clearTimeout(timer)
    deps.write(CANCEL_NOTICE_TEXT)
    timer = deps.setTimeout(dismiss, CANCEL_NOTICE_MS)
  }
  return { show, dismiss }
}
