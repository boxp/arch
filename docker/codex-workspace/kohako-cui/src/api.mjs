// 家の BFF を呼ぶ。応答の本文・証明をログにもファイルにも書かない。
import { readFile } from 'node:fs/promises'
import { withDeadline } from './deadline.mjs'

export const VERIFY_BASE = 'http://kohako-studio.kohako-studio.svc.cluster.local/kohako/api/v1/'
export const VERIFY_TOKEN = '/var/run/secrets/kohako-bff-verifier/token'

/** 検証用の身元。token は入れ替わるので毎回読む。 */
export const verifierHeaders = (file = VERIFY_TOKEN) => async () => ({
  authorization: `Bearer ${(await readFile(file, 'utf8')).trim()}`,
})

// Access のログイン画面への転送。本文は途中で止まることがあるので、読まずに閉じる。
const movedToLogin = (res) => {
  if (res.status < 300 || res.status >= 400) return false
  res.body?.cancel().catch(() => {})
  return true
}

/** device: 登録した端末（device.mjs）。QR のログインが無い時だけ使う。 */
export function createApi({ base, headers, device, timeoutMs = 20_000, downloadMs = 600_000, fetch: fetcher = fetch }) {
  /** forget() のたびに進める。 */
  let era = 0
  /** 1 回分。転送は「ログイン切れ」。late: 登録を失う前に聞いた答えも渡す。 */
  const ask = async (url, init, late) => {
    const asked = era
    const { res, raw } = await withDeadline(timeoutMs, async (signal) => {
      const res = await fetcher(url, { ...init, redirect: 'manual', signal })
      return { res, raw: movedToLogin(res) ? null : await res.text() }
    })
    if (asked !== era && !late) return { status: 0, body: {} }
    if (raw === null) return { status: 401, body: {} }
    try {
      return { status: res.status, body: JSON.parse(raw) ?? {} }
    } catch {
      // 2xx なのに家の応答でないものは、受け付けたことにしない。
      return { status: res.ok ? 0 : res.status, body: {} }
    }
  }
  /** 登録した端末として 1 回。時刻と番号が合わなければ、家に合わせて 1 度だけ署名し直す。 */
  const askAsDevice = async (method, path, type, body, late) => {
    for (let again = false; ; again = true) {
      const { id, url, headers } = device.sign(method, path, body)
      const res = await ask(url, { method, headers: { ...headers, ...type }, body }, late)
      if (res.status !== 401 && res.status !== 403) return res
      if (res.body.error === 'stale') {
        // 合わせても断られるなら、届いていない時と同じに扱う（後でつなぎ直す）。
        if (again) return { status: 0, body: {} }
        device.sync(res.body)
      } else if (res.body.error === 'device_refused') {
        device.refused(id)
        return res
      }
      // 登録ではなく入口で断られた。鍵は消さない。
      else return { status: 401, body: { error: 'gate' } }
    }
  }
  /** {status, body}。応答が無い・読めない時は status 0（要求が届いたかは分からない）。 */
  const call = async (method, path, data, late = false) => {
    try {
      const body = data ? JSON.stringify(data) : undefined, type = data ? { 'content-type': 'application/json' } : {}
      const proof = await headers()
      if (proof) return await ask(base + path, { method, headers: { ...proof, ...type }, body }, late)
      if (device?.ready) return await askAsDevice(method, path, type, body, late)
      // 証明が無い・切れた時は、送らずに「ログイン切れ」。
      return { status: 401, body: {} }
    } catch {
      return { status: 0, body: {} }
    }
  }
  /** 大きなファイルをメモリへ読む。応答が無い時は status 0。 */
  const download = async (path) => {
    try {
      let url = base + path, proof = await headers()
      if (!proof && device?.ready) {
        // 先に小さな口で、時刻と番号を家に合わせておく。
        const { status } = await call('GET', 'me')
        if (status !== 200) return { status }
        ;({ url, headers: proof } = device.sign('GET', path))
      }
      if (!proof) return { status: 401 }
      const { status, bytes } = await withDeadline(downloadMs, async (signal) => {
        const res = await fetcher(url, { headers: proof, redirect: 'manual', cache: 'no-store', signal })
        return { status: res.status, bytes: movedToLogin(res) ? null : Buffer.from(await res.arrayBuffer()) }
      })
      if (!bytes) return { status: 401 }
      return { status, bytes }
    } catch {
      return { status: 0 }
    }
  }
  return {
    /** 読むだけの口（盤）。 */
    get: (path) => call('GET', path),
    download,
    /** 登録を失った。前に聞いた答えが後から届いても渡さない（消した会話や盤を画面に戻さない）。 */
    forget() {
      era++
    },
    // views: 家の画面と同じ指示文で答えてもらう印。
    send: ({ requestId, text, expiresAt }) => call('POST', 'messages', { requestId, kind: 'text', text, expiresAt, views: true }),
    request: (id) => call('GET', `requests/${id}`),
    cancel: (id) => call('POST', `requests/${id}/cancel`, {}),
    recheck: (id) => call('POST', `requests/${id}/retry`, {}),
    me: () => call('GET', 'me'),
    // 登録は、QR の本人ログインでだけ通る（家が端末からの分を断る）。
    enroll: (data) => call('POST', 'cli-devices', data),
    // 待つ間に登録を失っても、家が消したかどうかの答えは要る。
    revoke: (id) => call('POST', `cli-devices/${id}/revoke`, {}, true),
    transcript: (rev) => call('GET', `conversation/transcript${rev ? `?rev=${encodeURIComponent(rev)}` : ''}`),
  }
}
