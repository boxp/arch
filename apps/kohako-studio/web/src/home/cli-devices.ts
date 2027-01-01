// BOXP-1557: 家の画面の設定にある「登録した端末」の欄。QR なしで kohako CLI を開ける端末の一覧と、1 台ずつの失効。
// 仕様: vault Projects/is01/kohako-cui-trusted-device.md「失効と期限」。
type Call = (path: string, init?: RequestInit) => Promise<{ status: number; data: Record<string, unknown> | null }>
type Device = { id: string; name: string; createdAt: number; usedAt?: number; expiresAt: number }
const object = (x: unknown): x is Record<string, unknown> => !!x && typeof x === 'object' && !Array.isArray(x)

/** 1 台でも読めなければ全体を null にする。読めない端末を黙って省くと、失効が要る端末に気づけない。 */
function readDevices(data: unknown): Device[] | null {
  if (!object(data) || !Array.isArray(data.items)) return null
  const devices: Device[] = []
  for (const d of data.items) {
    if (!object(d) || typeof d.id !== 'string' || !/^[0-9a-f]{16}$/.test(d.id) || typeof d.name !== 'string')
      return null
    const createdAt = Date.parse(String(d.createdAt)),
      expiresAt = Date.parse(String(d.expiresAt)),
      usedAt = Date.parse(String(d.usedAt))
    if (Number.isNaN(createdAt) || Number.isNaN(expiresAt)) return null
    devices.push({ id: d.id, name: d.name, createdAt, expiresAt, ...(Number.isNaN(usedAt) ? {} : { usedAt }) })
  }
  return devices
}
const UNREAD = '一覧を読めませんでした。設定を開き直してください。'
const date = (t: number) => new Date(t).toLocaleDateString('ja-JP', { timeZone: 'Asia/Tokyo' })

export function initCliDevices({
  call,
  root,
  confirmFn = (m: string) => confirm(m),
}: {
  call: Call
  root: HTMLElement
  confirmFn?: (m: string) => boolean
}) {
  const list = root.querySelector<HTMLElement>('[data-devices-list]'),
    message = root.querySelector<HTMLElement>('[role=status]')
  const say = (t: string) => {
    if (message) message.textContent = t
  }
  const ask = (path: string, init?: RequestInit) => call(path, init).catch(() => ({ status: 0, data: null }))

  async function revoke({ id, name }: Device) {
    if (!confirmFn(`「${name}」を失効しますか？ この端末は、QR で入り直すまで使えなくなります。`)) return
    const { status, data } = await ask(`cli-devices/${id}/revoke`, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: '{}',
    })
    const left = await refresh()
    // 家がこの機能を止めた直後（欄を隠す時）でも、失効できたかは見せる。
    root.hidden = false
    const result =
      status === 200
        ? `「${name}」を失効しました。`
        : data?.error === 'unknown_device' || (left && !left.some((d) => d.id === id))
          ? `「${name}」は、もう登録されていません。`
          : `「${name}」を失効できませんでした。${left ? 'もう一度押してください。' : ''}`
    say(result + (left ? '' : UNREAD))
  }
  const row = (d: Device) => {
    const li = document.createElement('li'),
      name = document.createElement('b'),
      facts = document.createElement('small'),
      button = document.createElement('button')
    name.textContent = d.name
    facts.textContent = `登録 ${date(d.createdAt)}・${d.usedAt === undefined ? 'まだ使っていません' : `最後に使った日 ${date(d.usedAt)}`}・期限 ${date(d.expiresAt)}`
    button.type = 'button'
    button.className = 'secondary'
    button.textContent = '失効'
    button.setAttribute('aria-label', `${d.name} を失効`)
    button.addEventListener('click', () => void revoke(d))
    li.append(name, facts, button)
    return li
  }

  let latest = 0,
    newest: Promise<Device[] | null>
  /** 設定を開いた時と、失効した後に読む。読めなければ null。 */
  const refresh = () => {
    newest = read(++latest)
    return newest
  }
  async function read(mine: number): Promise<Device[] | null> {
    const { status, data } = await ask('cli-devices')
    // 後から読み直していれば、古い答えは使わず、新しい方の結果を待つ（失効した端末を一覧へ戻さない）。
    if (mine !== latest) return newest
    // 用意の無い家（合い鍵が未設定・前の版の BFF）では出さない。
    root.hidden = status === 404 || data?.error === 'cli_devices_disabled'
    const devices = status === 200 ? readDevices(data) : null
    list?.replaceChildren(...(devices ?? []).map(row))
    say(
      !devices
        ? UNREAD
        : devices.length
          ? ''
          : '登録した端末はありません。kohako CLI で QR ログインした後に ^G を押すと登録できます。',
    )
    return devices
  }
  return { refresh }
}
