import { must } from '../must'
import { attachJumpEnds } from './jumpends'
import { noteHash, obsidianNoteUrl, refreshNoteLinks, renderMarkdown, setBoardHome } from './markdown'
import type { NotePreview } from './notepreview'
import { LinkNav, type Origin, type Snapshot, ticketPlace } from './linknav'
import { incidentHash, type Incidents } from './incident'
import {
  type CreateState,
  createAllowed,
  createBody,
  createCheck,
  createMessage,
  createOpen,
  createStep,
} from './createTicket'
import {
  applyLocalMove,
  CLOSE_CHOICES,
  type MoveIntent,
  type MoveLane,
  moveAfter,
  moveBody,
  moveItems,
  moveMessage,
  moveOp,
  moveStore,
  moveTargets,
} from './moveUi'
import {
  type AssignIntent,
  assignAfter,
  assignBody,
  assignMessage,
  assignOp,
  assignStore,
  assignTarget,
} from './assignUi'
import { browserKV, type NoteRecord, noteStore } from './noteStore'
import {
  type EditField,
  type EditTarget,
  editBody,
  editMessage,
  editTarget,
  PRIORITY_CHOICES,
  titleAdoptAllowed,
  titleCheck,
  titleDraftApply,
} from './ticketEdit'
import { readTicketWide, writeTicketWide } from './ticketWide'
import {
  canStoreDrafts,
  EDIT_SECTIONS,
  type EditSection,
  SECTION_STORE_KIND,
  sectionBody,
  sectionCheck,
  sectionEditable,
  sectionInput,
  sectionMessage,
} from './sectionEdit'

/**
 * BOXP-982 段 1: 家の盤（閲覧のみ）。
 * 現行仕様: vault Projects/kohako-home/kanban-board-spec.md。画面は BOXP-973、文言は BOXP-974（W 番号）。
 * 盤は BFF が vault の Markdown をファイルのとおりに解析したものを読むだけで、家は盤を保存も書き換えもしない。
 */

export type BoardTicket = {
  type: 'ticket'
  id: string
  title: string
  priority: string | null
  assignee: string | null
  repos: string[]
  wait: { until?: string; tickets?: string[]; text?: string } | null
  doneAt: string | null
  duplicate: boolean
  done: boolean
  line: string
  lineNo: number
}
export type BoardItem =
  | BoardTicket
  | { type: 'text'; text: string; done: boolean; line: string; lineNo: number }
  | { type: 'unreadable'; line: string; lineNo: number }
export type BoardColumn = {
  name: string
  kind: 'rules' | 'lane' | 'archive' | 'unknown'
  count: number
  items: BoardItem[]
}
export type Board = { version: string; blocked: number; columns: BoardColumn[] }
export type Filter = 'all' | 'mine' | 'ai'

/** 本人の担当名（vault の決まり）。 */
export const OWNER = 'boxp'
const PAGE = 30
const STALE_MS = 60000

export function freshness(ageMs: number | null): { stale: boolean; text: string } {
  if (ageMs === null) return { stale: true, text: '古い情報（時刻不明）' }
  if (ageMs < 5000) return { stale: false, text: 'たった今確認' }
  if (ageMs <= STALE_MS) return { stale: false, text: `確認 ${Math.floor(ageMs / 1000)} 秒前` }
  const min = Math.floor(ageMs / 60000)
  return { stale: true, text: min < 60 ? `古い情報（${min}分前）` : `古い情報（${Math.floor(min / 60)}時間前）` }
}

export const boardEntryLabel = (blocked: number | null) => (blocked ? `盤、Blocked ${blocked} 件` : '盤')

export function boardHash(hash: string): { open: boolean; ticket?: string } {
  const m = /^#board(?:\/(.*))?$/.exec(hash)
  if (!m) return { open: false }
  return m[1] && /^BOXP-\d{1,6}$/.test(m[1]) ? { open: true, ticket: m[1] } : { open: true }
}

export const assigneeKind = (a: string | null) => (!a ? 'none' : a === OWNER ? 'owner' : 'ai')

export function priorityBadge(p: string | null): string | null {
  if (p === 'high') return '高'
  if (p === 'urgent' || p === 'critical') return '最優先'
  return null
}

const two = (n: number) => String(n).padStart(2, '0')
export function statusLine(
  column: string,
  item: BoardTicket,
  timeZone?: string,
): { kind: 'waiting' | 'reply' | 'working'; text: string } | null {
  if (column === 'Waiting' && item.wait) {
    if (item.wait.until) {
      const d = new Date(item.wait.until)
      if (!Number.isNaN(d.getTime())) {
        const parts = Object.fromEntries(
          new Intl.DateTimeFormat('en-US', {
            timeZone,
            month: 'numeric',
            day: 'numeric',
            hour: 'numeric',
            minute: 'numeric',
            hourCycle: 'h23',
          })
            .formatToParts(d)
            .map((p) => [p.type, p.value]),
        )
        return {
          kind: 'waiting',
          text: `${parts.month}/${parts.day} ${two(Number(parts.hour))}:${two(Number(parts.minute))} に再開`,
        }
      }
    }
    const tickets = item.wait.tickets ?? []
    if (tickets.length === 1) return { kind: 'waiting', text: `${tickets[0]} の完了待ち` }
    if (tickets.length > 1) return { kind: 'waiting', text: `${tickets[0]} ほか ${tickets.length - 1} 件の完了待ち` }
    return null
  }
  if (column === 'Blocked' && item.assignee === OWNER) return { kind: 'reply', text: 'あなたの返事待ち' }
  if (column === 'In Progress' && assigneeKind(item.assignee) === 'ai') return { kind: 'working', text: '作業中' }
  return null
}

export const initiallyCollapsed = (c: Pick<BoardColumn, 'name' | 'kind'>) =>
  c.kind === 'rules' || c.kind === 'archive' || (c.kind === 'lane' && c.name === 'Done')

export const moreLabel = (rest: number) => (rest >= PAGE ? `さらに ${PAGE} 枚表示` : `残り ${rest} 枚を表示`)

export function matchesFilter(item: BoardItem, filter: Filter, query: string): boolean {
  if (item.type === 'unreadable') return filter === 'all' && !query.trim()
  if (filter !== 'all') {
    if (item.type !== 'ticket') return false
    const kind = assigneeKind(item.assignee)
    if (filter === 'mine' ? kind !== 'owner' : kind !== 'ai') return false
  }
  const q = query.trim().toLowerCase()
  if (!q) return true
  const hay = item.type === 'ticket' ? [item.id, item.title, item.assignee ?? '', ...item.repos].join(' ') : item.text
  return hay.toLowerCase().includes(q)
}

const DOT: Record<string, string> = {
  Draft: '#9a8fb0',
  Backlog: '#a892cf',
  Ready: '#38b6c9',
  'In Progress': '#6b4fa0',
  Waiting: '#b88a2e',
  Blocked: '#d1486a',
  Done: '#6fa58a',
}
const columnLabel = (c: Pick<BoardColumn, 'name' | 'kind'>) => (c.kind === 'rules' ? 'Task Board（決まり）' : c.name)

/** 段 2a: 並べ替えられる列（作業中と Done は並べ替えない）。 */
export const reorderableLane = (name: string) => ['Draft', 'Backlog', 'Ready', 'Waiting', 'Blocked'].includes(name)
export type ReorderWhere = 'top' | 'up' | 'down'
const isCard = (x: BoardItem) => x.type !== 'unreadable'
/** 列のカード（票と文。読めない行は数えない）の並びから、runner へ送る before を決める。動かせなければ null。 */
export function reorderBefore(
  col: Pick<BoardColumn, 'items'>,
  line: string,
  where: ReorderWhere,
): { before: string | null } | null {
  const cards = col.items.filter(isCard)
  const i = cards.findIndex((x) => x.line === line)
  if (i < 0) return null
  if (where === 'top' || where === 'up') {
    if (i === 0) return null
    return { before: cards[where === 'top' ? 0 : i - 1].line }
  }
  if (i === cards.length - 1) return null
  return { before: i + 2 < cards.length ? cards[i + 2].line : null }
}
/** 画面の上で先に動かす（runner と同じ置き方。before=null なら最後のカードの後ろ）。元の列は変えない。 */
export function applyLocalReorder<C extends Pick<BoardColumn, 'items'>>(
  col: C,
  line: string,
  to: { before: string | null },
): C {
  const item = col.items.find((x) => isCard(x) && x.line === line)
  if (!item) return col
  const rest = col.items.filter((x) => x !== item)
  let at: number
  if (to.before === null) {
    const last = rest.map(isCard).lastIndexOf(true)
    at = last + 1
  } else {
    at = rest.findIndex((x) => isCard(x) && x.line === to.before)
    if (at < 0) return col
  }
  return { ...col, items: [...rest.slice(0, at), item, ...rest.slice(at)] }
}
type ApplyReply = { status: number; result?: string; reason?: string }
// 974 の W-87（競合の写し）。盤の形だけ（メモは held にしない）。
const W87_BOARD = '盤に競合の写しがあります。Obsidian でどちらを残すか決めるまで、書き込みを止めています。'
/** メモの結果の帯。メモは held にならない（runner は競合の写しがあっても追記する）。 */
export function noteMessage(r: ApplyReply): { text: string; alert: boolean } {
  if (r.status === 200 && r.result === 'applied') return { text: 'メモを追加しました', alert: false }
  return { text: 'メモを追加できませんでした', alert: true }
}
/** 書けたか分からない失敗（503・通信の失敗）だけ、次も同じ操作ID で送る。runner の返事が来たら次は新しい操作ID。 */
export function noteKeepsOp(r: ApplyReply): boolean {
  return !((r.status === 200 || r.status === 400) && typeof r.result === 'string')
}
/** 並べ替えの結果の帯（974 の W-70・W-74・W-75・W-82・W-87・W-89）。 */
export function reorderMessage(id: string, r: ApplyReply): { text: string; alert: boolean; tag?: string } {
  if (r.status === 200 && r.result === 'applied') return { text: `${id} の並び順を変えました`, alert: false }
  if (r.status === 200 && r.result === 'conflict')
    return {
      text: `${id} は先に更新されていました。最新の盤を表示しています`,
      alert: true,
      tag: '先に更新されていました。動かしていません',
    }
  if (r.status === 200 && r.result === 'held' && r.reason === 'conflict_copy') return { text: W87_BOARD, alert: true }
  if (r.status === 200 && r.result === 'held') return { text: `${id} は保留中のため動かしていません`, alert: true }
  if (r.status === 400 && r.result === 'rejected') return { text: 'この場所へは動かせません', alert: true }
  return { text: '通信が切れているため、今は動かせません', alert: true }
}
/** メモを送った後の入力欄の文。成功で送った文のままなら空、送信後に書き足されていれば残す、失敗はそのまま。 */
export function noteFieldAfter(sent: string, current: string, applied: boolean): string {
  return applied && current === sent ? '' : current
}
type NoteOp = { ticket: string; text: string; opId: string }
/** 送った後に残す下書き。失敗は欄の文、成功は書き足しがある時だけ。空なら無し（本文は正本にも台帳にも残らないので、開き直した欄はこれで戻す）。 */
export function noteDraftAfter(
  ticket: string,
  sent: string,
  current: string,
  applied: boolean,
): { ticket: string; text: string } | null {
  const text = noteFieldAfter(sent, current, applied)
  return text ? { ticket, text } : null
}
/** ページを離れる前に確かめるか。端末に保存できている時は確かめない（文は保存領域に残る）。保存できない時だけ、どれかの票に空でない下書きがあるか、メモを送信中なら確かめる。 */
const STALE_LEFT = '別のタブで書き換えられていました。最新を表示しています'
export function leaveNeedsConfirm(drafts: ReadonlyMap<string, string>, sending: boolean, stored: boolean): boolean {
  if (stored) return false
  if (sending) return true
  for (const t of drafts.values()) if (t) return true
  return false
}
/** メモの欄を作る時の文と読み取り専用か。送信中の票の欄は送った文で読み取り専用、そうでなければ下書き→失敗した文の順。 */
export function noteFieldInit(
  id: string,
  draft: { ticket: string; text: string } | null,
  op: NoteOp | null,
  sending: boolean,
): { text: string; locked: boolean } {
  if (sending && op?.ticket === id) return { text: op.text, locked: true }
  if (draft?.ticket === id) return { text: draft.text, locked: false }
  if (op?.ticket === id) return { text: op.text, locked: false }
  return { text: '', locked: false }
}
/** 操作ID（runner の形 [A-Za-z0-9_-]{8,64}）。 */
export const newOpId = () => `home-${crypto.randomUUID()}`

type Call = (path: string, init?: RequestInit) => Promise<{ status: number; data: Record<string, unknown> | null }>

/** BOXP-1017: リンクを押す前の画面の引き出し（受信箱・履歴）を覚えて、戻った時に開き直すための口。 */
export type Drawers = {
  current(): { drawer: Snapshot['drawer']; scroll: number }
  hideAll(): void
  show(drawer: 'inbox' | 'history', scroll: number): void
}
export function initBoard(opts: {
  call: Call
  openInbox: () => void
  drawers: Drawers
  now?: () => number
  preview?: NotePreview
  // BOXP-1043: Incident Board（盤の中で切り替える。閲覧のみ）。
  incidents?: Incidents
}) {
  const now = opts.now ?? Date.now
  const el = (id: string) => must(document.getElementById(id))
  const panel = el('board'),
    entry = el('board-open'),
    badge = el('board-badge'),
    cols = el('board-columns'),
    fresh = el('board-fresh'),
    staleBar = el('board-stale'),
    live = el('board-live'),
    search = el('board-search') as HTMLInputElement,
    pane = el('board-ticket'),
    paneBody = el('board-ticket-body'),
    readonlyTag = el('board-readonly'),
    band = el('board-band'),
    backBtn = el('board-ticket-back') as HTMLButtonElement,
    obsidianBtn = el('board-ticket-obsidian') as HTMLAnchorElement,
    wideBtn = el('board-ticket-wide') as HTMLButtonElement
  // BOXP-1207: 長い票の先頭・末尾へ移るボタン（送る所の兄弟）。
  const jump = attachJumpEnds(paneBody, el('board-ticket-jump') as HTMLButtonElement)
  // BOXP-1025: 広げる（PC）。端末に覚え、票を開いている間だけ効く（CSS は .board.with-ticket.ticket-wide）。
  // 押した状態は aria-pressed で示さず、名前（広げる／元の幅へ）で次の操作を示す。
  const setWide = (on: boolean) => {
    panel.classList.toggle('ticket-wide', on)
    wideBtn.textContent = on ? '元の幅へ' : '広げる'
    wideBtn.title = on ? '列を戻して元の幅で読む' : '列を隠して票を広く読む'
  }
  setWide(readTicketWide(browserKV()))
  // BOXP-1017: リンクから開いた時だけ履歴に積む。×・Esc は積んだ分を全部戻る。部屋へ は戻った後に引き出しを開き直さない。
  const nav = new LinkNav(history)
  let toRoom = false
  let board: Board | null = null,
    lastOk: number | null = null,
    failed = false,
    filter: Filter = 'all',
    query = '',
    openId: string | undefined,
    poll = 0,
    tick = 0,
    ticketSeq = 0,
    scrolled = false,
    // 段 2a: 書けるか（本人で適用口が開いている）、保存中の行、メモの操作ID（同じ文のやり直しは同じ ID）。
    writable = false,
    saving: string | null = null,
    bandTimer = 0,
    noteOp: NoteOp | null = null,
    // 送信中か（noteOp の票）と、いま画面にあるメモの欄（開き直すと作り直される）。
    noteSending = false,
    noteField: { ticket: string; area: HTMLTextAreaElement; send: HTMLButtonElement } | null = null,
    // 段 2b-1: 題名・優先度を送っている間か、題名の入力欄に残す文（conflict 等の後も開いたまま残す）。
    editSaving: string | null = null,
    // 題名の書きかけ（票ごと。ほかの票の操作・閉じるでは消さない。規則は titleDraftStep）。
    titleDrafts = new Map<string, string>()
  const cardTags = new Map<string, { text: string; until: number }>()
  // 段 2b-3a: やりかけの移動（返事が分からない・busy）を票ごとに 1 鍵 kohako-home-move:{票} で覚える。
  const moves = moveStore(browserKV())
  // 段 2b-3b: やりかけの担当の変更（返事が分からない・busy）を票ごとに 1 鍵 kohako-home-assign:{票} で覚える。
  const assigns = assignStore(browserKV())
  // 票ごとのメモの下書き（失敗した文・書きかけの文）。欄を作り直しても戻せるように画面で覚えておく。
  const noteDrafts = new Map<string, string>()
  // 端末への保存（案 D）: 1 件 1 鍵 kohako-home-note:{票}:{ページID}。このページの鍵だけを書く・消す。
  const pageId = crypto.randomUUID()
  const store = noteStore(browserKV(), pageId)
  // 段 2b-1: 題名の下書きも同じ規則で端末へ保存する（鍵は kohako-home-title:{票}:{ページID}）。
  const titleStore = noteStore(browserKV(), pageId, Date.now, 'title')
  let titleWarn: HTMLElement | null = null
  // 段 2b-2b: 列の頭の「＋」の入力欄（列ごと）。書きかけは kohako-home-create:{列}:{ページID} に保存する。
  const createStore = noteStore(browserKV(), pageId, Date.now, 'create')
  const createForms = new Map<string, { state: CreateState; priority: string }>()
  // 入力欄にフォーカスがある間は列を描き直さない（IME の変換中に欄を作り直さない）。外れた時に描き直す。
  let renderPending = false
  // 段 2b-2a: 本文の節の書きかけ（票 × 節ごと。規則は題名と同じ titleDraftStep、鍵は節ごとに分ける）。
  const secStores = Object.fromEntries(
    EDIT_SECTIONS.map((s) => [s, noteStore(browserKV(), pageId, Date.now, SECTION_STORE_KIND[s])]),
  ) as Record<EditSection, ReturnType<typeof noteStore>>
  const secDrafts = Object.fromEntries(EDIT_SECTIONS.map((s) => [s, new Map<string, string>()])) as Record<
    EditSection,
    Map<string, string>
  >
  const secWarns = new Map<EditSection, HTMLElement>()
  const saveSection = (sec: EditSection) => (id: string, text: string) => {
    const ok = secStores[sec].save(id, text)
    const w = secWarns.get(sec)
    if (w?.isConnected) w.hidden = secStores[sec].ok()
    return ok
  }
  const saveTitle = (id: string, text: string) => {
    const ok = titleStore.save(id, text)
    if (titleWarn) titleWarn.hidden = titleStore.ok()
    return ok
  }
  let storeWarn: HTMLElement | null = null
  const opFor = (id: string, text: string) =>
    noteOp && noteOp.ticket === id && noteOp.text === text ? noteOp.opId : undefined
  const setDraft = (id: string, d: { ticket: string; text: string } | null, opId?: string) => {
    if (d) noteDrafts.set(id, d.text)
    else noteDrafts.delete(id)
    store.save(id, d?.text ?? '', opId)
    if (storeWarn) storeWarn.hidden = store.ok()
  }
  const expanded = new Map<string, boolean>(),
    shown = new Map<string, number>()
  const colKey = (c: BoardColumn, i: number) => `${i}:${c.name}`

  function showBand(text: string, alert: boolean) {
    window.clearTimeout(bandTimer)
    band.textContent = text
    band.setAttribute('role', alert ? 'alert' : 'status')
    band.classList.toggle('alert', alert)
    band.hidden = false
    bandTimer = window.setTimeout(() => (band.hidden = true), 4000)
  }
  const isStale = () => lastOk === null || freshness(now() - lastOk).stale
  async function apply(body: Record<string, unknown>) {
    const r = await opts
      .call('board/apply', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify(body),
      })
      .catch(() => ({ status: 0, data: null }))
    return {
      status: r.status,
      result: typeof r.data?.result === 'string' ? r.data.result : undefined,
      reason: typeof r.data?.reason === 'string' ? r.data.reason : undefined,
      ticket: typeof r.data?.ticket === 'string' ? r.data.ticket : undefined,
    }
  }
  async function reorder(colIndex: number, item: BoardTicket, where: ReorderWhere) {
    const col = board?.columns[colIndex]
    if (!board || !col || saving || isStale()) return
    const to = reorderBefore(col, item.line, where)
    if (!to) return
    cardTags.delete(item.line)
    board = {
      ...board,
      columns: board.columns.map((c, i) => (i === colIndex ? applyLocalReorder(c, item.line, to) : c)),
    }
    saving = item.line
    render()
    const r = await apply({ op: 'reorder', op_id: newOpId(), lane: col.name, line: item.line, ...to })
    const m = reorderMessage(item.id, r)
    if (m.tag) cardTags.set(item.line, { text: m.tag, until: now() + 30000 })
    saving = null
    showBand(m.text, m.alert)
    await load()
  }

  async function move(colIndex: number, item: BoardTicket, m: MoveIntent) {
    if (!board?.columns[colIndex] || saving || isStale()) return
    const o = moveOp(moves.get(m.ticket), m, newOpId)
    moves.set(o.pending)
    cardTags.delete(item.line)
    board = { ...board, columns: applyLocalMove(board.columns, colIndex, item.line, m.to) }
    saving = item.line
    render()
    const r = await apply(moveBody(o.opId, m))
    const next = moveAfter(o.pending, r)
    if (next) moves.set(next)
    else moves.clear(m.ticket)
    const msg = moveMessage(m, r)
    if (msg.tag) cardTags.set(item.line, { text: msg.tag, until: now() + 30000 })
    saving = null
    showBand(msg.text, msg.alert)
    await load()
  }

  function badgeUpdate() {
    const n = board?.blocked ?? null
    badge.textContent = n ? String(n) : ''
    entry.setAttribute('aria-label', boardEntryLabel(n))
  }
  function freshUpdate() {
    const f = lastOk === null ? null : freshness(now() - lastOk)
    fresh.textContent = f ? f.text : ''
    fresh.classList.toggle('stale', !!f?.stale)
    staleBar.hidden = !(board && f?.stale)
  }

  // 段 2b-2b: 票を起こす。送る直前に記録へ操作ID を入れ（書けたか分からないまま閉じても同じ ID で送り直す）、
  // 確かな返事の後に外す。applied で閉じる。結果の帯を出して盤を読み直す。
  async function sendCreate(lane: string, title: string) {
    const f = createForms.get(lane)
    if (!f || f.state.sending) return
    if (isStale()) {
      showBand('盤を取得できていません。古い情報のあいだは動かせません。', true)
      return
    }
    if (!createStore.save(lane, f.state.text, f.state.opId)) {
      showBand('この端末に保存できないため、今は追加できません', true)
      return
    }
    const sending = createStep(f.state, { kind: 'send' }, newOpId) as CreateState
    createForms.set(lane, { ...f, state: sending })
    render(true)
    showBand('保存中…', false)
    const m = createMessage(lane, await apply(createBody(lane, title, f.priority, sending.opId)))
    const next = createStep(sending, { kind: 'reply', outcome: m.outcome }, newOpId)
    if (next) {
      createForms.set(lane, { ...f, state: next })
      // 分からない時は操作ID を残す（固定）。確かな返事の後は文だけ残す。
      createStore.save(lane, next.text, next.locked ? next.opId : undefined)
    } else {
      createForms.delete(lane)
      createStore.save(lane, '')
    }
    showBand(m.text, m.alert)
    await load()
    render(true)
  }
  function createForm(lane: string): HTMLElement {
    const f = must(createForms.get(lane))
    const st = f.state
    const form = document.createElement('form')
    form.className = 'bcreate'
    const input = document.createElement('input')
    input.type = 'text'
    input.placeholder = '題名を入力'
    input.setAttribute('aria-label', 'カードの題名')
    input.maxLength = 200
    input.value = st.text
    input.readOnly = st.locked || st.sending
    const err = document.createElement('p')
    err.className = 'bt-edit-error'
    err.setAttribute('role', 'alert')
    err.hidden = true
    const tags = document.createElement('div')
    tags.className = 'bcreate-tags'
    const who = document.createElement('span')
    who.className = 'btag who-owner'
    who.textContent = 'boxp'
    const prio = document.createElement('select')
    const label = (v: string) => PRIORITY_CHOICES.find((c) => c.value === v)?.label ?? v
    for (const c of PRIORITY_CHOICES) {
      const o = document.createElement('option')
      o.value = c.value
      o.textContent = `優先度 ${c.label}`
      prio.append(o)
    }
    prio.value = f.priority
    prio.disabled = st.locked || st.sending
    prio.setAttribute('aria-label', `優先度を変更（現在: ${label(f.priority)}）`)
    prio.addEventListener('change', () => {
      const cur = must(createForms.get(lane))
      createForms.set(lane, { ...cur, priority: prio.value })
      prio.setAttribute('aria-label', `優先度を変更（現在: ${label(prio.value)}）`)
    })
    tags.append(who, prio)
    const add = document.createElement('button')
    add.type = 'submit'
    add.textContent = '追加'
    add.disabled = st.sending
    const cancel = document.createElement('button')
    cancel.type = 'button'
    cancel.className = 'secondary'
    cancel.textContent = 'やめる'
    cancel.disabled = st.sending
    const row = document.createElement('div')
    row.className = 'bt-edit-row'
    row.append(cancel, add)
    const warn = document.createElement('p')
    warn.className = 'bt-note-warn'
    warn.setAttribute('role', 'alert')
    warn.textContent = 'この端末に保存できないため、今の入力は欄に入れませんでした'
    warn.hidden = true
    form.append(input, err, tags, row, warn)
    // 入力欄には端末に保存できた文しか置かない（本文の節と同じ判定）。
    input.addEventListener('input', () => {
      const cur = must(createForms.get(lane))
      const drafts = new Map(cur.state.text ? [[lane, cur.state.text]] : [])
      const r = sectionInput(drafts, lane, input.value, '', (l, t) => createStore.save(l, t))
      if (r.field !== input.value) input.value = r.field
      warn.hidden = r.error !== 'store'
      err.hidden = true
      createForms.set(lane, {
        ...cur,
        state: createStep(cur.state, { kind: 'input', text: r.field }, newOpId) as CreateState,
      })
    })
    cancel.addEventListener('click', () => {
      createForms.delete(lane)
      createStore.save(lane, '')
      render(true)
    })
    form.addEventListener('submit', (e) => {
      e.preventDefault()
      const cur = must(createForms.get(lane))
      if (cur.state.sending) return
      const c = createCheck(cur.state.text)
      if (c.kind === 'error') {
        err.textContent = c.text
        err.hidden = false
        return
      }
      void sendCreate(lane, c.to)
    })
    form.addEventListener('focusout', (e) => {
      if (renderPending && !form.contains(e.relatedTarget as Node | null)) window.setTimeout(() => render(), 0)
    })
    if (st.locked) {
      const note = document.createElement('p')
      note.className = 'bt-note-warn'
      note.textContent = '追加できたか確かめられませんでした。「追加」で同じ内容を送り直してください'
      form.append(note)
    }
    // 他のページ（再読み込み前・閉じたタブ）が残したカード。本人が「欄に入れる」か「捨てる」まで触らない。
    const recs = createStore.others(lane)
    if (recs.length) {
      const left = document.createElement('div')
      left.className = 'bt-note-left'
      const p = document.createElement('p')
      p.className = 'bt-note-left-title'
      p.textContent = 'この端末に残っている未送信のカード'
      const ul = document.createElement('ul')
      for (const rec of recs) {
        const li = document.createElement('li')
        const t = document.createElement('span')
        t.textContent = rec.text
        const put = document.createElement('button')
        put.type = 'button'
        put.textContent = '欄に入れる'
        put.addEventListener('click', () => {
          const cur = must(createForms.get(lane))
          if (cur.state.locked || !titleAdoptAllowed(cur.state.text || undefined, rec.text, cur.state.sending)) {
            showBand('入力中のカードがあります。やめるか追加してから入れてください', true)
            return
          }
          const res = createStore.adopt(lane, rec, '')
          if (!res.ok) {
            showBand(res.stale ? STALE_LEFT : '欄に入れられませんでした', true)
            render(true)
            return
          }
          // 操作ID 付き（送れたか分からなかった）なら、その ID で固定する。
          createForms.set(lane, {
            priority: 'medium',
            state: createOpen(cur.state.opId, res.opId ? { text: res.text, opId: res.opId } : { text: res.text }),
          })
          render(true)
        })
        const drop = document.createElement('button')
        drop.type = 'button'
        drop.textContent = '捨てる'
        drop.addEventListener('click', () => {
          if (!createStore.discard(rec)) showBand(STALE_LEFT, true)
          render(true)
        })
        li.append(t, put, drop)
        ul.append(li)
      }
      left.append(p, ul)
      form.append(left)
    }
    return form
  }

  function cardEl(col: BoardColumn, item: BoardItem): HTMLElement {
    const li = document.createElement('li')
    if (item.type === 'unreadable') {
      li.className = 'bcard unreadable'
      const tag = document.createElement('span')
      tag.className = 'btag'
      tag.textContent = '読めない行'
      tag.title = '書式を読み取れなかった行です。内容を消さずに表示しています'
      const code = document.createElement('code')
      code.textContent = item.line
      li.append(tag, code)
      return li
    }
    if (item.type === 'text') {
      li.className = 'bcard textcard'
      li.textContent = item.text
      return li
    }
    const btn = document.createElement('button')
    btn.type = 'button'
    btn.className = `bcard ticket prio-${item.priority ?? 'none'}${item.done ? ' done' : ''}${item.id === openId ? ' selected' : ''}`
    btn.dataset.id = item.id
    const head = document.createElement('span')
    head.className = 'bcard-head'
    const id = document.createElement('span')
    id.className = 'bid'
    id.textContent = item.id
    head.append(id)
    const pb = priorityBadge(item.priority)
    if (pb) {
      const b = document.createElement('span')
      b.className = `btag prio${pb === '最優先' ? ' urgent' : ''}`
      b.textContent = pb
      head.append(b)
    }
    if (item.duplicate) {
      const b = document.createElement('span')
      b.className = 'btag dup'
      b.textContent = '重複'
      head.append(b)
    }
    const title = document.createElement('span')
    title.className = 'btitle'
    title.textContent = item.title
    btn.append(head, title)
    const st = statusLine(col.name, item)
    if (st) {
      const s = document.createElement('span')
      s.className = `bstatus ${st.kind}`
      s.textContent = st.text
      btn.append(s)
    }
    const tags = document.createElement('span')
    tags.className = 'btags'
    const who = assigneeKind(item.assignee)
    const a = document.createElement('span')
    a.className = `btag who-${who}`
    a.textContent = who === 'none' ? '担当なし' : who === 'ai' ? `✦ ${item.assignee}` : (item.assignee ?? '')
    tags.append(a)
    for (const r of item.repos) {
      const t = document.createElement('span')
      t.className = 'btag repo'
      t.textContent = r
      tags.append(t)
    }
    btn.append(tags)
    const spoken = [item.id, pb ? `優先度 ${pb}` : '', item.title, `担当 ${a.textContent}`, st?.text ?? '']
    btn.setAttribute('aria-label', spoken.filter(Boolean).join('、'))
    btn.addEventListener('click', () => openTicket(item.id))
    if (saving === item.line) {
      btn.classList.add('saving')
      const sv = document.createElement('span')
      sv.className = 'btag saving'
      sv.textContent = '保存中…'
      head.append(sv)
    }
    const tag = cardTags.get(item.line)
    if (tag && tag.until > now()) {
      const c = document.createElement('span')
      c.className = 'bstatus conflict'
      c.textContent = tag.text
      btn.append(c)
    }
    li.append(btn)
    if (writable && col.kind === 'lane') li.append(menuEl(col, item))
    return li
  }

  function menuEl(col: BoardColumn, item: BoardTicket): HTMLElement {
    const wrap = document.createElement('div')
    wrap.className = 'bmenu-wrap'
    const more = document.createElement('button')
    more.type = 'button'
    more.className = 'ghost bmenu-open'
    more.textContent = '⋯'
    more.setAttribute('aria-label', `${item.id} のメニュー`)
    more.setAttribute('aria-expanded', 'false')
    const menu = document.createElement('div')
    menu.className = 'bmenu'
    menu.setAttribute('role', 'menu')
    menu.hidden = true
    const colIndex = board?.columns.indexOf(col) ?? -1
    const filtering = filter !== 'all' || !!query.trim()
    const stale = isStale()
    const item_ = (label: string, onClick: () => void, disabled: string | false, closes = true) => {
      const b = document.createElement('button')
      b.type = 'button'
      b.setAttribute('role', 'menuitem')
      b.textContent = label
      if (disabled !== false) {
        b.disabled = true
        if (disabled) b.title = disabled
      }
      b.addEventListener('click', (e) => {
        if (closes) {
          menu.hidden = true
          more.setAttribute('aria-expanded', 'false')
        } else e.stopPropagation()
        onClick()
      })
      menu.append(b)
      return b
    }
    if (reorderableLane(col.name) && !item.duplicate) {
      const why = (where: ReorderWhere): string | false =>
        filtering
          ? '絞り込み中は並べ替えできません'
          : stale
            ? '盤を取得できていません。古い情報のあいだは動かせません。'
            : saving
              ? '保存中…'
              : reorderBefore(col, item.line, where)
                ? false
                : ''
      item_('いちばん上へ', () => void reorder(colIndex, item, 'top'), why('top'))
      item_('上へ', () => void reorder(colIndex, item, 'up'), why('up'))
      item_('下へ', () => void reorder(colIndex, item, 'down'), why('down'))
    }
    const mv = moveItems(col, item, writable)
    const moveWhy = stale ? '盤を取得できていません。古い情報のあいだは動かせません。' : saving ? '保存中…' : false
    const intent = (to: MoveLane, close?: (typeof CLOSE_CHOICES)[number]): MoveIntent => ({
      ticket: item.id,
      lane: col.name,
      line: item.line,
      to,
      ...(close ? { close: close.close, ...(close.reason ? { reason: close.reason } : {}) } : {}),
    })
    const closeMenu = () => {
      menu.hidden = true
      more.setAttribute('aria-expanded', 'false')
    }
    // S4・S10 は列の枠で切れないよう画面に固定して出す（幅 720px 以下は CSS で下からのシート）。
    const place = () => {
      if (window.innerWidth <= 720) return
      const r = more.getBoundingClientRect()
      const w = menu.offsetWidth
      const h = menu.offsetHeight
      menu.style.left = `${Math.max(8, Math.min(r.right - w, window.innerWidth - w - 8))}px`
      menu.style.top = `${Math.max(8, Math.min(r.bottom + 4, window.innerHeight - h - 8))}px`
    }
    const doneView = () => {
      menu.replaceChildren()
      menu.setAttribute('role', 'dialog')
      menu.setAttribute('aria-label', 'Done へ動かす')
      menu.classList.add('bmove')
      const h = document.createElement('p')
      h.className = 'bmove-title'
      h.textContent = 'Done へ動かす'
      const group = document.createElement('div')
      group.setAttribute('role', 'radiogroup')
      group.setAttribute('aria-label', 'Done へ動かす')
      const name = `bmove-${item.id}`
      CLOSE_CHOICES.forEach((c, i) => {
        const l = document.createElement('label')
        const r = document.createElement('input')
        r.type = 'radio'
        r.name = name
        r.value = String(i)
        r.checked = i === 0
        l.append(r, ` ${c.label}`)
        group.append(l)
      })
      const n = document.createElement('p')
      n.className = 'bmove-note'
      n.textContent = '取りやめの理由は Notes に記録されます'
      const go = document.createElement('button')
      go.type = 'button'
      go.textContent = 'Done へ動かす'
      go.addEventListener('click', () => {
        const i = Number(group.querySelector<HTMLInputElement>('input:checked')?.value ?? '0')
        closeMenu()
        void move(colIndex, item, intent('Done', CLOSE_CHOICES[i]))
      })
      const cancel = document.createElement('button')
      cancel.type = 'button'
      cancel.className = 'secondary'
      cancel.textContent = 'やめる'
      cancel.addEventListener('click', () => {
        closeMenu()
        more.focus()
      })
      const acts = document.createElement('div')
      acts.className = 'bmove-acts'
      acts.append(go, cancel)
      menu.append(h, group, n, acts)
      place()
      group.querySelector<HTMLInputElement>('input:checked')?.focus()
    }
    const lanesView = () => {
      menu.replaceChildren()
      menu.classList.add('bmove')
      const h = document.createElement('p')
      h.className = 'bmove-title'
      h.textContent = 'どの列へ動かしますか'
      menu.append(h)
      for (const t of moveTargets(col.name)) {
        const b = document.createElement('button')
        b.type = 'button'
        b.setAttribute('role', 'menuitem')
        b.className = 'bmove-lane'
        const nm = document.createElement('span')
        nm.textContent = t.lane
        b.append(nm)
        if (t.current) {
          const c = document.createElement('span')
          c.className = 'bmove-sub'
          c.textContent = '今ここ'
          c.setAttribute('aria-label', '現在の列')
          b.append(c)
          b.disabled = true
        } else if (t.note) {
          const c = document.createElement('span')
          c.className = 'bmove-sub'
          c.textContent = t.note
          b.append(c)
        }
        b.addEventListener('click', () => {
          if (t.lane === 'Done') return doneView()
          closeMenu()
          void move(colIndex, item, intent(t.lane))
        })
        menu.append(b)
      }
      place()
      menu.querySelector<HTMLButtonElement>('button:not(:disabled)')?.focus()
    }
    if (mv.move) {
      // 押してもメニューを閉じず、中身を S4 に入れ替える
      item_('移動', lanesView, moveWhy, false).setAttribute('aria-label', '別の列へ移動')
    }
    if (mv.done) {
      item_('Done へ（完了・取りやめ）', doneView, moveWhy, false)
    }
    item_(
      'メモを追加',
      () =>
        void openTicket(item.id).then(() => paneBody.querySelector<HTMLTextAreaElement>('.bt-note textarea')?.focus()),
      false,
    )
    const initial = [...menu.children]
    menu.addEventListener('focusout', (e) => {
      if (renderPending && !menu.contains(e.relatedTarget as Node | null)) window.setTimeout(() => render(), 0)
    })
    more.addEventListener('click', (e) => {
      e.stopPropagation()
      if (menu.hidden && menu.classList.contains('bmove')) {
        // 開き直す時は S4・S10 から元の項目に戻す
        menu.replaceChildren(...initial)
        menu.classList.remove('bmove')
        menu.setAttribute('role', 'menu')
        menu.removeAttribute('aria-label')
        menu.style.left = ''
        menu.style.top = ''
      }
      menu.hidden = !menu.hidden
      more.setAttribute('aria-expanded', String(!menu.hidden))
      if (!menu.hidden) menu.querySelector<HTMLButtonElement>('button:not(:disabled)')?.focus()
    })
    menu.addEventListener('keydown', (e) => {
      if (e.key === 'Escape') {
        e.stopPropagation()
        menu.hidden = true
        more.setAttribute('aria-expanded', 'false')
        more.focus()
      }
    })
    wrap.append(more, menu)
    return wrap
  }

  function render(force = false) {
    // 段 2b-3a: 移動の選ぶ欄（S4・S10）を開いている間も同じく待つ。
    if (!force && document.activeElement?.closest('.bcreate, .bmove')) {
      renderPending = true
      return
    }
    renderPending = false
    if (!board) {
      cols.replaceChildren()
      if (failed) {
        const box = document.createElement('div')
        box.className = 'board-error'
        box.setAttribute('role', 'alert')
        const p = document.createElement('p')
        p.textContent = '盤を取得できませんでした'
        const hint = document.createElement('p')
        hint.className = 'muted'
        hint.textContent = '時間をおいて「読み直す」をお試しください。'
        const again = document.createElement('button')
        again.type = 'button'
        again.textContent = '読み直す'
        again.addEventListener('click', () => void load())
        box.append(p, hint, again)
        cols.append(box)
      }
      return
    }
    const filtering = filter !== 'all' || !!query.trim()
    const nodes = board.columns.map((c, i) => {
      const key = colKey(c, i)
      const open = expanded.get(key) ?? !initiallyCollapsed(c)
      const sec = document.createElement('section')
      sec.className = `bcol kind-${c.kind}${open ? '' : ' collapsed'}`
      sec.dataset.column = c.name
      sec.style.setProperty('--dot', DOT[c.name] ?? '#c9bedb')
      const visible = c.items.filter((it) => matchesFilter(it, filter, query))
      const head = document.createElement('button')
      head.type = 'button'
      head.className = 'bcol-head'
      head.setAttribute('aria-expanded', String(open))
      const name = document.createElement('span')
      name.className = 'bcol-name'
      name.textContent = columnLabel(c)
      const count = document.createElement('span')
      count.className = 'bcol-count'
      count.textContent = filtering
        ? `${visible.filter((x) => x.type !== 'unreadable').length} / ${c.count}`
        : String(c.count)
      head.append(name, count)
      head.setAttribute(
        'aria-label',
        open
          ? `${columnLabel(c)}、${c.count} 枚`
          : `${c.kind === 'rules' ? 'Task Board 決まり' : c.name}、${c.count} ${c.kind === 'rules' ? '件' : '枚'}、折りたたんでいます`,
      )
      head.addEventListener('click', () => {
        expanded.set(key, !open)
        render()
      })
      sec.append(head)
      if (!open) return sec
      if (c.kind === 'lane' && c.name === 'Ready') {
        const note = document.createElement('p')
        note.className = 'bcol-note'
        note.textContent = '上から順が着手の目安'
        sec.append(note)
      }
      const canCreate =
        c.kind === 'lane' &&
        createAllowed({ writable, stale: isStale(), open, canStore: canStoreDrafts(browserKV()), lane: c.name })
      if (canCreate) {
        const add = document.createElement('button')
        add.type = 'button'
        add.className = 'ghost bcol-add'
        add.textContent = '＋'
        add.setAttribute('aria-label', `${c.name} にカードを追加`)
        add.addEventListener('click', () => {
          if (!createForms.has(c.name)) createForms.set(c.name, { state: createOpen(newOpId()), priority: 'medium' })
          render(true)
          cols.querySelector<HTMLInputElement>(`[data-column="${c.name}"] .bcreate input`)?.focus()
        })
        sec.append(add)
        // 欄を開いた列か、この端末に残っている未送信のカードがある列は、いちばん上に入力欄を出す。
        if (!createForms.has(c.name) && createStore.others(c.name).length)
          createForms.set(c.name, { state: createOpen(newOpId()), priority: 'medium' })
        if (createForms.has(c.name)) sec.append(createForm(c.name))
      }
      const list = document.createElement('ol')
      list.className = 'bcol-list'
      const limit = shown.get(key) ?? PAGE
      const paged = c.kind === 'archive' || (c.kind === 'lane' && c.name === 'Done')
      const items = paged ? visible.slice(0, limit) : visible
      for (const it of items) list.append(cardEl(c, it))
      sec.append(list)
      if (!visible.length) {
        const empty = document.createElement('p')
        empty.className = 'bcol-empty'
        empty.textContent = c.items.length ? '合うカードはありません' : 'カードはありません'
        sec.append(empty)
      }
      if (paged && visible.length > items.length) {
        const more = document.createElement('button')
        more.type = 'button'
        more.className = 'secondary bcol-more'
        more.textContent = moreLabel(visible.length - items.length)
        more.addEventListener('click', () => {
          shown.set(key, limit + PAGE)
          render()
        })
        sec.append(more)
      }
      return sec
    })
    const keep = cols.scrollLeft
    cols.replaceChildren(...nodes)
    cols.scrollLeft = keep
    if (!scrolled) {
      scrolled = true
      // 開いた時は Blocked が見える位置にする（スマホでは最初の列が Blocked）。
      const blocked = cols.querySelector<HTMLElement>('[data-column="Blocked"]')
      if (blocked)
        cols.scrollLeft = Math.max(
          0,
          blocked.offsetLeft - (matchMedia('(max-width: 720px)').matches ? 12 : cols.clientWidth / 2),
        )
    }
  }

  async function load() {
    // 保存中は読み直しを待たせる（画面で先に動かした位置を、結果の前に上書きしない）。結果の後に必ず読み直す。
    if (saving) return
    try {
      const r = await opts.call('board')
      const data = r.data as { state?: string; board?: Board; error?: string; writable?: boolean } | null
      // 読み取り口が未設定（段 1 の配備前）なら入口を出さない。
      entry.hidden = r.status === 503 && data?.error === 'board_disabled'
      // 盤が使える間だけ、票と盤のリンクを家の中で開く形にする（変わったら表示済みのリンクも描き直す）。
      if (setBoardHome(!entry.hidden)) refreshNoteLinks(document)
      if (r.status === 200 && data?.state === 'ok' && data.board) {
        const changed = !!board && board.version !== data.board.version
        board = data.board
        writable = data.writable === true
        readonlyTag.hidden = writable
        lastOk = now()
        failed = false
        if (changed) live.textContent = '盤が更新されました'
        render()
      } else {
        failed = true
        if (!board) render()
      }
    } catch {
      failed = true
      if (!board) render()
    }
    badgeUpdate()
    freshUpdate()
  }

  function section(id: string, name: string, body: string, locked: boolean) {
    const s = document.createElement('section')
    s.className = 'bt-section'
    s.dataset.section = name
    const h = document.createElement('h3')
    h.textContent = name
    if (locked) {
      const lock = document.createElement('span')
      lock.className = 'btag lock'
      lock.textContent = '閲覧のみ'
      lock.title = 'この項目は盤から変更できません'
      h.append(lock)
    }
    const content = document.createElement('div')
    content.className = 'md'
    // BOXP-1045: 埋め込み画像は票のパスを基準に vault の中だけ探す。
    content.append(renderMarkdown(body || '（空）', document, { base: `Tickets/${id}.md` }))
    // BOXP-1025: Notes は点を消して囲むので、一覧として読み上げられるよう role=list を付ける。
    if (name === 'Notes')
      for (const ul of Array.from(content.querySelectorAll(':scope > ul'))) ul.setAttribute('role', 'list')
    s.append(h, content)
    return s
  }

  function headUpdate(id: string | undefined) {
    const back = nav.backText()
    backBtn.hidden = !back
    backBtn.textContent = back ?? ''
    if (id) {
      obsidianBtn.href = obsidianNoteUrl(`Tickets/${id}.md`)
      obsidianBtn.title = `Obsidianで開く: Tickets/${id}.md`
    }
    obsidianBtn.hidden = !id
  }
  async function openTicket(id: string, fromHash = false, scrollTo?: number) {
    openId = id
    headUpdate(id)
    if (!fromHash && location.hash !== `#board/${id}`) history.replaceState(history.state, '', `#board/${id}`)
    for (const b of Array.from(cols.querySelectorAll<HTMLElement>('.bcard.ticket')))
      b.classList.toggle('selected', b.dataset.id === id)
    pane.hidden = false
    panel.classList.add('with-ticket')
    // BOXP-1025: 広げた状態でキーボードからカードを開くと列が隠れてフォーカスが落ちるので、欄へ移す（Esc を盤で受ける）。
    if (cols.contains(document.activeElement) && cols.getClientRects().length === 0) pane.focus({ preventScroll: true })
    const seq = ++ticketSeq
    paneBody.replaceChildren()
    const loading = document.createElement('p')
    loading.className = 'muted'
    loading.textContent = '読み込み中…'
    paneBody.append(loading)
    const r = await opts.call(`board/tickets/${encodeURIComponent(id)}`).catch(() => ({ status: 0, data: null }))
    if (seq !== ticketSeq) return
    headUpdate(id)
    const t = (
      r.data as {
        ticket?: {
          id: string
          title: string
          fields: Record<string, string>
          sections: { name: string; body: string; locked: boolean }[]
        }
      } | null
    )?.ticket
    paneBody.replaceChildren()
    if (r.status !== 200 || !t) {
      const p = document.createElement('p')
      p.setAttribute('role', 'alert')
      p.textContent = r.status === 404 ? '票が見つかりませんでした' : '票を取得できませんでした'
      paneBody.append(p)
      return
    }
    const where = ticketPlace(board?.columns ?? null, id, t.fields.status),
      col = where.column ? board?.columns.find((c) => c.kind !== 'archive' && c.name === where.column) : undefined
    const head = document.createElement('p')
    head.className = 'bt-id'
    head.textContent = `${t.id}${board ? ` · ${where.label}` : ''}`
    const h = document.createElement('h2')
    h.className = 'bt-title'
    h.textContent = t.title
    paneBody.append(head, h)
    const target = writable && !isStale() ? editTarget(board, t.id) : null
    if (target) paneBody.append(titleEdit(t.id, target))
    if (where.note) {
      const note = document.createElement('p')
      note.className = 'bt-note'
      note.textContent = where.note
      paneBody.append(note)
    }
    if (col?.name === 'Blocked' && t.fields.assignee === OWNER) {
      const ask = document.createElement('div')
      ask.className = 'bt-ask'
      const p = document.createElement('span')
      p.textContent = 'あなたの返事待ちです'
      const go = document.createElement('button')
      go.type = 'button'
      go.textContent = '通知を開いて答える'
      go.title = '受信箱の通知から判断・承認を回答します'
      go.addEventListener('click', () => opts.openInbox())
      ask.append(p, go)
      paneBody.append(ask)
    }
    const dl = document.createElement('dl')
    dl.className = 'bt-fields'
    // BOXP-1025: 項目ごとに札（div）で包む。dl の中の div は HTML で許される。
    const chip = (dt: HTMLElement, dd: HTMLElement) => {
      const d = document.createElement('div')
      d.className = 'bt-field'
      d.append(dt, dd)
      dl.append(d)
    }
    const field = (k: string, v: string) => {
      const dt = document.createElement('dt')
      dt.textContent = k
      const dd = document.createElement('dd')
      dd.textContent = v
      chip(dt, dd)
    }
    field('列', where.label)
    if (target?.priority) {
      const dt = document.createElement('dt')
      dt.textContent = '優先度'
      const dd = document.createElement('dd')
      dd.append(prioritySelect(t.id, target, target.priority))
      chip(dt, dd)
    } else field('優先度', t.fields.priority ?? '―')
    const mine = assignTarget(board, t.id, t.fields.assignee, { writable, stale: isStale() })
    if (mine) {
      const dt = document.createElement('dt')
      dt.textContent = '担当'
      const dd = document.createElement('dd')
      dd.append(mine.from, ' ', assignButton(mine))
      chip(dt, dd)
    } else field('担当', t.fields.assignee ?? '担当なし')
    field('repo', t.fields.repo ?? '―')
    paneBody.append(dl)
    // 段 2b-2a: 本文の節の編集は、下書きを端末に保存できる時だけ出す（fail-closed）。
    const canStore = target ? canStoreDrafts(browserKV()) : false
    let noStoreShown = false
    for (const s of t.sections) {
      if (target && sectionEditable(s.name) && !s.locked) {
        if (canStore) {
          paneBody.append(sectionEditor(t.id, target, s.name, s.body))
          continue
        }
        if (!noStoreShown) {
          noStoreShown = true
          const p = document.createElement('p')
          p.className = 'bt-note-warn'
          p.textContent = 'この端末には下書きを保存できないため、本文は Obsidian で編集してください'
          paneBody.append(p)
        }
      }
      paneBody.append(section(t.id, s.name, s.body, s.locked))
    }
    if (writable) paneBody.append(noteForm(t.id))
    if (scrollTo !== undefined) paneBody.scrollTop = scrollTo
  }

  // 段 2b-1: 題名・優先度を送る。結果の帯を出し、盤と票を読み直す。
  async function sendEdit(id: string, target: EditTarget, field: EditField, to: string): Promise<boolean> {
    const body = editBody(id, target, field, to, newOpId())
    if (!body || editSaving !== null) return false
    if (isStale()) {
      showBand('盤を取得できていません。古い情報のあいだは動かせません。', true)
      return false
    }
    editSaving = id
    showBand('保存中…', false)
    const m = editMessage(id, field, await apply(body))
    editSaving = null
    // 題名は送った文のままなら入力欄を閉じる。書き足していれば残す（W-85）。
    if (field === 'title')
      titleDrafts = titleDraftApply(titleDrafts, { kind: 'result', id, to, applied: m.applied }, saveTitle)
    showBand(m.text, m.alert)
    await load()
    if (openId === id) await openTicket(id)
    return m.applied
  }
  // 段 2b-3b: 担当を本人へ戻す。結果の帯を出し、盤と票を読み直す。
  async function sendAssign(a: AssignIntent) {
    if (editSaving !== null || saving) return
    if (isStale()) {
      showBand('盤を取得できていません。古い情報のあいだは動かせません。', true)
      return
    }
    const o = assignOp(assigns.get(a.ticket), a, newOpId)
    assigns.set(o.pending)
    editSaving = a.ticket
    showBand('保存中…', false)
    const r = await apply(assignBody(o.opId, a))
    const next = assignAfter(o.pending, r)
    if (next) assigns.set(next)
    else assigns.clear(a.ticket)
    editSaving = null
    const m = assignMessage(a.ticket, r)
    showBand(m.text, m.alert)
    await load()
    if (openId === a.ticket) await openTicket(a.ticket)
  }
  function assignButton(a: AssignIntent): HTMLButtonElement {
    const b = document.createElement('button')
    b.type = 'button'
    b.className = 'secondary bt-assign'
    b.textContent = '自分の担当にする'
    b.setAttribute('aria-label', `担当を boxp に変える（現在: ${a.from}）`)
    b.disabled = editSaving !== null
    b.addEventListener('click', () => {
      b.disabled = true
      void sendAssign(a).then(() => {
        if (b.isConnected) b.disabled = editSaving !== null
      })
    })
    return b
  }
  function prioritySelect(id: string, target: EditTarget, current: string): HTMLSelectElement {
    const sel = document.createElement('select')
    sel.className = 'bt-priority'
    const label = PRIORITY_CHOICES.find((c) => c.value === current)?.label ?? current
    sel.setAttribute('aria-label', `優先度を変更（現在: ${label}）`)
    if (!PRIORITY_CHOICES.some((c) => c.value === current)) {
      const o = document.createElement('option')
      o.value = current
      o.textContent = current
      sel.append(o)
    }
    for (const c of PRIORITY_CHOICES) {
      const o = document.createElement('option')
      o.value = c.value
      o.textContent = c.label
      sel.append(o)
    }
    sel.value = current
    sel.disabled = editSaving === id
    sel.addEventListener('change', () => {
      const to = sel.value
      if (to === current) return
      sel.disabled = true
      // 結果の後は票を開き直して欄を作り直す（applied 以外は今の値に戻る）。送らなかった時だけここで戻す。
      void sendEdit(id, target, 'priority', to).then(() => {
        if (sel.isConnected) {
          sel.value = current
          sel.disabled = editSaving === id
        }
      })
    })
    return sel
  }
  function titleEdit(id: string, target: EditTarget): HTMLElement {
    const wrap = document.createElement('div')
    wrap.className = 'bt-title-edit'
    const startBtn = document.createElement('button')
    startBtn.type = 'button'
    startBtn.className = 'bt-edit'
    startBtn.textContent = '編集'
    startBtn.setAttribute('aria-label', '題名を編集')
    const form = document.createElement('form')
    const input = document.createElement('input')
    input.type = 'text'
    input.setAttribute('aria-label', '題名')
    const err = document.createElement('p')
    err.className = 'bt-edit-error'
    err.setAttribute('role', 'alert')
    err.hidden = true
    const save = document.createElement('button')
    save.type = 'submit'
    save.textContent = '保存'
    const cancel = document.createElement('button')
    cancel.type = 'button'
    cancel.className = 'secondary'
    cancel.textContent = 'やめる'
    const row = document.createElement('div')
    row.className = 'bt-edit-row'
    row.append(save, cancel)
    form.append(input, err, row)
    const show = (editing: boolean) => {
      startBtn.hidden = editing
      form.hidden = !editing
    }
    const draft = titleDrafts.get(id)
    input.value = draft ?? target.title
    show(draft !== undefined)
    save.disabled = editSaving === id
    startBtn.addEventListener('click', () => {
      input.value = target.title
      err.hidden = true
      show(true)
      input.focus()
    })
    cancel.addEventListener('click', () => {
      titleDrafts = titleDraftApply(titleDrafts, { kind: 'cancel', id }, saveTitle)
      err.hidden = true
      show(false)
    })
    input.addEventListener('input', () => {
      // 入力し直したら、前の保存で出した欄の下の注意を消す（見た目の手直し）。
      err.hidden = true
      titleDrafts = titleDraftApply(titleDrafts, { kind: 'input', id, text: input.value }, saveTitle)
    })
    form.addEventListener('submit', (e) => {
      e.preventDefault()
      const c = titleCheck(input.value, target.title)
      if (c.kind === 'error') {
        err.textContent = c.text
        err.hidden = false
        return
      }
      err.hidden = true
      if (c.kind === 'same') {
        titleDrafts = titleDraftApply(titleDrafts, { kind: 'same', id }, saveTitle)
        show(false)
        return
      }
      // 別の票を送っている間は送らず、保存は押せるまま・文も残す。
      if (editSaving !== null) {
        showBand('保存中…', false)
        return
      }
      // 結果が返るまでと applied 以外では、自分の文を残す（W-85）。
      titleDrafts = titleDraftApply(titleDrafts, { kind: 'input', id, text: input.value }, saveTitle)
      save.disabled = true
      void sendEdit(id, target, 'title', c.to)
    })
    const warn = document.createElement('p')
    warn.className = 'bt-note-warn'
    warn.setAttribute('role', 'alert')
    warn.textContent = 'この端末には下書きを保存できません。保存が済むまで、この画面を閉じないでください'
    warn.hidden = titleStore.ok()
    titleWarn = warn
    // 他のページ（再読み込み前・閉じたタブ）が残した題名。本人が「欄に入れる」か「捨てる」まで触らない。
    const left = document.createElement('div')
    left.className = 'bt-note-left'
    const renderLeft = () => {
      left.replaceChildren()
      const recs = titleStore.others(id)
      if (!recs.length) return
      const h = document.createElement('p')
      h.className = 'bt-note-left-title'
      h.textContent = 'この端末に残っている未保存の題名'
      const ul = document.createElement('ul')
      for (const rec of recs) ul.append(leftItem(rec))
      left.append(h, ul)
    }
    const leftItem = (rec: NoteRecord) => {
      const li = document.createElement('li')
      const t = document.createElement('span')
      t.textContent = rec.text.length > 60 ? `${rec.text.slice(0, 60)}…` : rec.text
      const put = document.createElement('button')
      put.type = 'button'
      put.textContent = '欄に入れる'
      put.addEventListener('click', () => {
        if (!titleAdoptAllowed(titleDrafts.get(id), rec.text, editSaving === id)) {
          showBand('入力中の題名があります。やめるか保存してから入れてください', true)
          return
        }
        // 題名は 1 行なので、つながずに置き換える（先に自分の鍵へ書いてから相手に済みの印）。
        const res = titleStore.adopt(id, rec, '')
        if (!res.ok) {
          showBand(res.stale ? STALE_LEFT : '欄に入れられませんでした', true)
          warn.hidden = titleStore.ok()
          renderLeft()
          return
        }
        input.value = res.text
        titleDrafts = new Map(titleDrafts).set(id, res.text)
        err.hidden = true
        show(true)
        renderLeft()
      })
      const drop = document.createElement('button')
      drop.type = 'button'
      drop.textContent = '捨てる'
      drop.addEventListener('click', () => {
        if (!titleStore.discard(rec)) showBand(STALE_LEFT, true)
        renderLeft()
      })
      li.append(t, put, drop)
      return li
    }
    renderLeft()
    wrap.append(startBtn, form, warn, left)
    return wrap
  }

  // 段 2b-2a: 本文の節を送る。結果の帯を出し、盤と票を読み直す（applied 以外は書きかけを残す）。
  async function sendSection(id: string, target: EditTarget, sec: EditSection, from: string, to: string) {
    if (editSaving !== null) return
    if (isStale()) {
      showBand('盤を取得できていません。古い情報のあいだは動かせません。', true)
      return
    }
    editSaving = id
    showBand('保存中…', false)
    const m = sectionMessage(id, sec, await apply(sectionBody(id, target, sec, from, to, newOpId())))
    editSaving = null
    secDrafts[sec] = titleDraftApply(
      secDrafts[sec],
      { kind: 'result', id, to, applied: m.applied },
      saveSection(sec),
    ) as Map<string, string>
    showBand(m.text, m.alert)
    await load()
    if (openId === id) await openTicket(id)
  }
  function sectionEditor(id: string, target: EditTarget, sec: EditSection, body: string): HTMLElement {
    const s = section(id, sec, body, false)
    const h = must(s.querySelector('h3'))
    const startBtn = document.createElement('button')
    startBtn.type = 'button'
    startBtn.className = 'bt-edit'
    startBtn.textContent = '編集'
    startBtn.setAttribute('aria-label', `${sec}を編集`)
    h.append(startBtn)
    const form = document.createElement('form')
    form.className = 'bt-section-edit'
    const area = document.createElement('textarea')
    area.rows = 6
    area.setAttribute('aria-label', sec)
    const err = document.createElement('p')
    err.className = 'bt-edit-error'
    err.setAttribute('role', 'alert')
    err.hidden = true
    const save = document.createElement('button')
    save.type = 'submit'
    save.textContent = '保存'
    const cancel = document.createElement('button')
    cancel.type = 'button'
    cancel.className = 'secondary'
    cancel.textContent = 'やめる'
    const row = document.createElement('div')
    row.className = 'bt-edit-row'
    row.append(save, cancel)
    form.append(area, err, row)
    const saveFn = saveSection(sec)
    const step = (e: Parameters<typeof titleDraftApply>[1]) => {
      secDrafts[sec] = titleDraftApply(secDrafts[sec], e, saveFn) as Map<string, string>
    }
    const show = (editing: boolean) => {
      startBtn.hidden = editing
      form.hidden = !editing
    }
    const draft = secDrafts[sec].get(id)
    area.value = draft ?? body
    show(draft !== undefined)
    save.disabled = editSaving === id
    startBtn.addEventListener('click', () => {
      area.value = body
      err.hidden = true
      show(true)
      area.focus()
    })
    cancel.addEventListener('click', () => {
      step({ kind: 'cancel', id })
      err.hidden = true
      show(false)
    })
    // 入力欄には端末に保存できた文しか置かない（保存できない・8000 文字を超える入力は直前に保存できた文へ戻す）。
    area.addEventListener('input', () => {
      const r = sectionInput(secDrafts[sec], id, area.value, body, saveFn)
      secDrafts[sec] = r.drafts
      if (r.field !== area.value) area.value = r.field
      if (r.error === 'max') {
        err.textContent = `${sec}は 8000 文字までです`
        err.hidden = false
      } else err.hidden = true
    })
    form.addEventListener('submit', (e) => {
      e.preventDefault()
      const c = sectionCheck(area.value, body, sec)
      if (c.kind === 'error') {
        err.textContent = c.text
        err.hidden = false
        return
      }
      err.hidden = true
      if (c.kind === 'same') {
        step({ kind: 'same', id })
        show(false)
        return
      }
      // ほかを送っている間は送らず、保存は押せるまま・文も残す。
      if (editSaving !== null) {
        showBand('保存中…', false)
        return
      }
      save.disabled = true
      void sendSection(id, target, sec, body, c.to)
    })
    const store = secStores[sec]
    const warn = document.createElement('p')
    warn.className = 'bt-note-warn'
    warn.setAttribute('role', 'alert')
    warn.textContent =
      'この端末に保存できないため、今の入力は欄に入れませんでした。長い本文は Obsidian で編集してください'
    warn.hidden = store.ok()
    secWarns.set(sec, warn)
    // 他のページ（再読み込み前・閉じたタブ）が残した本文。本人が「欄に入れる」か「捨てる」まで触らない。
    const left = document.createElement('div')
    left.className = 'bt-note-left'
    const renderLeft = () => {
      left.replaceChildren()
      const recs = store.others(id)
      if (!recs.length) return
      const p = document.createElement('p')
      p.className = 'bt-note-left-title'
      p.textContent = 'この端末に残っている未保存の本文'
      const ul = document.createElement('ul')
      for (const rec of recs) ul.append(leftItem(rec))
      left.append(p, ul)
    }
    const leftItem = (rec: NoteRecord) => {
      const li = document.createElement('li')
      const t = document.createElement('span')
      t.textContent = rec.text.length > 120 ? `${rec.text.slice(0, 120)}…` : rec.text
      const put = document.createElement('button')
      put.type = 'button'
      put.textContent = '欄に入れる'
      put.addEventListener('click', () => {
        if (!titleAdoptAllowed(secDrafts[sec].get(id), rec.text, editSaving === id)) {
          showBand('入力中の本文があります。やめるか保存してから入れてください', true)
          return
        }
        // 置き換える（先に自分の鍵へ書いてから相手に済みの印）。
        const res = store.adopt(id, rec, '')
        if (!res.ok) {
          showBand(res.stale ? STALE_LEFT : '欄に入れられませんでした', true)
          warn.hidden = store.ok()
          renderLeft()
          return
        }
        area.value = res.text
        secDrafts[sec] = new Map(secDrafts[sec]).set(id, res.text)
        err.hidden = true
        show(true)
        renderLeft()
      })
      const drop = document.createElement('button')
      drop.type = 'button'
      drop.textContent = '捨てる'
      drop.addEventListener('click', () => {
        if (!store.discard(rec)) showBand(STALE_LEFT, true)
        renderLeft()
      })
      li.append(t, put, drop)
      return li
    }
    renderLeft()
    s.append(form, warn, left)
    return s
  }
  function noteForm(id: string): HTMLElement {
    const form = document.createElement('form')
    form.className = 'bt-note'
    const area = document.createElement('textarea')
    area.placeholder = 'メモを入力…'
    area.setAttribute('aria-label', 'メモを入力')
    area.maxLength = 4000
    area.rows = 3
    const saved = noteDrafts.get(id)
    const init = noteFieldInit(id, saved ? { ticket: id, text: saved } : null, noteOp, noteSending)
    area.value = init.text
    area.addEventListener('input', () => {
      if (!area.readOnly) setDraft(id, area.value ? { ticket: id, text: area.value } : null, opFor(id, area.value))
    })
    const send = document.createElement('button')
    send.type = 'submit'
    send.textContent = 'メモを追加'
    area.readOnly = init.locked
    send.disabled = init.locked
    noteField = { ticket: id, area, send }
    const warn = document.createElement('p')
    warn.className = 'bt-note-warn'
    warn.setAttribute('role', 'alert')
    warn.textContent = 'この端末には下書きを保存できません。送信が済むまで、この画面を閉じないでください'
    warn.hidden = store.ok()
    storeWarn = warn
    const left = document.createElement('div')
    left.className = 'bt-note-left'
    // 他のページ（閉じた・破棄されたタブなど）が残した記録。本人が「欄に入れる」か「捨てる」まで触らない。
    const renderLeft = () => {
      left.replaceChildren()
      const recs = store.others(id)
      if (!recs.length) return
      const h = document.createElement('p')
      h.className = 'bt-note-left-title'
      h.textContent = 'この端末に残っている未送信のメモ'
      const ul = document.createElement('ul')
      for (const rec of recs) ul.append(leftItem(rec))
      left.append(h, ul)
    }
    const leftItem = (rec: NoteRecord) => {
      const li = document.createElement('li')
      const t = document.createElement('span')
      t.textContent = rec.text.length > 60 ? `${rec.text.slice(0, 60)}…` : rec.text
      const put = document.createElement('button')
      put.type = 'button'
      put.textContent = '欄に入れる'
      put.disabled = area.readOnly
      put.addEventListener('click', () => {
        if (area.readOnly) return
        const res = store.adopt(id, rec, area.value)
        if (!res.ok && res.stale) {
          showBand(STALE_LEFT, true)
          renderLeft()
          return
        }
        if (!res.ok) {
          showBand(store.ok() ? '欄が長くなりすぎるため入れられません' : '欄に入れられませんでした', true)
          warn.hidden = store.ok()
          return
        }
        area.value = res.text
        noteDrafts.set(id, res.text)
        // 届いていたかもしれない文は、文を変えずに送れば同じ操作ID（2 回書かない）。送信中の別の票があれば引き継がない。
        if (res.opId && !noteSending) noteOp = { ticket: id, text: res.text, opId: res.opId }
        renderLeft()
      })
      const drop = document.createElement('button')
      drop.type = 'button'
      drop.textContent = '捨てる'
      drop.addEventListener('click', () => {
        // 並べた時から別のタブで書き換えられていれば消さない（新しい文を失わない）。
        if (!store.discard(rec)) showBand(STALE_LEFT, true)
        renderLeft()
      })
      li.append(t, put, drop)
      return li
    }
    renderLeft()
    form.append(area, send, warn, left)
    form.addEventListener('submit', (e) => {
      e.preventDefault()
      const text = area.value
      if (!text.trim() || send.disabled || noteSending) return
      // 同じ票・同じ文のやり直しは同じ操作ID（runner が 2 回目を書かない）。文を変えたら新しい ID。
      if (!(noteOp && noteOp.ticket === id && noteOp.text === text)) noteOp = { ticket: id, text, opId: newOpId() }
      const op = noteOp
      send.disabled = true
      // 応答待ちの間は書けないようにする（成功時に欄を作り直しても、後から書いた文が消えない）。
      // 送る前に、送る文と操作ID を自分の鍵へ書く（応答前にページが消えても同じ操作ID でやり直せる）。
      setDraft(id, { ticket: id, text }, op.opId)
      area.readOnly = true
      noteSending = true
      void apply({ op: 'note', op_id: op.opId, ticket: id, text }).then((r) => {
        noteSending = false
        // 結果は、その時に画面にある同じ票の欄に当てる（送信中に開き直していれば新しい欄）。
        const cur = noteField?.ticket === id && noteField.area.isConnected ? noteField : { area, send }
        for (const f of [{ area, send }, cur]) {
          f.send.disabled = false
          f.area.readOnly = false
        }
        const applied = r.status === 200 && r.result === 'applied'
        cur.area.value = noteFieldAfter(text, cur.area.value, applied)
        const m = noteMessage(r)
        if (!noteKeepsOp(r)) noteOp = null
        // 失敗でも成功でも、欄に残る文を下書きにする（失敗の後に閉じて開き直しても送った文が消えない）。
        setDraft(id, noteDraftAfter(id, text, cur.area.value, applied), opFor(id, cur.area.value))
        if (applied && openId === id) void openTicket(id)
        showBand(m.text, m.alert)
      })
    })
    return form
  }
  function closeTicket() {
    openId = undefined
    headUpdate(undefined)
    ticketSeq++
    pane.hidden = true
    panel.classList.remove('with-ticket')
    jump.reset()
    for (const b of Array.from(cols.querySelectorAll('.bcard.selected'))) b.classList.remove('selected')
    if (location.hash.startsWith('#board/')) history.replaceState(history.state, '', '#board')
  }

  const place = () => {
    const top = document.querySelector('.top')?.getBoundingClientRect().bottom ?? 56
    document.documentElement.style.setProperty('--board-top', `${Math.round(top + 8)}px`)
  }
  // 下書きが残っている・送信中ならページを離れる前に確かめる（再読み込み・タブを閉じる時に文を失わないように）。
  window.addEventListener('beforeunload', (e) => {
    if (
      !leaveNeedsConfirm(noteDrafts, noteSending, store.ok()) &&
      !leaveNeedsConfirm(titleDrafts, false, titleStore.ok()) &&
      EDIT_SECTIONS.every((sec) => !leaveNeedsConfirm(secDrafts[sec], false, secStores[sec].ok()))
    )
      return
    e.preventDefault()
    e.returnValue = ''
  })
  window.addEventListener('resize', () => {
    if (!panel.hidden) place()
  })
  function open(ticket?: string, scrollTo?: number) {
    // BOXP-1043: 盤を開く時は障害の面を隠す（popstate から直接呼ばれても両方が出ないように）。
    opts.incidents?.hide()
    if (panel.hidden) {
      place()
      panel.hidden = false
      document.body.classList.add('board-open')
      entry.setAttribute('aria-expanded', 'true')
      scrolled = false
      void load()
      window.clearInterval(poll)
      window.clearInterval(tick)
      poll = window.setInterval(() => void load(), 15000)
      tick = window.setInterval(freshUpdate, 1000)
      // 切替の対応中の件数を確かめる。
      void opts.incidents?.load()
    }
    if (ticket) void openTicket(ticket, true, scrollTo)
    else if (openId) closeTicket()
  }
  // BOXP-1043: Incident Board へ切り替えた時は、盤の面だけを隠す（履歴・URL には触れない）。
  function hidePanel() {
    if (panel.hidden) return
    panel.hidden = true
    window.clearInterval(poll)
    window.clearInterval(tick)
    closeTicket()
  }
  const anyOpen = () => !panel.hidden || !!opts.incidents?.isOpen()
  function close() {
    if (!anyOpen()) return
    // リンクから開いていたら積んだ分を全部戻る（戻った画面で盤が閉じる）。部屋へ なので引き出しは開き直さない。
    if (nav.depth() > 0) {
      toRoom = true
      nav.closeAll()
      return
    }
    hidePanel()
    opts.incidents?.hide()
    document.body.classList.remove('board-open')
    entry.setAttribute('aria-expanded', 'false')
    if (location.hash.startsWith('#board') || incidentHash(location.hash).open)
      history.replaceState(history.state, '', location.pathname + location.search)
    entry.focus()
  }
  const sync = () => {
    // BOXP-1017 段 2: ノートのプレビュー（#note/…）は盤の上に重なる。盤はそのまま（開いていれば開いたまま）にする。
    if (noteHash(location.hash)) return headUpdate(openId)
    // BOXP-1043: #incident・#incident/INC-N は Incident Board。盤の面を隠して、障害の面を開く。
    if (incidentHash(location.hash).open) return showIncidents()
    // 障害の面はここでは隠さない。盤を開くなら open が、閉じるなら close が隠す（先に隠すと close が閉じ済みと見て board-open が残る）。
    const h = boardHash(location.hash)
    if (h.open) {
      // 同じ票を開いたままなら読み直さない（popstate と hashchange の両方から呼ばれる）。
      if (h.ticket && h.ticket === openId && !panel.hidden && !pane.hidden) return headUpdate(openId)
      open(h.ticket)
    } else close()
  }
  function showIncidents(scrollTo?: number) {
    hidePanel()
    place()
    document.body.classList.add('board-open')
    entry.setAttribute('aria-expanded', 'true')
    opts.incidents?.sync(scrollTo)
  }
  // 票の欄の × と Esc: リンクから開いていたら、リンクを押す前の画面へ。そうでなければ票の欄だけ閉じる（今と同じ）。
  const closePane = () => {
    const id = openId,
      inPane = pane.contains(document.activeElement)
    if (nav.closeAll()) return
    closeTicket()
    // BOXP-1025: 欄の中にフォーカスがあれば、開いていたカードへ戻す（列が隠れていた時もここで戻る）。
    if (inPane && id) cols.querySelector<HTMLElement>(`.bcard.ticket[data-id="${CSS.escape(id)}"]`)?.focus()
  }
  // 本文・通知・人形カードの票と盤のリンク（.home-link）。押した所と開く前の様子を残して 1 つ積む。
  document.addEventListener('click', (e) => {
    const a = (e.target as Element | null)?.closest?.('a.home-link, a.home-alt') as HTMLAnchorElement | null
    if (!a || e.defaultPrevented || e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return
    const url = a.getAttribute('href') ?? '',
      note = noteHash(url) !== undefined,
      incident = incidentHash(url).open
    if (!boardHash(url).open && !note && !incident) return
    e.preventDefault()
    const preview = opts.preview?.isOpen() ? opts.preview : undefined
    const incId = opts.incidents?.openId()
    const from: Origin = a.closest('#note-preview')
      ? { kind: 'note' }
      : a.closest('#incident')
        ? incId
          ? { kind: 'incident', id: incId }
          : { kind: 'room' }
        : a.closest('#board-ticket')
          ? openId
            ? { kind: 'ticket', id: openId }
            : { kind: 'room' }
          : a.closest('#inbox')
            ? { kind: 'inbox' }
            : a.closest('#history')
              ? { kind: 'history' }
              : { kind: 'room' }
    const d = opts.drawers.current(),
      snap: Snapshot = {
        ...d,
        ...(preview
          ? { pane: preview.scrollTop() }
          : opts.incidents?.isOpen() && incId
            ? { pane: opts.incidents.detailScroll() }
            : !panel.hidden && !pane.hidden
              ? { pane: paneBody.scrollTop }
              : {}),
      }
    opts.drawers.hideAll()
    nav.follow(url, from, snap)
    sync()
    headUpdate(openId)
    opts.preview?.sync()
    // 隠した引き出しの中のリンクにフォーカスが残らないよう、開いた面へ移す（Esc もここで受ける）。
    if (note) opts.preview?.focus()
    else if (incident) opts.incidents?.focus()
    else panel.focus({ preventScroll: true })
  })
  window.addEventListener('popstate', () => {
    const room = toRoom
    toRoom = false
    const h = boardHash(location.hash),
      snap = nav.snapshot()
    // ノートのプレビューへ戻った時は、盤をそのままにする（プレビューは自分で開き直す）。
    if (noteHash(location.hash)) return headUpdate(openId)
    // BOXP-1043: 障害の面へ戻った時は、詳細を送り位置ごと開き直す。
    if (incidentHash(location.hash).open) return showIncidents(snap?.pane)
    // 票の欄から進んだ所へ戻った時は、その票の欄を送り位置ごと開き直す。
    if (h.open && h.ticket && h.ticket !== openId) open(h.ticket, snap?.pane)
    else sync()
    headUpdate(openId)
    if (!h.open && snap?.drawer && !room) opts.drawers.show(snap.drawer, snap.scroll)
  })

  entry.addEventListener('click', () => {
    if (anyOpen()) return close()
    history.replaceState(history.state, '', '#board')
    open()
  })
  el('board-close').addEventListener('click', close)
  el('board-ticket-close').addEventListener('click', closePane)
  backBtn.addEventListener('click', () => nav.back())
  wideBtn.addEventListener('click', () => {
    const on = !panel.classList.contains('ticket-wide')
    writeTicketWide(browserKV(), on)
    setWide(on)
  })
  el('board-reload').addEventListener('click', () => void load())
  for (const b of Array.from(panel.querySelectorAll<HTMLButtonElement>('[data-filter]')))
    b.addEventListener('click', () => {
      filter = b.dataset.filter as Filter
      for (const x of Array.from(panel.querySelectorAll<HTMLButtonElement>('[data-filter]')))
        x.setAttribute('aria-pressed', String(x === b))
      render()
    })
  search.addEventListener('input', () => {
    query = search.value
    render()
  })
  panel.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') {
      e.preventDefault()
      if (!pane.hidden) closePane()
      else if (!nav.closeAll()) close()
    } else if (e.key === '/' && document.activeElement !== search && search.getClientRects().length > 0) {
      // スマホで票を開いている間は盤の頭（検索欄）が隠れているので捕まえない（BOXP-1025）。
      e.preventDefault()
      search.focus()
    }
  })
  window.addEventListener('hashchange', sync)
  sync()
  // 入口の Blocked の件数は、盤を閉じていても 1 分ごとに確かめる。
  if (panel.hidden) void load()
  window.setInterval(() => {
    if (panel.hidden) void load()
  }, 60000)
  return { open, close, refresh: load }
}
