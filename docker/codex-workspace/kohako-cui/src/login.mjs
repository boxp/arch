// 本人のログイン。Cloudflare Access の端末用ログイン（cloudflared の token/transfer.go と同じ手順）を使う。
// 本人が PC やスマホのブラウザで通すと、この起動だけの鍵で封をした 24 時間の証明が届く。
// 証明はこのモジュールの変数だけに置く。ファイル・ログ・画面用の state には入れない。
import nacl from 'tweetnacl'

export const ORIGIN = 'https://kohako-home.b0xp.io'
export const STORE = 'https://login.cloudflareaccess.org/'
const WAIT_MS = 10 * 60_000
const b64url = (bytes) => Buffer.from(bytes).toString('base64').replace(/\+/g, '-').replace(/\//g, '_')
const bytes = (text) => new Uint8Array(Buffer.from(text, 'base64'))

function claims(token) {
  try {
    return JSON.parse(Buffer.from(token.split('.')[1], 'base64').toString('utf8'))
  } catch {
    return {}
  }
}

export function createLogin({ origin = ORIGIN, store = STORE, fetch: fetcher = fetch, now = Date.now, sleep = (ms) => new Promise((r) => setTimeout(r, ms)), open = () => {}, onChange = () => {} }) {
  let state = { phase: 'out' }, token = null, expires = 0, run = null
  const set = (next) => {
    state = next
    onChange()
  }

  /** 応答が無い時は null。signal はやり直し・取り消しで止めるため。 */
  async function get(url, signal, timeoutMs = 20_000) {
    const stop = new AbortController()
    const abort = () => stop.abort()
    const timer = setTimeout(abort, timeoutMs)
    signal.addEventListener('abort', abort, { once: true })
    try {
      const res = await fetcher(url, { redirect: 'manual', signal: stop.signal })
      return { status: res.status, headers: res.headers, text: await res.text() }
    } catch {
      return null
    } finally {
      clearTimeout(timer)
      signal.removeEventListener('abort', abort)
    }
  }

  async function login(signal) {
    const deadline = now() + WAIT_MS
    const alive = () => !signal.aborted && now() < deadline
    const retry = async (url, ok) => {
      while (alive()) {
        const res = await get(url, signal)
        if (res && ok(res)) return res
        if (!signal.aborted) set({ phase: 'preparing', offline: !res })
        await sleep(3000)
      }
      return null
    }
    // 家の入口がログイン画面へ転送する時の kid が、この家の AUD。
    const kid = (res) => /[?&]kid=([0-9a-f]{64})(&|$)/.exec(res.headers.get('location') ?? '')?.[1]
    const gate = await retry(`${origin}/kohako/api/v1/me`, kid)
    if (!gate) return false
    const aud = kid(gate)
    const pair = nacl.box.keyPair(), key = b64url(pair.publicKey)
    const back = new URLSearchParams({ aud, token: key })
    const cli = `${origin}/cdn-cgi/access/cli?${new URLSearchParams({ aud, edge_token_transfer: 'true', redirect_url: `${origin}?${back}`, send_org_token: 'true', token: key })}`
    // この入口は短い URL へ転送するだけなので、先に読んで短い方を出す（QR が小さい画面に入る）。家の外へ向く時は使わない。
    const next = (await get(cli, signal))?.headers.get('location') ?? ''
    if (!alive()) return false
    const url = next.startsWith(`${origin}/?`) ? next : cli
    set({ phase: 'waiting', url })
    open(url)
    while (alive()) {
      // 通すまで 50 秒ほど応答を保留し、404 を返す口。
      const res = await get(`${store}transfer/${key}`, signal, 90_000)
      if (signal.aborted) return false
      if (res?.status !== 200) {
        await sleep(res && res.status < 500 ? 1000 : 3000)
        continue
      }
      const sealed = bytes(res.text), sender = bytes(res.headers.get('service-public-key') ?? '')
      const opened = sealed.length > 24 && sender.length === 32 && nacl.box.open(sealed.subarray(24), sealed.subarray(0, 24), sender, pair.secretKey)
      if (!opened) return false
      // 一緒に届く組織用の証明（org_token）は使わず、残さない。
      const app = claims('.' + Buffer.from(opened).toString('base64')).app_token
      const { aud: audience, exp } = claims(String(app))
      if (![audience].flat().includes(aud) || !(exp * 1000 > now())) return false
      token = app
      expires = exp * 1000
      return true
    }
    return false
  }

  const api = {
    /** {phase: 'out' | 'preparing' | 'waiting' | 'in' | 'failed', url?, offline?} */
    get state() {
      return state
    },
    headers: async () => (token && now() < expires ? { 'cf-access-token': token } : null),
    /** ログインを始める。前の続きがあれば止める。通ったら true。 */
    async start() {
      run?.abort()
      const mine = new AbortController()
      run = mine
      set({ phase: 'preparing' })
      const ok = await login(mine.signal).catch(() => false)
      if (run !== mine) return false
      run = null
      set({ phase: ok ? 'in' : 'failed' })
      return ok
    },
    cancel() {
      run?.abort()
      run = null
      set({ phase: 'out' })
    },
  }
  return api
}
