import type { BoardColumn } from './board'

/**
 * BOXP-1017 段 1: リンクから家の中（盤の票の欄）を開いた時の戻り方と、盤の外の票の場所の表示。
 * 現行仕様: vault Projects/kohako-home/kanban-board-spec.md「リンクから票を開く」。
 * リンクから開く時だけブラウザーの履歴に 1 つ積み（深さと戻る先の名前を state に持つ）、
 * 開く前の画面の様子（開いていた引き出し・送り位置）は、その画面の履歴の state に残す。
 */

/** リンクを押した所。 */
// BOXP-1043: incident は障害の詳細、incidents は障害の一覧（スマホで一覧の行から開いた時）。
export type Origin =
  | { kind: 'inbox' | 'history' | 'room' | 'files' | 'note' | 'incidents' }
  | { kind: 'ticket' | 'incident'; id: string }
/** リンクを押す前の画面の様子（戻った時に開き直す引き出しと送り位置、票の欄の送り位置）。 */
export type Snapshot = { drawer: 'inbox' | 'history' | null; scroll: number; pane?: number }
export type HistoryLike = {
  readonly state: unknown
  pushState(state: unknown, title: string, url: string): void
  replaceState(state: unknown, title: string, url?: string): void
  go(delta: number): void
}

export function backLabel(o: Origin): string {
  if (o.kind === 'ticket' || o.kind === 'incident') return `${o.id} へ戻る`
  if (o.kind === 'incidents') return '一覧へ戻る'
  // BOXP-1017 段 2: プレビューの中のリンクから来た時。
  if (o.kind === 'note') return '前のノートへ戻る'
  return `${{ inbox: '受信箱', history: '履歴', room: '部屋', files: '資料' }[o.kind]}へ戻る`
}

type LinkState = { kohakoLink?: unknown; back?: unknown; kohakoSnap?: unknown }
const asObject = (v: unknown): Record<string, unknown> =>
  v && typeof v === 'object' && !Array.isArray(v) ? (v as Record<string, unknown>) : {}

export class LinkNav {
  constructor(private readonly h: HistoryLike) {}
  private get s(): LinkState {
    return asObject(this.h.state) as LinkState
  }
  /** リンクから積んだ数（直接開いた・壊れた state は 0）。 */
  depth(): number {
    const d = this.s.kohakoLink
    return typeof d === 'number' && Number.isInteger(d) && d > 0 ? d : 0
  }
  /** `‹ 〇〇へ戻る` の文字。積んでいなければ出さない。 */
  backText(): string | undefined {
    const b = this.s.back
    return this.depth() > 0 && typeof b === 'string' ? b : undefined
  }
  /** 今の画面に残した、リンクを押す前の様子。 */
  snapshot(): Snapshot | undefined {
    const v = asObject(this.s.kohakoSnap)
    if (typeof v.scroll !== 'number' || !['inbox', 'history', null].includes(v.drawer as never)) return undefined
    return {
      drawer: v.drawer as Snapshot['drawer'],
      scroll: v.scroll,
      ...(typeof v.pane === 'number' ? { pane: v.pane } : {}),
    }
  }
  /** リンクを押した: 今の画面に様子を残してから、行き先を 1 つ積む。 */
  follow(url: string, from: Origin, snap: Snapshot, reviewTicket?: string): void {
    const depth = this.depth()
    this.h.replaceState({ ...asObject(this.h.state), kohakoSnap: snap }, '')
    this.h.pushState(
      {
        kohakoLink: depth + 1,
        ...(asObject(this.h.state).files ? { files: true } : {}),
        back: backLabel(from),
        ...(reviewTicket ? { reviewTicket } : {}),
      },
      '',
      url,
    )
  }
  /** 木からの選び直しは同じ履歴枠を使う。本文リンクの下からなら木まで戻って積み直す。 */
  file(url: string, sync?: () => void): void {
    const depth = this.depth()
    if (depth > 1) {
      if (sync) {
        window.addEventListener(
          'popstate',
          () => {
            if (location.hash === '#files') this.file(url, sync)
          },
          { once: true, capture: true },
        )
        this.closeAll()
        return
      }
      this.closeAll()
    }
    if (depth === 1) this.h.replaceState({ kohakoLink: 1, back: backLabel({ kind: 'files' }), files: true }, '', url)
    else this.h.pushState({ kohakoLink: 1, back: backLabel({ kind: 'files' }), files: true }, '', url)
    sync?.()
  }
  /** `‹ 〇〇へ戻る`（ブラウザーの戻ると同じ）。 */
  back(): void {
    this.h.go(-1)
  }
  /** `×`: 積んだ分を全部戻る。積んでいなければ何もせず false。 */
  closeAll(): boolean {
    const d = this.depth()
    if (d > 0) this.h.go(-d)
    return d > 0
  }
}

export const ARCHIVED_NOTE = '完了から日数がたったカードは盤から退避されます。票はそのまま読めます'
/** 票の欄の番号の横と「列」に出す場所。盤と票の status だけで決める（退避先のファイルは読まない）。 */
export function ticketPlace(
  columns: Pick<BoardColumn, 'name' | 'kind' | 'items'>[] | null,
  id: string,
  status: string | undefined,
): { label: string; column?: string; note?: string } {
  if (!columns) return { label: '―' }
  const has = (c: Pick<BoardColumn, 'items'>) => c.items.some((x) => x.type === 'ticket' && x.id === id)
  const col = columns.find((c) => c.kind !== 'archive' && has(c))
  if (col) return { label: col.name, column: col.name }
  if (columns.some((c) => c.kind === 'archive' && has(c))) return { label: 'アーカイブ' }
  return status?.trim().toLowerCase() === 'done'
    ? { label: '盤の外（完了済み）', note: ARCHIVED_NOTE }
    : { label: '盤にカードがありません' }
}
