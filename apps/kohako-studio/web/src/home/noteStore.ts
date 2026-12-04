/**
 * 家の盤のメモ欄の端末への保存（段 2a、案 D）。
 * 現行仕様: vault Projects/kohako-home/kanban-board-spec.md「端末への保存」。
 * 1 件 1 鍵 `kohako-home-note:{票}:{ページID}`。ページは自分の鍵だけを書き・消す。
 * 題名の下書き（段 2b-1）も同じ規則で、鍵だけ kohako-home-title:{票}:{ページID} に分ける（kind）。
 * 他のページの記録は消さない。本人が「欄に入れる」か「捨てる」を押した時は、済みの印
 * `kohako-home-note-done:{票}:{相手のページID}` に読んだ版を書いて並べないだけにする
 * （読んでから消すまでの間に相手が書き足しても、その文を消さない）。
 */

/** localStorage と同じ形（テストではメモリの代わりを渡す）。 */
export type KV = {
  readonly length: number
  key(i: number): string | null
  getItem(k: string): string | null
  setItem(k: string, v: string): void
  removeItem(k: string): void
}
export type NoteRecord = {
  key: string
  page: string
  ticket: string
  text: string
  opId?: string
  at: number
  v: number
}

export type StoreKind = 'note' | 'title' | 'sec-summary' | 'sec-ac' | 'sec-context' | 'create'
/** 保存の鍵。メモは kohako-home-note:、題名（段 2b-1）は kohako-home-title:。済みの印は -done。 */
export const storeKey = (kind: StoreKind | `${StoreKind}-done`, ticket: string, page: string) =>
  `kohako-home-${kind}:${ticket}:${page}`
const MAX = 4000
// 本文の節（段 2b-2a）は 8000 文字まで（runner・BFF と同じ上限）。
const maxOf = (kind: StoreKind) => (kind.startsWith('sec-') ? 8000 : MAX)
const TICKET = /^BOXP-\d{1,6}$/
// 起票の書きかけ（段 2b-2b）は票番号の代わりに列で鍵を分ける。
const LANE = /^(?:Backlog|Ready|Blocked)$/
const idOk = (kind: StoreKind, id: string) => (kind === 'create' ? LANE : TICKET).test(id)
const OP_ID = /^[A-Za-z0-9_-]{8,64}$/

export const noteKey = (ticket: string, page: string) => storeKey('note', ticket, page)
/** 済みの印の鍵（値はそのページの記録のうち、済んだ版）。 */
export const doneKey = (ticket: string, page: string) => storeKey('note-done', ticket, page)

function parse(
  prefix: string,
  key: string,
  raw: string | null,
  max = MAX,
  kind: StoreKind = 'note',
): NoteRecord | null {
  if (raw === null) return null
  let v: unknown
  try {
    v = JSON.parse(raw)
  } catch {
    return null
  }
  if (!v || typeof v !== 'object') return null
  const o = v as Record<string, unknown>
  const { ticket, text, opId, at, v: ver } = o
  if (typeof ticket !== 'string' || !idOk(kind, ticket)) return null
  if (!key.startsWith(`${prefix}${ticket}:`)) return null
  const page = key.slice(`${prefix}${ticket}:`.length)
  if (!page || typeof ver !== 'number' || !Number.isSafeInteger(ver) || ver < 1) return null
  if (typeof text !== 'string' || !text || [...text].length > max) return null
  if (opId !== undefined && (typeof opId !== 'string' || !OP_ID.test(opId))) return null
  const r: NoteRecord = { key, page, ticket, text, at: typeof at === 'number' ? at : 0, v: ver }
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

export function noteStore(kv: KV | null, page: string, now: () => number = Date.now, kind: StoreKind = 'note') {
  const prefix = `kohako-home-${kind}:`
  const max = maxOf(kind)
  const mark = (ticket: string, p: string) => storeKey(`${kind}-done`, ticket, p)
  // 自分の鍵への最後の書き込みが失敗した票（票ごとに覚える。別の票の成功では戻さない）。
  const failed = new Set<string>()
  const own = (ticket: string) => storeKey(kind, ticket, page)
  // 自分の鍵へ書いた版（票ごと）。このページだけが書くので、読んで足す入れ違いは無い。
  const vers = new Map<string, number>()
  /** 済みの印の版（無い・壊れていれば 0）。 */
  const doneOf = (ticket: string, p: string) => {
    const n = Number(kv?.getItem(mark(ticket, p)) ?? 0)
    return Number.isSafeInteger(n) && n > 0 ? n : 0
  }
  /** 自分の鍵へ欄の文の全体を書く。空なら自分の鍵を消す。書けなければ false。 */
  function save(ticket: string, text: string, opId?: string): boolean {
    if (!kv) return false
    try {
      if (!text) {
        kv.removeItem(own(ticket))
        // 自分宛ての印も片付ける（入れ違いで残っても、次に書く版の方が大きいので隠さない）。
        kv.removeItem(mark(ticket, page))
      } else {
        // 印より必ず大きい版にする（印が残っていても、新しい文を隠さない）。
        const ver = Math.max(vers.get(ticket) ?? 0, doneOf(ticket, page)) + 1
        vers.set(ticket, ver)
        const v: Record<string, unknown> = { ticket, text, at: now(), v: ver }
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
    const pre = `${prefix}${ticket}:`
    try {
      for (let i = 0; i < kv.length; i++) {
        const k = kv.key(i)
        if (!k?.startsWith(pre) || k === own(ticket)) continue
        const r = parse(prefix, k, kv.getItem(k), max, kind)
        if (r && r.ticket === ticket && doneOf(ticket, r.page) < r.v) out.push(r)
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
      cur = parse(prefix, r.key, kv.getItem(r.key), max, kind)
    } catch {
      return false
    }
    return !!cur && cur.v === r.v && cur.text === r.text && cur.opId === r.opId && cur.at === r.at
  }
  /** 読んだ版に済みの印を書く（相手の鍵は消さない。後から書き足されれば版が上がってまた並ぶ）。 */
  function markDone(r: NoteRecord): boolean {
    if (!kv) return false
    try {
      if (doneOf(r.ticket, r.page) < r.v) kv.setItem(mark(r.ticket, r.page), String(r.v))
      return true
    } catch {
      return false
    }
  }
  /** 欄に入れる。押した時の値を確かめ、先に自分の鍵へ書いてから相手の記録に済みの印を書く。 */
  function adopt(
    ticket: string,
    r: NoteRecord,
    field: string,
  ): { ok: true; text: string; opId?: string } | { ok: false; stale: boolean } {
    if (!unchanged(r)) return { ok: false, stale: true }
    const text = field ? `${field}\n${r.text}` : r.text
    if ([...text].length > max) return { ok: false, stale: false }
    const opId = field ? undefined : r.opId
    if (!save(ticket, text, opId)) return { ok: false, stale: false }
    // 印を書けなくても文は両方に残る（重複の方へ倒す）。
    markDone(r)
    return opId ? { ok: true, text, opId } : { ok: true, text }
  }
  /** 本人が捨てた 1 件に済みの印を書く。並べた時から変わっていれば書かず false。 */
  function discard(r: NoteRecord): boolean {
    if (!unchanged(r)) return false
    return markDone(r)
  }
  return { save, others, adopt, discard, ok: () => kv !== null && failed.size === 0 }
}
