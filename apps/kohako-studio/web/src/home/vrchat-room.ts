/**
 * BOXP-1403: VRChat の部屋の試用欄（home.html?vrchat=1 だけ）。仕様 vault Projects/kohako-home/vrchat-room-spec.md。
 * 模擬の場面を選ぶ・接触の受信を始める／止めるの操作と、いまの状態の表示だけ。見えるかどうか・会話へ添える文は BFF が決める。
 */
type Call = (path: string, init?: RequestInit) => Promise<{ status: number; data: Record<string, unknown> | null }>
const POLL_MS = 3000
const object = (x: unknown): x is Record<string, unknown> => !!x && typeof x === 'object' && !Array.isArray(x)
const count = (x: unknown) => (typeof x === 'number' && Number.isSafeInteger(x) && x >= 0 ? x : 0)
const clock = (t: number) => new Date(t).toLocaleTimeString('ja-JP')

export type RoomView = {
  contact: {
    state: 'off' | 'starting' | 'on' | 'unavailable'
    until?: number
    touches: number
    lastTouchAt?: number
    other: number
    dropped: number
  }
  mock: { scene: string; seen: string[] } | null
  scenes: { id: string; label: string }[]
}
/** 応答の形が違えば null（操作を出さない）。 */
export function validateRoomView(x: unknown): RoomView | null {
  if (!object(x) || !object(x.contact) || !Array.isArray(x.scenes)) return null
  const { contact: c, mock: m } = x
  const state = (['off', 'starting', 'on', 'unavailable'] as const).find((s) => s === c.state)
  if (!state) return null
  const scenes = x.scenes.flatMap((s: unknown) =>
    object(s) && typeof s.id === 'string' && typeof s.label === 'string' ? [{ id: s.id, label: s.label }] : [],
  )
  return {
    contact: {
      state,
      ...(typeof c.until === 'number' ? { until: c.until } : {}),
      ...(typeof c.lastTouchAt === 'number' ? { lastTouchAt: c.lastTouchAt } : {}),
      touches: count(c.touches),
      other: count(c.other),
      dropped: count(c.dropped),
    },
    mock:
      object(m) && typeof m.scene === 'string' && Array.isArray(m.seen)
        ? { scene: m.scene, seen: m.seen.filter((s): s is string => typeof s === 'string') }
        : null,
    scenes,
  }
}
export function contactText(c: RoomView['contact']): string {
  if (c.state === 'unavailable') return '接触の受信: まだ使えません（受け口の設定がありません）。'
  if (c.state === 'off') return '接触の受信: 止まっています。'
  if (c.state === 'starting') return '接触の受信: 準備しています…'
  const arrived = c.touches
    ? `接触 ${c.touches} 回（最後は ${clock(c.lastTouchAt ?? 0)}）`
    : c.other
      ? 'VRChatの信号は届いていますが、接触はまだです'
      : 'まだ何も届いていません'
  const rest = c.other || c.dropped ? `。ほかの信号 ${c.other + c.dropped} 件は中身を残さず捨てました` : ''
  return `● 接触を受信中: ${arrived}${rest}。${c.until ? `${clock(c.until)} に自動で止まります。` : ''}`
}
export const sightText = (m: RoomView['mock']) =>
  m
    ? `● 模擬の場面を使用中。コハコから見えている物: ${m.seen.join('、') || 'なし'}`
    : '模擬の場面: 使っていません（いつもの会話です）。'

export function initVrchatRoom(opts: { call: Call; root: HTMLElement }) {
  const { root } = opts
  const line = () => {
    const p = document.createElement('p')
    p.className = 'note'
    p.setAttribute('role', 'status')
    return p
  }
  const button = (text: string, className: string, act: () => void) => {
    const b = document.createElement('button')
    b.type = 'button'
    b.className = className
    b.textContent = text
    b.addEventListener('click', act)
    return b
  }
  const title = document.createElement('strong'),
    sight = line(),
    contact = line(),
    note = line(),
    label = document.createElement('label'),
    select = document.createElement('select')
  title.textContent = 'VRChatの部屋（試用）'
  label.append('場面 ', select)
  note.setAttribute('role', 'alert')
  note.hidden = true
  let busy = false,
    turn = 0,
    stopped = 0
  const post = async (action: string, body: unknown) => {
    if (busy && action !== 'stop') return
    busy = true
    const mine = ++turn
    note.hidden = true
    if (action === 'stop') stopped = mine
    if (action === 'start') {
      // 答えを待つ間も止められるようにする。
      contact.textContent = contactText({ state: 'starting', touches: 0, other: 0, dropped: 0 })
      start.hidden = true
      stop.hidden = false
    }
    try {
      const r = await opts.call(`vrchat-room/${action}`, {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify(body),
      })
      if (r.status !== 200) throw Error()
      if (mine === turn) render(validateRoomView(r.data))
    } catch {
      note.textContent = '操作できませんでした。もう一度押してください。'
      note.hidden = false
    } finally {
      busy = false
    }
    // 「止める」より後に「始める」が通ったかもしれないので、もう一度止める。
    if (action === 'start' && stopped > mine) await post('stop', {})
  }
  const use = button('この場面にする', 'secondary', () => void post('mock', { scene: select.value })),
    clear = button('場面をやめる', 'danger', () => void post('mock', { scene: null })),
    start = button('接触の受信を始める', 'secondary', () => void post('start', {})),
    stop = button('■ 受信を止める', 'danger', () => void post('stop', {}))
  const render = (v: RoomView | null) => {
    if (!v) {
      sight.textContent = '試用の状態を読めませんでした。'
      contact.hidden = true
      for (const b of [use, clear, start, stop]) b.hidden = true
      return
    }
    if (select.options.length !== v.scenes.length)
      select.replaceChildren(
        ...v.scenes.map((s) => {
          const o = document.createElement('option')
          o.value = s.id
          o.textContent = s.label
          return o
        }),
      )
    sight.textContent = sightText(v.mock)
    contact.textContent = contactText(v.contact)
    contact.hidden = false
    use.hidden = false
    clear.hidden = !v.mock
    start.hidden = v.contact.state !== 'off'
    stop.hidden = v.contact.state !== 'on' && v.contact.state !== 'starting'
  }
  const refresh = async () => {
    if (busy || document.hidden) return
    const mine = turn
    try {
      const { status, data } = await opts.call('vrchat-room')
      // 操作の後に、操作の前の状態で上書きしない。
      if (mine === turn && !busy) render(status === 200 ? validateRoomView(data) : null)
    } catch {
      if (mine === turn && !busy) render(null)
    }
  }
  root.replaceChildren(title, sight, label, use, clear, contact, start, stop, note)
  root.hidden = false
  render(null)
  void refresh()
  window.setInterval(() => void refresh(), POLL_MS)
  return { refresh }
}
