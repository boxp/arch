import type { JsonWebKeyInput } from 'node:crypto'
import { fetchJson } from './fetchJson.js'
// @types/node 26 で node:crypto の JsonWebKey export が削除されたため、createPublicKey の jwk 入力型から導出する（@types/node 20〜26 共通）
type JsonWebKey = JsonWebKeyInput['key']
export type JwksProvider = { getKey(kid: string): Promise<JsonWebKey | null> }
/**
 * Access の公開鍵の控え。決まりは vault の Projects/kohako-home/access-keys-spec.md（BOXP-1422）。
 * 鍵を使うのは取得成功から ttlMs 未満だけ（失敗しても延ばさない）。期限より前の refreshAfterMs で裏の取り直しを始め、
 * 失敗は failureRetryMs で再試行するので、取得の失敗 1 回で本人の要求が全部 401 になることはない。
 */
export function createJwksProvider({
  url,
  fetch: fetcher,
  now,
  onError = () => {},
  ttlMs = 600_000,
  refreshAfterMs = 300_000,
  refetchMinIntervalMs = 60_000,
  failureRetryMs = 5_000,
  timeoutMs = 3000,
  maxBytes = 65536,
}: {
  url: string
  fetch: typeof fetch
  now: () => number
  onError?: (reason: string) => void
  ttlMs?: number
  refreshAfterMs?: number
  refetchMinIntervalMs?: number
  failureRetryMs?: number
  timeoutMs?: number
  maxBytes?: number
}): JwksProvider & { maintain(): Promise<void> } {
  let keys = new Map<string, JsonWebKey>()
  let fetchedAt = -Infinity
  let lastAttempt = -Infinity
  let lastFailed = false
  let pending: Promise<void> | undefined
  async function load() {
    try {
      const data = (await fetchJson(url, fetcher, timeoutMs, maxBytes)) as { keys?: unknown } | null
      if (!Array.isArray(data?.keys)) throw Error('invalid jwks')
      const next = new Map<string, JsonWebKey>()
      for (const key of data.keys)
        if (key && key.kty === 'RSA' && typeof key.kid === 'string' && key.kid) next.set(key.kid, key)
      if (!next.size) throw Error('no usable keys')
      keys = next
      fetchedAt = now()
      lastFailed = false
    } catch (error) {
      lastFailed = true
      onError(error instanceof Error ? error.message : 'unknown')
    }
  }
  /** 取得は同時に 1 本。間隔の決まりで今は取りに行けない時は何もしない。 */
  function refresh(): Promise<void> {
    if (pending) return pending
    const time = now()
    if (time - lastAttempt < (lastFailed ? failureRetryMs : refetchMinIntervalMs)) return Promise.resolve()
    lastAttempt = time
    pending = load().finally(() => {
      pending = undefined
    })
    return pending
  }
  const usable = (kid: string) => (now() - fetchedAt < ttlMs ? (keys.get(kid) ?? null) : null)
  const due = () => now() - fetchedAt >= refreshAfterMs
  return {
    async getKey(kid) {
      const key = usable(kid)
      if (key) {
        if (due()) void refresh()
        return key
      }
      await refresh()
      return usable(kid)
    },
    /** 要求が無い間も鍵を新しく保つ。起動時と一定間隔で呼ぶ。 */
    async maintain() {
      if (due()) await refresh()
    },
  }
}
