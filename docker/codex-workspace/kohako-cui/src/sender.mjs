// 発言 1 件を送り、返事まで追う。仕様: vault Projects/is01/kohako-cui-spec.md「送信の決まり」
// 順序の性質は tests/codex-workspace/tla-kohako-cui-model で確かめている。phase の名前はモデルと同じ。
import { randomUUID } from 'node:crypto'

// BFF は 10 分より先の期限を断る。時計のずれを見込んで短くする。
export const EXPIRES_MS = 9 * 60_000
const wait = (ms) => new Promise((r) => setTimeout(r, ms))

export function createSender({ api, now = Date.now, serverNow = now, sleep = wait, newId = randomUUID, onChange = () => {}, onReturned = () => {} }) {
  let state = { phase: 'idle' }
  const set = (next) => {
    state = { ...state, ...next }
    onChange(state)
  }

  /** 受け付けられた依頼の終わりまで追う。 */
  async function track(id) {
    set({ phase: 'tracking', offline: false })
    for (let n = 0; ; n++) {
      const { status, body } = await api.request(id)
      if (status === 200 && body.status) {
        set({ view: body, offline: false, login: false })
        if (body.status !== 'pending' && body.status !== 'approval') return set({ phase: 'idle', last: body })
      } else if (status === 404 && body.error === 'unknown_request')
        return set({ phase: 'idle', last: { requestId: id, status: 'unknown', error: 'gone' } })
      else set({ offline: status !== 401 && status !== 403, login: status === 401 || status === 403 })
      await sleep(n < 20 ? 1500 : 3000)
    }
  }

  const giveBack = (reason) => {
    const { text } = state
    set({ phase: 'idle', text: undefined, requestId: undefined, returned: reason })
    onReturned(text, reason)
  }

  async function deliver(message) {
    const { requestId, expiresAt } = message
    let uncertain = false, delay = 1000
    set({ phase: 'posting', requestId, text: message.text, since: now(), view: undefined, last: undefined, returned: undefined, offline: false, login: false, doubt: false })
    for (;;) {
      const { status, body } = await api.send(message)
      if (status === 202) return track(requestId)
      if (status === 401 || status === 403) {
        // 入口で断られた。この回は届いていないが、前の回の結果は分からないままなので番号も期限も保つ。
        set({ phase: 'login', login: true })
      } else if (status === 410) {
        if (await probe(requestId)) return track(requestId)
        return giveBack('expired')
      } else if (status >= 400 && status < 500 && !uncertain) {
        return giveBack(status === 429 ? 'busy' : body.error === 'too_large' ? 'too_large' : 'rejected')
      } else {
        // 4xx でも、前に結果の分からない送信があれば「届いていない」とは言えない。期限が過ぎるまで同じ内容で続ける。
        if (!(status >= 400 && status < 500)) uncertain = true
        else if (serverNow() > expiresAt + 120_000) {
          if (await probe(requestId)) return track(requestId)
          return giveBack('expired')
        }
        set({ phase: 'waiting', login: false, doubt: uncertain })
      }
      await sleep(delay)
      delay = Math.min(delay * 2, 5000)
      if (state.phase === 'waiting') set({ phase: 'posting' })
    }
  }

  /** 期限切れの後にだけ呼ぶ。家が「知らない番号」と答えた時だけ false。 */
  async function probe(id) {
    set({ phase: 'probing' })
    for (;;) {
      const { status, body } = await api.request(id)
      if (status === 200 && body.status) return true
      if (status === 404 && body.error === 'unknown_request') return false
      set({ login: status === 401 || status === 403 })
      await sleep(3000)
    }
  }

  return {
    get state() {
      return state
    },
    get busy() {
      return state.phase !== 'idle'
    },
    /** 受け付けたら送信と追跡の終わりを待つ Promise、進行中なら null。 */
    send(text) {
      if (state.phase !== 'idle') return null
      return deliver(Object.freeze({ requestId: newId(), text, expiresAt: serverNow() + EXPIRES_MS }))
    },
    /** ほかの画面で始まった依頼を追う。 */
    follow(id) {
      if (state.phase !== 'idle') return null
      set({ requestId: id, text: undefined, since: now(), view: undefined, last: undefined, returned: undefined })
      return track(id)
    },
    /** 入り直せた。前に断られた時の「ログイン切れ」を消す（送りかけの発言の番号や期限には触らない）。 */
    loggedIn() {
      if (state.login) set({ login: false })
    },
    /** 家に届いた発言・返事・許可待ちの内容を手放す（登録を失った端末の画面に会話を残さない）。送りかけの発言は残す。 */
    forget() {
      const { phase, requestId, since } = state
      if (phase === 'idle') state = { phase }
      else if (phase === 'tracking') state = { phase, requestId, since }
      onChange(state)
    },
    /** 家が「同じ発言で確かめ直せる」と言った依頼を、家に照合し直してもらう（新しい発言は作らない）。 */
    async recheck() {
      const id = state.last?.requestId
      if (state.phase !== 'idle' || !state.last?.retryable) return false
      set({ phase: 'tracking', since: now() })
      const { status } = await api.recheck(id)
      // 待つ間に手放していたら、入り直した後の結果を見る。
      if (status === 202 || status === 0 || status >= 500 || !state.last) await track(id)
      // ログイン切れと混雑は後で変わるので、もう一度できるように残す。
      else {
        const login = status === 401 || status === 403
        set({ phase: 'idle', login, last: { ...state.last, retryable: login || status === 429 } })
      }
      return true
    },
    async cancel() {
      if (state.phase !== 'tracking') return false
      set({ cancelling: true })
      const { status } = await api.cancel(state.requestId)
      set({ cancelling: false })
      return status === 202 || status === 409
    },
  }
}
