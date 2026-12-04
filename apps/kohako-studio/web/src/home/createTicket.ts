import { type ApplyReply, titleCheck } from './ticketEdit'

/**
 * 段 2b-2b の家の画面: 列の頭の「＋」で票を起こす（題名・優先度）。
 * 現行仕様: vault Projects/kohako-home/kanban-board-spec.md「段 2b-2b の家の画面」。文言は 974（W-15・W-28〜31）。
 */

export const CREATE_LANES = ['Backlog', 'Ready', 'Blocked'] as const

/** 「＋」を出すか。書ける・盤が新しい・開いた Backlog/Ready/Blocked・端末に下書きを保存できる時だけ。 */
export function createAllowed(c: {
  writable: boolean
  stale: boolean
  open: boolean
  canStore: boolean
  lane: string
}): boolean {
  return c.writable && !c.stale && c.open && c.canStore && (CREATE_LANES as readonly string[]).includes(c.lane)
}

/** 題名の確かめ（題名の編集と同じ判定。空は送らない）。 */
export function createCheck(raw: string): { kind: 'send'; to: string } | { kind: 'error'; text: string } {
  const c = titleCheck(raw, '')
  return c.kind === 'same' ? { kind: 'error', text: '題名を入力してください' } : c
}

export function createBody(lane: string, title: string, priority: string, opId: string) {
  return { op: 'create', op_id: opId, lane, title, priority }
}

export type CreateOutcome = 'applied' | 'definite' | 'unknown'
export type CreateReply = ApplyReply & { ticket?: string }

/** 結果の帯。definite＝runner が何も書かなかったと分かる返事、unknown＝書けたか分からない。 */
export function createMessage(lane: string, r: CreateReply): { text: string; alert: boolean; outcome: CreateOutcome } {
  const def = (text: string) => ({ text, alert: true, outcome: 'definite' as const })
  if (r.status === 200 && r.result === 'applied')
    return {
      text: r.ticket ? `${r.ticket} を ${lane} に追加しました` : `${lane} にカードを追加しました`,
      alert: false,
      outcome: 'applied',
    }
  if (r.status === 200 && r.result === 'conflict') return def('盤は先に更新されていました。最新の盤を表示しています')
  if (r.status === 200 && r.result === 'held' && r.reason === 'conflict_copy')
    return def('盤に競合の写しがあります。Obsidian でどちらを残すか決めるまで、書き込みを止めています。')
  if (r.status === 200 && r.result === 'held') return def('保留中のため追加していません')
  if (r.status === 400) return def('カードを追加できませんでした')
  return {
    text: '追加できたか確かめられませんでした。「追加」で同じ内容を送り直してください',
    alert: true,
    outcome: 'unknown',
  }
}

/** 列ごとの入力欄の状態。locked＝1 回目が書けたか分からないので、同じ操作ID・同じ題名でしか送らない。 */
export type CreateState = { text: string; opId: string; locked: boolean; sending: boolean }
export type CreateEvent =
  | { kind: 'input'; text: string }
  | { kind: 'send' }
  | { kind: 'reply'; outcome: CreateOutcome }
  | { kind: 'cancel' }

/** 欄を開く。端末に残っていた記録に操作ID があれば（送れたか分からなかった）その ID で固定する。 */
export function createOpen(newOp: string, left?: { text: string; opId?: string }): CreateState {
  if (left?.opId) return { text: left.text, opId: left.opId, locked: true, sending: false }
  return { text: left?.text ?? '', opId: newOp, locked: false, sending: false }
}

/** 状態を 1 歩進める。null は欄を閉じた（applied・やめる）。新しい操作ID は確かな返事の後だけ。 */
export function createStep(s: CreateState | null, e: CreateEvent, newOp: () => string): CreateState | null {
  if (!s) return null
  switch (e.kind) {
    case 'input':
      return s.locked || s.sending ? s : { ...s, text: e.text }
    case 'send':
      return { ...s, sending: true }
    case 'cancel':
      return null
    case 'reply':
      if (e.outcome === 'applied') return null
      if (e.outcome === 'definite') return { text: s.text, opId: newOp(), locked: false, sending: false }
      return { ...s, locked: true, sending: false }
  }
}
