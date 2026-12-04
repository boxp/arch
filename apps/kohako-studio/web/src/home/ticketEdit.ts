import type { Board, BoardTicket } from './board'

/**
 * 段 2b-1: 票の欄で題名・優先度を変える。
 * 現行仕様: vault Projects/kohako-home/kanban-board-spec.md の「段 2b-1 の家の画面」。文言は 974（W 番号）。
 */

export type EditField = 'priority' | 'title'
export type EditTarget = { lane: string; line: string; title: string; priority: string | null }

const EDIT_LANES = ['Draft', 'Backlog', 'Ready', 'Blocked', 'Done']
// biome-ignore lint/suspicious/noControlCharactersInRegex: 題名に改行・制御文字を入れさせない（BFF・runner と同じ判定）
const CONTROL = /[\u0000-\u001f\u007f]/
/** 題名に入れない書式（fail-closed）: runner は行のどこからでも `key::value` を札として読むので `::` は全部、リンクを崩す [[ ]] | も入れない。 */
const CARD_SYNTAX = /::|\[\[|\]\]|\|/

export const PRIORITY_CHOICES = [
  { value: 'critical', label: '最優先' },
  { value: 'high', label: '高' },
  { value: 'medium', label: '中' },
  { value: 'low', label: '低' },
] as const

/** 編集の項目を出す票のカード。Archive 以外にちょうど 1 枚、重複の札なし、編集できる列の時だけ。 */
export function editTarget(board: Board | null, id: string): EditTarget | null {
  if (!board) return null
  const found: { lane: string; card: BoardTicket }[] = []
  for (const c of board.columns) {
    if (c.kind === 'archive') continue
    for (const x of c.items) if (x.type === 'ticket' && x.id === id) found.push({ lane: c.name, card: x })
  }
  if (found.length !== 1) return null
  const [{ lane, card }] = found as [{ lane: string; card: BoardTicket }]
  // rev の無いカードは runner が held revision で書かない（巻き戻しの見分けを崩さないため）。
  if (card.duplicate || !EDIT_LANES.includes(lane) || !/\srev::\S/.test(card.line)) return null
  return { lane, line: card.line, title: card.title, priority: card.priority }
}

/** 題名の入力を確かめる。前後の空白を除き、1〜120 文字、改行・制御文字・:: [[ ]] | なし。今と同じなら送らない。 */
export function titleCheck(
  raw: string,
  from: string,
): { kind: 'send'; to: string } | { kind: 'same' } | { kind: 'error'; text: string } {
  const to = raw.trim()
  if (!to) return { kind: 'error', text: '題名を入力してください' }
  if (CONTROL.test(to) || CARD_SYNTAX.test(to)) return { kind: 'error', text: '題名に使えない文字があります' }
  if ([...to].length > 120) return { kind: 'error', text: '題名は 120 文字までです' }
  if (to === from) return { kind: 'same' }
  return { kind: 'send', to }
}

/** 送る本文。今と同じ値・カードに優先度が無い時は送らない。 */
export function editBody(id: string, target: EditTarget, field: EditField, to: string, opId: string) {
  const from = field === 'priority' ? target.priority : target.title
  if (from === null || from === to) return null
  return { op: 'edit', op_id: opId, ticket: id, lane: target.lane, line: target.line, field, from, to }
}

export type ApplyReply = { status: number; result?: string; reason?: string }
const LABEL: Record<EditField, string> = { priority: '優先度', title: '題名' }

/** 結果の帯（W-84・W-74・W-87・W-89）。 */
export function editMessage(
  id: string,
  field: EditField,
  r: ApplyReply,
): { text: string; alert: boolean; applied: boolean } {
  return labeledMessage(id, LABEL[field], r)
}

/** 結果の帯を項目名で出す（本文の節は節の名前、段 2b-2a）。 */
export function labeledMessage(
  id: string,
  label: string,
  r: ApplyReply,
): { text: string; alert: boolean; applied: boolean } {
  const fail = (text: string) => ({ text, alert: true, applied: false })
  if (r.status === 200 && r.result === 'applied') return { text: `${label}を変更しました`, alert: false, applied: true }
  if (r.status === 200 && r.result === 'conflict')
    return fail(`${id} は先に更新されていました。最新の盤を表示しています`)
  if (r.status === 200 && r.result === 'held' && r.reason === 'conflict_copy')
    return fail('この票か盤に競合の写しがあります。Obsidian でどちらを残すか決めるまで、書き込みを止めています。')
  if (r.status === 200 && r.result === 'held') return fail(`${id} は保留中のため変更していません`)
  if (r.status === 400) return fail(`${label}を変更できませんでした`)
  return fail('通信が切れているため、今は変更できません')
}

/** 題名の下書きを変える出来事。どれも 1 つの票についてのもの（開く・閉じる・送るは下書きを変えない）。 */
export type TitleDraftEvent =
  | { kind: 'input'; id: string; text: string }
  | { kind: 'cancel'; id: string }
  | { kind: 'same'; id: string }
  | { kind: 'result'; id: string; to: string; applied: boolean }

/**
 * 題名の書きかけは票ごとに覚える（W-85）。その票の出来事のほかでは変えず、
 * 消すのは「やめる」「今と同じ」「送った文のままでの applied」だけ。元の一覧は変えずに新しい一覧を返す。
 */
export function titleDraftStep(drafts: ReadonlyMap<string, string>, e: TitleDraftEvent): Map<string, string> {
  const next = new Map(drafts)
  if (e.kind === 'input') next.set(e.id, e.text)
  else if (e.kind === 'cancel' || e.kind === 'same') next.delete(e.id)
  else if (e.applied && drafts.get(e.id)?.trim() === e.to) next.delete(e.id)
  return next
}

/**
 * 下書きを変え、変わった票の下書きの全体を端末へ保存する（消えたら空＝自分の鍵を消す）。
 * 保存するのはその出来事の票だけ（ほかの票・ほかのページの鍵は触らない）。
 */
export function titleDraftApply(
  drafts: ReadonlyMap<string, string>,
  e: TitleDraftEvent,
  save: (ticket: string, text: string) => boolean,
): Map<string, string> {
  const next = titleDraftStep(drafts, e)
  if (next.get(e.id) !== drafts.get(e.id) || next.has(e.id) !== drafts.has(e.id)) save(e.id, next.get(e.id) ?? '')
  return next
}

/** 残っている題名を欄に入れてよいか。自分の違う書きかけがある時・その票を送っている時は入れない（上書きしない）。 */
export function titleAdoptAllowed(current: string | undefined, text: string, sending: boolean): boolean {
  if (sending) return false
  return !current?.trim() || current === text
}
