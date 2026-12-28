/**
 * BOXP-1326: 家のコハコが自分から話しかける試行の画面側（仕様 vault Projects/kohako-home-proactive-talk/spec.md 決まり 10・12・15）。
 * いつ出してよいか・1 日 1 回・停止は BFF が決める。ここは、割り込まない時だけ受け取りに行き、1 回だけ出す。
 */
type Call = (path: string, init?: RequestInit) => Promise<{ status: number; data: Record<string, unknown> | null }>
const POLL_MS = 60_000
/** 開いた直後は、お知らせの案内と重ならないよう少し待つ。 */
const FIRST_MS = 10_000
/** 受け取った直後に本人が動き始めた時、空くのを待つ長さ。 */
const OWED_MS = 10 * 60_000
const post = (body: unknown): RequestInit => ({
  method: 'POST',
  headers: { 'content-type': 'application/json' },
  body: JSON.stringify(body),
})

export function initTalk(opts: {
  call: Call
  /** 会話中・読み上げ中・承認待ち・録音中・ふれあい中・送信待ち・お知らせ表示中・入力中のどれでもない。 */
  free: () => boolean
  /** 本人の最後の発言が変わったかを見る印。 */
  spoken: () => unknown
  show: (text: string) => void
}) {
  let running = false
  let owed: { id: string; text: string; until: number; spoken: unknown } | null = null
  const free = () => !document.hidden && opts.free()
  const poll = async () => {
    if (running || !free()) return
    running = true
    try {
      if (owed) {
        const { id, text, until, spoken } = owed
        // 待つ間に本人が話したら、古い話は出さない。
        const stale = () => Date.now() >= until || spoken !== opts.spoken()
        if (stale()) {
          owed = null
          return
        }
        // 待つ間に別の画面で止めた・静かな時間に入ったなどは BFF が知っている。確かめられなければ次の見回りで見直す。
        const { status, data } = await opts.call('talk/confirm', post({ id }))
        if (status !== 200) return
        if (data?.ok !== true || stale()) owed = null
        else if (free()) {
          owed = null
          opts.show(text)
        }
        return
      }
      const { status, data } = await opts.call('talk')
      const ready = status === 200 ? (data?.ready as { id?: unknown } | null | undefined) : null
      if (typeof ready?.id !== 'string' || !free()) return
      const spoken = opts.spoken()
      const claimed = await opts.call('talk/claim', post({ id: ready.id }))
      const talk = claimed.status === 200 ? (claimed.data?.talk as { text?: unknown } | null | undefined) : null
      if (typeof talk?.text !== 'string') return
      if (free() && spoken === opts.spoken()) opts.show(talk.text)
      else owed = { id: ready.id, text: talk.text, until: Date.now() + OWED_MS, spoken }
    } catch {
      /* 次の見回りで見直す */
    } finally {
      running = false
    }
  }
  window.setTimeout(() => void poll(), FIRST_MS)
  window.setInterval(() => void poll(), POLL_MS)
  return {
    poll,
    /** 「もう話しかけないで」。止められたら true。 */
    stop: async () => {
      try {
        return (await opts.call('talk/stop', post({}))).status === 200
      } catch {
        return false
      }
    },
  }
}
