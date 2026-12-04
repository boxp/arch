import type { BoardColumn, BoardItem, BoardTicket } from './board'
import type { KV } from './noteStore'

/**
 * 段 2b-3a の家の画面: カードの「⋯」→「移動」「Done へ（完了・取りやめ）」。
 * 現行仕様: vault Projects/kohako-home/kanban-board-spec.md「段 2b-3a の家の画面」。文言は 974（W 番号）。
 */

const OWNER = 'boxp'
export const MOVE_LANES = ['Backlog', 'Ready', 'Blocked', 'Done'] as const
export type MoveLane = (typeof MOVE_LANES)[number]
export type MoveClose = 'completed' | 'cancelled'
export type MoveReason = 'unneeded' | 'moved' | 'other'
export type MoveIntent = {
  ticket: string
  lane: string
  line: string
  to: MoveLane
  close?: MoveClose
  reason?: MoveReason
}
export type PendingMove = MoveIntent & { opId: string }
type Reply = { status: number; result?: string; reason?: string }

const isMoveLane = (s: string): s is MoveLane => (MOVE_LANES as readonly string[]).includes(s)

/** 出す項目。担当が本人・重複なし・書ける・列が Backlog/Ready/Blocked/Done の票のカードだけ（CD-05、fail-closed）。 */
export function moveItems(
  col: Pick<BoardColumn, 'name' | 'kind'>,
  item: BoardTicket,
  writable: boolean,
): { move: boolean; done: boolean } {
  const ok = writable && col.kind === 'lane' && isMoveLane(col.name) && item.assignee === OWNER && !item.duplicate
  return { move: ok, done: ok && col.name !== 'Done' }
}

/** S4 の行（W-40・W-41・W-47）。 */
export function moveTargets(from: string): { lane: MoveLane; current: boolean; note?: string }[] {
  return MOVE_LANES.map((lane) =>
    lane === 'Done'
      ? { lane, current: from === lane, note: '完了か取りやめを選びます' }
      : { lane, current: from === lane },
  )
}

/** S10 の選択肢（W-58）。 */
export const CLOSE_CHOICES: readonly { label: string; close: MoveClose; reason?: MoveReason }[] = [
  { label: '完了した', close: 'completed' },
  { label: '取りやめる（不要になった）', close: 'cancelled', reason: 'unneeded' },
  { label: '取りやめる（別の票へ移した）', close: 'cancelled', reason: 'moved' },
  { label: '取りやめる（その他）', close: 'cancelled', reason: 'other' },
]

export function moveBody(opId: string, m: MoveIntent): Record<string, string> {
  const b: Record<string, string> = { op: 'move', op_id: opId, ticket: m.ticket, lane: m.lane, line: m.line, to: m.to }
  if (m.close) b.close = m.close
  if (m.close === 'cancelled' && m.reason) b.reason = m.reason
  return b
}

const W87_BOARD = '盤に競合の写しがあります。Obsidian でどちらを残すか決めるまで、書き込みを止めています。'
/** 結果の帯（W-70・W-74・W-75・W-77・W-82・W-87・W-89）。 */
export function moveMessage(m: MoveIntent, r: Reply): { text: string; alert: boolean; tag?: string } {
  if (r.status === 200 && r.result === 'applied')
    return {
      text: m.close === 'cancelled' ? `${m.ticket} を取りやめて閉じました` : `${m.ticket} を ${m.to} へ動かしました`,
      alert: false,
    }
  if (r.status === 200 && r.result === 'conflict')
    return {
      text: `${m.ticket} は先に更新されていました。最新の盤を表示しています`,
      alert: true,
      tag: '先に更新されていました。動かしていません',
    }
  if (r.status === 200 && r.result === 'held') {
    if (r.reason === 'conflict_copy') return { text: W87_BOARD, alert: true }
    if (r.reason === 'assignee') return { text: '担当が本人の票だけ動かせます', alert: true }
    return { text: `${m.ticket} は保留中のため動かしていません`, alert: true }
  }
  if (r.status === 200 && r.result === 'busy') return { text: '作業中のため動かせませんでした', alert: true }
  if (r.status === 400 && r.result === 'rejected') return { text: 'この場所へは動かせません', alert: true }
  return { text: '通信が切れているため、今は動かせません', alert: true }
}

const sameMove = (a: MoveIntent, b: MoveIntent) =>
  a.ticket === b.ticket &&
  a.lane === b.lane &&
  a.line === b.line &&
  a.to === b.to &&
  (a.close ?? null) === (b.close ?? null) &&
  (a.reason ?? null) === (b.reason ?? null)

/** 送る操作ID。やりかけの移動と同じ中身なら前の操作ID、ほかは新しい操作ID。 */
export function moveOp(
  pending: PendingMove | null,
  m: MoveIntent,
  fresh: () => string,
): { opId: string; pending: PendingMove } {
  const opId = pending && sameMove(pending, m) ? pending.opId : fresh()
  return { opId, pending: { ...m, opId } }
}

/** 返事の後のやりかけ。返事が分からない時と busy の時だけ覚える（同じ操作ID で書き終えられるように）。 */
export function moveAfter(sent: PendingMove, r: Reply): PendingMove | null {
  const definite = (r.status === 200 || r.status === 400) && typeof r.result === 'string'
  return !definite || r.result === 'busy' ? sent : null
}

/** 画面の上で、カードを先の列のいちばん上へ移す（元の列は変えない）。 */
export function applyLocalMove<C extends Pick<BoardColumn, 'name' | 'items'>>(
  cols: C[],
  fromIndex: number,
  line: string,
  to: string,
): C[] {
  const from = cols[fromIndex]
  const item = from?.items.find((x: BoardItem) => x.type !== 'unreadable' && x.line === line)
  const toIndex = cols.findIndex((c, i) => i !== fromIndex && c.name === to)
  if (!from || !item || toIndex < 0) return cols
  return cols.map((c, i) =>
    i === fromIndex
      ? { ...c, items: c.items.filter((x) => x !== item) }
      : i === toIndex
        ? { ...c, items: [item, ...c.items] }
        : c,
  )
}

const KEY = 'kohako-home-move:'
const TICKET = /^BOXP-\d{1,6}$/
const OP = /^[A-Za-z0-9_-]{8,64}$/
function parsePending(ticket: string, v: string | null): PendingMove | null {
  if (!v) return null
  try {
    const o = JSON.parse(v) as Record<string, unknown>
    if (
      o.ticket !== ticket ||
      !TICKET.test(ticket) ||
      typeof o.lane !== 'string' ||
      typeof o.line !== 'string' ||
      typeof o.to !== 'string' ||
      !isMoveLane(o.to) ||
      typeof o.opId !== 'string' ||
      !OP.test(o.opId)
    )
      return null
    const p: PendingMove = { ticket, lane: o.lane, line: o.line, to: o.to, opId: o.opId }
    if (o.close === 'completed' || o.close === 'cancelled') p.close = o.close
    if (o.reason === 'unneeded' || o.reason === 'moved' || o.reason === 'other') p.reason = o.reason
    return p
  } catch {
    return null
  }
}

/** やりかけの移動を票ごとに 1 鍵で覚える。保存できない時はページのメモリにだけ持つ。 */
export function moveStore(kv: KV | null) {
  const mem = new Map<string, PendingMove>()
  return {
    get(ticket: string): PendingMove | null {
      if (mem.has(ticket)) return mem.get(ticket) ?? null
      try {
        return parsePending(ticket, kv?.getItem(KEY + ticket) ?? null)
      } catch {
        return null
      }
    },
    set(p: PendingMove) {
      try {
        if (!kv) throw new Error('no storage')
        kv.setItem(KEY + p.ticket, JSON.stringify(p))
        mem.delete(p.ticket)
      } catch {
        mem.set(p.ticket, p)
      }
    },
    clear(ticket: string) {
      mem.delete(ticket)
      try {
        kv?.removeItem(KEY + ticket)
      } catch {
        // 消せない時も、メモリからは消えている
      }
    },
  }
}
