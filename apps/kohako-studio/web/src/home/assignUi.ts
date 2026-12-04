import type { Board, BoardTicket } from './board'
import type { KV } from './noteStore'

/**
 * 段 2b-3b の家の画面: 票の欄の「担当」で自分の担当にする（AI などから本人 boxp へ戻す側だけ。CD-05）。
 * 現行仕様: vault Projects/kohako-home/kanban-board-spec.md「段 2b-3b の家の画面」。文言は 974（W 番号）。
 */

const OWNER = 'boxp'
const LANES = ['Backlog', 'Ready', 'Blocked', 'Done']
const NAME = /^[a-z0-9][a-z0-9._-]{0,63}$/
export type AssignIntent = { ticket: string; lane: string; line: string; from: string }
export type PendingAssign = AssignIntent & { opId: string }
type Reply = { status: number; result?: string; reason?: string }

/** ボタンを出す票のカード。どれか 1 つでも外れたら出さない（fail-closed）。 */
export function assignTarget(
  board: Board | null,
  id: string,
  ticketAssignee: string | undefined,
  s: { writable: boolean; stale: boolean },
): AssignIntent | null {
  if (!board || !s.writable || s.stale) return null
  const found: { lane: string; card: BoardTicket }[] = []
  for (const c of board.columns) {
    if (c.kind === 'archive') continue
    for (const x of c.items) if (x.type === 'ticket' && x.id === id) found.push({ lane: c.name, card: x })
  }
  if (found.length !== 1) return null
  const [{ lane, card }] = found as [{ lane: string; card: BoardTicket }]
  const tags = [...card.line.matchAll(/(?:^|\s)assignee::(\S*)/g)].map((m) => m[1] ?? '')
  const from = tags.length === 1 ? (tags[0] ?? '') : ''
  if (
    card.duplicate ||
    !LANES.includes(lane) ||
    !/\srev::\S/.test(card.line) ||
    !NAME.test(from) ||
    from === OWNER ||
    ticketAssignee !== from
  )
    return null
  return { ticket: id, lane, line: card.line, from }
}

export function assignBody(opId: string, a: AssignIntent): Record<string, string> {
  return { op: 'assign', op_id: opId, ticket: a.ticket, lane: a.lane, line: a.line, from: a.from, to: OWNER }
}

/** 結果の帯（W-74・W-87・W-89 と、この画面の文言）。 */
export function assignMessage(id: string, r: Reply): { text: string; alert: boolean } {
  if (r.status === 200 && r.result === 'applied') return { text: `${id} を自分の担当にしました`, alert: false }
  if (r.status === 200 && r.result === 'conflict')
    return { text: `${id} は先に更新されていました。最新の盤を表示しています`, alert: true }
  if (r.status === 200 && r.result === 'held')
    return r.reason === 'conflict_copy'
      ? {
          text: 'この票か盤に競合の写しがあります。Obsidian でどちらを残すか決めるまで、書き込みを止めています。',
          alert: true,
        }
      : { text: `${id} は保留中のため担当を変えていません`, alert: true }
  if (r.status === 200 && r.result === 'busy') return { text: '作業中のため担当を変えられませんでした', alert: true }
  if (r.status === 400) return { text: '担当を変えられませんでした', alert: true }
  return { text: '通信が切れているため、今は変更できません', alert: true }
}

const same = (a: AssignIntent, b: AssignIntent) =>
  a.ticket === b.ticket && a.lane === b.lane && a.line === b.line && a.from === b.from

/** 送る操作ID。やりかけと同じ中身なら前の操作ID、ほかは新しい操作ID。 */
export function assignOp(
  pending: PendingAssign | null,
  a: AssignIntent,
  fresh: () => string,
): { opId: string; pending: PendingAssign } {
  const opId = pending && same(pending, a) ? pending.opId : fresh()
  return { opId, pending: { ...a, opId } }
}

/** 返事の後のやりかけ。返事が分からない時と busy の時だけ覚える。 */
export function assignAfter(sent: PendingAssign, r: Reply): PendingAssign | null {
  const definite = (r.status === 200 || r.status === 400) && typeof r.result === 'string'
  return !definite || r.result === 'busy' ? sent : null
}

const KEY = 'kohako-home-assign:'
const TICKET = /^BOXP-\d{1,6}$/
const OP = /^[A-Za-z0-9_-]{8,64}$/
function parsePending(ticket: string, v: string | null): PendingAssign | null {
  if (!v) return null
  try {
    const o = JSON.parse(v) as Record<string, unknown>
    if (
      o.ticket !== ticket ||
      !TICKET.test(ticket) ||
      typeof o.lane !== 'string' ||
      typeof o.line !== 'string' ||
      typeof o.from !== 'string' ||
      typeof o.opId !== 'string' ||
      !OP.test(o.opId)
    )
      return null
    return { ticket, lane: o.lane, line: o.line, from: o.from, opId: o.opId }
  } catch {
    return null
  }
}

/** やりかけを票ごとに 1 鍵で覚える。保存できない時はページのメモリにだけ持つ。 */
export function assignStore(kv: KV | null) {
  const mem = new Map<string, PendingAssign>()
  return {
    get(ticket: string): PendingAssign | null {
      if (mem.has(ticket)) return mem.get(ticket) ?? null
      try {
        return parsePending(ticket, kv?.getItem(KEY + ticket) ?? null)
      } catch {
        return null
      }
    },
    set(p: PendingAssign) {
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
