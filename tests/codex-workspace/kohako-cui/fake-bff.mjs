// 家の BFF の POST messages・requests・transcript の順序だけを写した模擬（仕様の表とモデルに合わせる）。
export function createFakeBff({ now }) {
  const entries = new Map()
  const bff = {
    runs: 0,
    busy: false,
    loggedIn: true,
    entries,
    receive(m) {
      if (!bff.loggedIn) return { status: 401, body: { error: 'unauthenticated' } }
      if (m.expiresAt <= now()) return { status: 410, body: { error: 'expired' } }
      const old = entries.get(m.requestId)
      if (old) return old.text === m.text && old.expiresAt === m.expiresAt ? { status: 202, body: old.view } : { status: 409, body: { error: 'request_conflict' } }
      if (bff.busy) return { status: 429, body: { error: 'busy' } }
      bff.runs++
      const view = { requestId: m.requestId, status: 'done', reply: { text: `返事: ${m.text}`, at: now() } }
      entries.set(m.requestId, { ...m, at: now(), view })
      return { status: 202, body: { ...view, status: 'pending' } }
    },
    lookup(id) {
      if (!bff.loggedIn) return { status: 401, body: {} }
      const e = entries.get(id)
      return e ? { status: 200, body: e.view } : { status: 404, body: { error: 'unknown_request' } }
    },
    transcript() {
      const items = [...entries.values()].map((e) => ({ requestId: e.requestId, at: e.at, text: e.text, current: true, status: e.view.status, reply: e.view.reply }))
      return { status: 200, body: { rev: `r${items.length}`, items, active: null } }
    },
  }
  return bff
}
