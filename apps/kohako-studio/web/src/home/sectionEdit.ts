import type { KV, StoreKind } from './noteStore'
import { type ApplyReply, type EditTarget, labeledMessage } from './ticketEdit'

/**
 * 段 2b-2a の家の画面: 票の欄で本文の節（Summary・Acceptance Criteria・Context）を書き換える。
 * 現行仕様: vault Projects/kohako-home/kanban-board-spec.md の「段 2b-2a の家の画面」。
 * 形の判定は BFF・runner と同じ（見出しの行・制御文字・kohako-home op: を拒む）。
 */

export const EDIT_SECTIONS = ['Summary', 'Acceptance Criteria', 'Context'] as const
export type EditSection = (typeof EDIT_SECTIONS)[number]

/** 書きかけを端末へ保存する鍵の種類（節ごとに分ける）。 */
export const SECTION_STORE_KIND: Record<EditSection, StoreKind> = {
  Summary: 'sec-summary',
  'Acceptance Criteria': 'sec-ac',
  Context: 'sec-context',
}

// biome-ignore lint/suspicious/noControlCharactersInRegex: 改行・タブ以外の制御文字を拒む（BFF・runner と同じ判定）
const CONTROL = /[\u0000-\u0008\u000b-\u001f\u007f]/
/** h1・h2 の見出しの行（行頭の空白 0〜3 個の後に # か ## と空白か行末）。節の区切り・題名の行として読まれるので拒む。 */
const HEADING_LINE = /^ {0,3}#{1,2}(?:[ \t]|$)/m
const MAX = 8000

export function sectionEditable(name: string): name is EditSection {
  return (EDIT_SECTIONS as readonly string[]).includes(name)
}

/** 保存の確かめ。前後の空白を除いた文で判定し、空は送ってよい。今と同じなら送らない。 */
export function sectionCheck(
  raw: string,
  from: string,
  name: string,
): { kind: 'send'; to: string } | { kind: 'same' } | { kind: 'error'; text: string } {
  const to = raw.trim()
  if ([...to].length > MAX) return { kind: 'error', text: `${name}は 8000 文字までです` }
  if (CONTROL.test(to) || to.includes('kohako-home op:'))
    return { kind: 'error', text: `${name}に使えない文字があります` }
  if (HEADING_LINE.test(to)) return { kind: 'error', text: '見出し（# と ##）は使えません。### 以下を使ってください' }
  if (to === from) return { kind: 'same' }
  return { kind: 'send', to }
}

export function sectionBody(
  id: string,
  target: EditTarget,
  section: EditSection,
  from: string,
  to: string,
  opId: string,
) {
  return { op: 'section', op_id: opId, ticket: id, lane: target.lane, line: target.line, section, from, to }
}

export function sectionMessage(id: string, section: string, r: ApplyReply) {
  return labeledMessage(id, section, r)
}

/** この端末に下書きを保存できるか（試しに書いて消す。跡は残さない）。できない端末には本文の編集を出さない。 */
export function canStoreDrafts(kv: KV | null): boolean {
  if (!kv) return false
  const k = 'kohako-home-probe'
  try {
    kv.setItem(k, '1')
    kv.removeItem(k)
    return true
  } catch {
    try {
      kv.removeItem(k)
    } catch {}
    return false
  }
}

/**
 * 入力欄には端末に保存できた文しか置かない（fail-closed、仕様「段 2b-2a の家の画面」）。
 * 入力の全体を自分の鍵へ保存し、保存できない・8000 文字を超える時はその入力を欄に入れず、
 * 欄を直前に保存できた文（書きかけが無ければ今の本文）へ戻す。元の一覧は変えずに新しい一覧を返す。
 */
export function sectionInput(
  drafts: ReadonlyMap<string, string>,
  id: string,
  text: string,
  body: string,
  save: (ticket: string, text: string) => boolean,
): { drafts: Map<string, string>; field: string; error: 'store' | 'max' | null } {
  const back = drafts.get(id) ?? body
  if ([...text].length > MAX) return { drafts: new Map(drafts), field: back, error: 'max' }
  if (drafts.get(id) === text) return { drafts: new Map(drafts), field: text, error: null }
  if (!save(id, text)) return { drafts: new Map(drafts), field: back, error: 'store' }
  return { drafts: new Map(drafts).set(id, text), field: text, error: null }
}
