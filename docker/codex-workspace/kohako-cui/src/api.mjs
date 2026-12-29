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

export function createApi({ base, headers, timeoutMs = 20_000, downloadMs = 600_000, fetch: fetcher = fetch }) {
  /** {status, body}。応答が無い・読めない時は status 0（要求が届いたかは分からない）。 */
  const call = async (method, path, data) => {
    try {
      const proof = await headers()
      // 証明が無い・切れた時は、送らずに「ログイン切れ」。
      if (!proof) return { status: 401, body: {} }
      const { res, raw } = await withDeadline(timeoutMs, async (signal) => {
        const res = await fetcher(base + path, {
          method,
          headers: { ...proof, ...(data ? { 'content-type': 'application/json' } : {}) },
          body: data ? JSON.stringify(data) : undefined,
          redirect: 'manual',
          signal,
        })
        return { res, raw: movedToLogin(res) ? null : await res.text() }
      })
      // 転送は「ログイン切れ」。
      if (raw === null) return { status: 401, body: {} }
      try {
        return { status: res.status, body: JSON.parse(raw) ?? {} }
      } catch {
        // 2xx なのに家の応答でないものは、受け付けたことにしない。
        return { status: res.ok ? 0 : res.status, body: {} }
      }
    } catch {
      return { status: 0, body: {} }
    }
  }
  /** 大きなファイルをメモリへ読む。応答が無い時は status 0。 */
  const download = async (path) => {
    try {
      const proof = await headers()
      if (!proof) return { status: 401 }
      const { status, bytes } = await withDeadline(downloadMs, async (signal) => {
        const res = await fetcher(base + path, { headers: proof, redirect: 'manual', cache: 'no-store', signal })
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
    // views: 家の画面と同じ指示文で答えてもらう印。
    send: ({ requestId, text, expiresAt }) => call('POST', 'messages', { requestId, kind: 'text', text, expiresAt, views: true }),
    request: (id) => call('GET', `requests/${id}`),
    cancel: (id) => call('POST', `requests/${id}/cancel`, {}),
    recheck: (id) => call('POST', `requests/${id}/retry`, {}),
    transcript: (rev) => call('GET', `conversation/transcript${rev ? `?rev=${encodeURIComponent(rev)}` : ''}`),
  }
}
