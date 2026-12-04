/**
 * 家の盤のメモ欄の端末への保存（段 2a、案 D）。
 * 現行仕様: vault Projects/kohako-home/kanban-board-spec.md「端末への保存」。
 * 1 件 1 鍵 `kohako-home-note:{票}:{ページID}`。ページは自分の鍵だけを書き・消す。
 * 他のページの記録は本人が「欄に入れる」か「捨てる」まで、読むだけで触らない。
 */

/** localStorage と同じ形（テストではメモリの代わりを渡す）。 */
export type KV = {
  readonly length: number
  key(i: number): string | null
  getItem(k: string): string | null
  setItem(k: string, v: string): void
  removeItem(k: string): void
}
export type NoteRecord = { key: string; ticket: string; text: string; opId?: string; at: number }

const PREFIX = 'kohako-home-note:'
const MAX = 4000
const TICKET = /^BOXP-\d{1,6}$/
const OP_ID = /^[A-Za-z0-9_-]{8,64}$/

export const noteKey = (ticket: string, page: string) => `${PREFIX}${ticket}:${page}`

function parse(key: string, raw: string | null): NoteRecord | null {
  if (raw === null) return null
  let v: unknown
  try {
    v = JSON.parse(raw)
  } catch {
    return null
  }
  if (!v || typeof v !== 'object') return null
  const o = v as Record<string, unknown>
  const { ticket, text, opId, at } = o
  if (typeof ticket !== 'string' || !TICKET.test(ticket)) return null
  if (!key.startsWith(`${PREFIX}${ticket}:`)) return null
  if (typeof text !== 'string' || !text || text.length > MAX) return null
  if (opId !== undefined && (typeof opId !== 'string' || !OP_ID.test(opId))) return null
  const r: NoteRecord = { key, ticket, text, at: typeof at === 'number' ? at : 0 }
  if (typeof opId === 'string') r.opId = opId
  return r
}

/** localStorage を取る（使えない時は null）。 */
export function browserKV(): KV | null {
  try {
    return window.localStorage
  } catch {
    return null
  }
}

export function noteStore(kv: KV | null, page: string, now: () => number = Date.now) {
  // 自分の鍵への最後の書き込みが失敗した票（票ごとに覚える。別の票の成功では戻さない）。
  const failed = new Set<string>()
  const own = (ticket: string) => noteKey(ticket, page)
  /** 自分の鍵へ欄の文の全体を書く。空なら自分の鍵を消す。書けなければ false。 */
  function save(ticket: string, text: string, opId?: string): boolean {
    if (!kv) return false
    try {
      if (!text) kv.removeItem(own(ticket))
      else {
        const v: Record<string, unknown> = { ticket, text, at: now() }
        if (opId) v.opId = opId
        kv.setItem(own(ticket), JSON.stringify(v))
      }
      failed.delete(ticket)
      return true
    } catch {
      failed.add(ticket)
      return false
    }
  }
  /** その票の、自分以外のページの記録（壊れた値は並べない・消さない）。古い順。 */
  function others(ticket: string): NoteRecord[] {
    if (!kv) return []
    const out: NoteRecord[] = []
    const pre = `${PREFIX}${ticket}:`
    try {
      for (let i = 0; i < kv.length; i++) {
        const k = kv.key(i)
        if (!k?.startsWith(pre) || k === own(ticket)) continue
        const r = parse(k, kv.getItem(k))
        if (r && r.ticket === ticket) out.push(r)
      }
    } catch {
      return out
    }
    return out.sort((a, b) => a.at - b.at || a.key.localeCompare(b.key))
  }
  /** 並べた時から、その鍵の値（文・操作ID・時刻）が変わっていないか（別タブが書き足した・消した時は false）。 */
  function unchanged(r: NoteRecord): boolean {
    if (!kv) return false
    let cur: NoteRecord | null
    try {
      cur = parse(r.key, kv.getItem(r.key))
    } catch {
      return false
    }
    return !!cur && cur.text === r.text && cur.opId === r.opId && cur.at === r.at
  }
  /** 欄に入れる。押した時の値を確かめ、先に自分の鍵へ書いてから相手の鍵を消す。 */
  function adopt(
    ticket: string,
    r: NoteRecord,
    field: string,
  ): { ok: true; text: string; opId?: string } | { ok: false; stale: boolean } {
    if (!unchanged(r)) return { ok: false, stale: true }
    const text = field ? `${field}\n${r.text}` : r.text
    if (text.length > MAX) return { ok: false, stale: false }
    const opId = field ? undefined : r.opId
    if (!save(ticket, text, opId)) return { ok: false, stale: false }
    try {
      kv?.removeItem(r.key)
    } catch {
      // 消せなくても文は両方に残る（重複の方へ倒す）。
    }
    return opId ? { ok: true, text, opId } : { ok: true, text }
  }
  /** 本人が捨てた 1 件の鍵だけを消す。並べた時から変わっていれば消さず false。 */
  function discard(r: NoteRecord): boolean {
    if (!unchanged(r)) return false
    try {
      kv?.removeItem(r.key)
      return true
    } catch {
      // 消せなければ残る。
      return false
    }
  }
  return { save, others, adopt, discard, ok: () => kv !== null && failed.size === 0 }
}
