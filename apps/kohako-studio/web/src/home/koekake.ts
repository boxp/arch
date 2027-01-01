/**
 * BOXP-1568: 頼まれた時刻の声かけの画面側（仕様 vault Projects/kohako-home-koekake/spec.md 決まり 11〜13）。
 * 時刻・一度だけ・取消・停止は BFF が決める。ここは、割り込まない時だけ受け取り、出す直前に必ず確かめて 1 回だけ出す。
 */
type Call = (path: string, init?: RequestInit) => Promise<{ status: number; data: Record<string, unknown> | null }>
const POLL_MS = 20_000
/** 受け取った後に、空くのを待つ長さ。BFF の SHOW_MS と同じ。 */
const HELD_MS = 10 * 60_000
/** 決まり 12: 出した文を画面から消すまで。 */
const KEEP_MS = 60 * 60_000
const post = (id: string): RequestInit => ({
  method: 'POST',
  headers: { 'content-type': 'application/json' },
  body: JSON.stringify({ id }),
})

export function initKoekake(opts: {
  call: Call
  /** 会話中・読み上げ中・承認待ち・録音中・ふれあい中・送信待ち・お知らせ表示中・入力中のどれでもない。 */
  free: () => boolean
  /** quiet なら文字だけ（読み上げない）。 */
  show: (id: string, text: string, quiet: boolean) => void
  forget: (id: string) => void
}) {
  let running = false
  let held: { id: string; text: string; until: number } | null = null
  const free = () => !document.hidden && opts.free()
  const poll = async () => {
    if (running || !free()) return
    running = true
    try {
      if (!held) {
        const { status, data } = await opts.call('koekake')
        const ready = status === 200 ? (data?.ready as { id?: unknown } | null | undefined) : null
        if (typeof ready?.id !== 'string' || !free()) return
        const claimed = await opts.call('koekake/claim', post(ready.id))
        const got = claimed.status === 200 ? (claimed.data?.koekake as { text?: unknown } | null | undefined) : null
        if (typeof got?.text !== 'string') return
        held = { id: ready.id, text: got.text, until: Date.now() + HELD_MS }
      }
      if (Date.now() >= held.until) {
        held = null
        return
      }
      // 受け取る間に本人が動き始めたら、空いてから次の見回りで出す。
      if (!free()) return
      const { id, text } = held
      const { status, data } = await opts.call('koekake/confirm', post(id))
      if (status !== 200) return
      // 通るのは一度だけ。だめなら（取消・静かな時間・会話中など）もう出さない。
      held = null
      if (data?.ok !== true) return
      // BFF は「出した」と記録済み。返事を待つ間に隠れた・本人が動き始めた時は、文字だけを残す。
      opts.show(id, text, !free())
      window.setTimeout(() => opts.forget(id), KEEP_MS)
    } catch {
      /* 次の見回りで見直す */
    } finally {
      running = false
    }
  }
  window.setInterval(() => void poll(), POLL_MS)
  document.addEventListener('visibilitychange', () => void poll())
  return { poll }
}
