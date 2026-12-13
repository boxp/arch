import { reviewBody, type ReviewBody } from './review.js'
import { createHash } from 'node:crypto'

/**
 * BOXP-982 段 1: 家の盤（Kanban）の閲覧。
 * 現行仕様: vault Projects/kohako-home/kanban-board-spec.md（kohako-home-kanban）。
 * 盤・票の Markdown をそのまま読み、ファイルの順のまま列とカードにする。家は盤の状態を保存しない。
 */

export const KNOWN_LANES = ['Draft', 'Backlog', 'Ready', 'In Progress', 'Waiting', 'Blocked', 'Done'] as const

export type KanbanItem =
  | {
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
  | { type: 'text'; text: string; done: boolean; line: string; lineNo: number }
  | { type: 'unreadable'; line: string; lineNo: number }

export type KanbanColumn = {
  name: string
  kind: 'rules' | 'lane' | 'archive' | 'unknown'
  count: number
  items: KanbanItem[]
}

export type KanbanBoard = {
  schema: 'kohako-kanban/v1'
  version: string
  blocked: number
  columns: KanbanColumn[]
}

const CARD = /^\s*-\s+\[([ xX])\]\s?(.*)$/
const WIKI = /\[\[Tickets\/(BOXP-\d{1,6})(?:\|((?:\\.|[^\]\\])*))?\]\]/
const unescapeLabel = (s: string) => s.replace(/\\([[\]|\\])/g, '$1')
const MDLINK = /\[([^\]]*)\]\(Tickets\/(BOXP-\d{1,6})(?:\.md)?\)/
const attrs = (line: string, key: string) =>
  [...line.matchAll(new RegExp(`(?:^|\\s)${key}::(\\S+)`, 'g'))].map((m) => m[1])
const stripId = (label: string, id: string) =>
  label.startsWith(`${id}:`) ? label.slice(id.length + 1).trim() : label.trim() || id

function parseWait(raw: string | undefined): { until?: string; tickets?: string[]; text?: string } | null {
  if (!raw) return null
  const until = /until=([0-9T:.\-+Z]+)/.exec(raw)?.[1]
  const tickets = [...new Set(raw.match(/BOXP-\d{1,6}/g) ?? [])]
  return {
    ...(until ? { until } : {}),
    ...(tickets.length ? { tickets } : {}),
    ...(!until && !tickets.length ? { text: raw } : {}),
  }
}

export function parseKanbanBoard(text: string): KanbanBoard {
  const lines = text.split(/\r?\n/)
  let i = 0
  // 先頭の frontmatter は列にしない。
  if (lines[0]?.trim() === '---') {
    const end = lines.findIndex((l, k) => k > 0 && l.trim() === '---')
    if (end > 0) i = end + 1
  }
  const columns: KanbanColumn[] = []
  let current: KanbanColumn | undefined,
    afterRule = false
  for (; i < lines.length; i++) {
    const line = lines[i]
    if (/^%%\s*kanban:settings/.test(line)) break
    const heading = /^##\s+(.+?)\s*$/.exec(line)
    if (heading) {
      const name = heading[1]
      const kind: KanbanColumn['kind'] =
        name === 'Task Board'
          ? 'rules'
          : name === 'Archive' && afterRule
            ? 'archive'
            : (KNOWN_LANES as readonly string[]).includes(name)
              ? 'lane'
              : 'unknown'
      current = { name, kind, count: 0, items: [] }
      columns.push(current)
      afterRule = false
      continue
    }
    if (/^\s*\*\*\*\s*$/.test(line)) {
      afterRule = true
      continue
    }
    if (!current || !line.trim()) continue
    const lineNo = i + 1
    const card = CARD.exec(line)
    if (!card) {
      current.items.push({ type: 'unreadable', line, lineNo })
      continue
    }
    const body = card[2],
      done = card[1] !== ' '
    const wiki = WIKI.exec(body),
      md = wiki ? null : MDLINK.exec(body)
    const id = wiki?.[1] ?? md?.[2]
    if (!id) {
      current.items.push({ type: 'text', text: body, done, line, lineNo })
      continue
    }
    // 札はリンクより後ろだけから読む（題名の中の `priority::` などを拾わない）。
    const link = (wiki ?? md) as RegExpExecArray
    const rest = body.slice(link.index + link[0].length)
    current.items.push({
      type: 'ticket',
      id,
      title: stripId(unescapeLabel(wiki ? (wiki[2] ?? id) : (md?.[1] ?? id)), id),
      priority: attrs(rest, 'priority')[0] ?? null,
      assignee: attrs(rest, 'assignee')[0] ?? null,
      repos: attrs(rest, 'repo'),
      wait: parseWait(attrs(rest, 'wait')[0]),
      doneAt: attrs(rest, 'done')[0] ?? null,
      duplicate: false,
      done,
      line,
      lineNo,
    })
  }
  const seen = new Map<string, number>()
  for (const c of columns)
    if (c.kind !== 'archive')
      for (const it of c.items) if (it.type === 'ticket') seen.set(it.id, (seen.get(it.id) ?? 0) + 1)
  for (const c of columns) {
    c.count = c.items.filter((x) => x.type !== 'unreadable').length
    if (c.kind !== 'archive')
      for (const it of c.items) if (it.type === 'ticket' && (seen.get(it.id) ?? 0) > 1) it.duplicate = true
  }
  return {
    schema: 'kohako-kanban/v1',
    version: createHash('sha256').update(text).digest('hex'),
    blocked: columns.find((c) => c.kind === 'lane' && c.name === 'Blocked')?.count ?? 0,
    columns,
  }
}

const SHOWN_FIELDS = ['status', 'priority', 'assignee', 'repo', 'created', 'closed', 'due'] as const
const LOCKED_SECTIONS = new Set(['Conditions'])

export type KanbanTicket = {
  schema: 'kohako-kanban-ticket/v1'
  id: string
  title: string
  fields: Partial<Record<(typeof SHOWN_FIELDS)[number], string>>
  sections: { name: string; body: string; locked: boolean }[]
}

export function parseKanbanTicket(id: string, text: string): KanbanTicket {
  const lines = text.split(/\r?\n/)
  const fields: KanbanTicket['fields'] = {}
  let i = 0
  if (lines[0]?.trim() === '---') {
    const end = lines.findIndex((l, k) => k > 0 && l.trim() === '---')
    if (end > 0) {
      for (const l of lines.slice(1, end)) {
        const m = /^([A-Za-z_]+):\s*(.*)$/.exec(l)
        if (m && (SHOWN_FIELDS as readonly string[]).includes(m[1]) && m[2].trim())
          fields[m[1] as (typeof SHOWN_FIELDS)[number]] = m[2].trim()
      }
      i = end + 1
    }
  }
  let title = id
  const sections: KanbanTicket['sections'] = []
  let cur: { name: string; lines: string[] } | undefined
  const flush = () => {
    if (cur) sections.push({ name: cur.name, body: cur.lines.join('\n').trim(), locked: LOCKED_SECTIONS.has(cur.name) })
  }
  for (; i < lines.length; i++) {
    const l = lines[i]
    const h1 = /^#\s+(.+?)\s*$/.exec(l)
    if (h1 && !cur) {
      title = stripId(h1[1], id)
      continue
    }
    const h2 = /^##\s+(.+?)\s*$/.exec(l)
    if (h2) {
      flush()
      cur = { name: h2[1], lines: [] }
      continue
    }
    cur?.lines.push(l)
  }
  flush()
  return { schema: 'kohako-kanban-ticket/v1', id, title, fields, sections }
}

export type KanbanBoardResult =
  | { state: 'ok'; fetchedAt: string; board: KanbanBoard }
  | { state: 'disabled' }
  | { state: 'unavailable' }
export type KanbanTicketResult =
  | { state: 'ok'; fetchedAt: string; ticket: KanbanTicket }
  | { state: 'disabled' }
  | { state: 'unavailable' }
  | { state: 'not_found' }

const MAX_BYTES = 4 * 1024 * 1024

/**
 * codex-workspace の読み取り口（`{base}/board`・`{base}/tickets/BOXP-N`）から Markdown を受ける。
 * 受け取る形: `{ text: string }`（盤）・`{ id, text }`（票）。base が空なら無効。
 */
export function createKanban(opts: { base: string; fetch: typeof fetch; now: () => number }) {
  async function read(url: string): Promise<{ status: number; data?: unknown }> {
    const response = await opts.fetch(url, { signal: AbortSignal.timeout(4000), redirect: 'error' })
    if (response.status === 404) return { status: 404 }
    if (!response.ok || !response.body) throw Error('upstream')
    const reader = response.body.getReader(),
      chunks: Uint8Array[] = []
    let size = 0
    try {
      while (true) {
        const { done, value } = await reader.read()
        if (done) break
        size += value.length
        if (size > MAX_BYTES) {
          await reader.cancel()
          throw Error('too large')
        }
        chunks.push(value)
      }
    } finally {
      reader.releaseLock()
    }
    return { status: 200, data: JSON.parse(Buffer.concat(chunks).toString('utf8')) }
  }
  const textOf = (data: unknown) =>
    data && typeof data === 'object' && typeof (data as { text?: unknown }).text === 'string'
      ? (data as { text: string }).text
      : undefined
  const base = opts.base.replace(/\/+$/, '')
  return {
    async board(): Promise<KanbanBoardResult> {
      if (!base) return { state: 'disabled' }
      try {
        const r = await read(`${base}/board`)
        const text = textOf(r.data)
        if (text === undefined) return { state: 'unavailable' }
        return { state: 'ok', fetchedAt: new Date(opts.now()).toISOString(), board: parseKanbanBoard(text) }
      } catch {
        return { state: 'unavailable' }
      }
    },
    async ticket(id: string): Promise<KanbanTicketResult> {
      if (!base) return { state: 'disabled' }
      if (!/^BOXP-\d{1,6}$/.test(id)) return { state: 'not_found' }
      try {
        const r = await read(`${base}/tickets/${id}`)
        if (r.status === 404) return { state: 'not_found' }
        const text = textOf(r.data)
        if (text === undefined) return { state: 'unavailable' }
        return { state: 'ok', fetchedAt: new Date(opts.now()).toISOString(), ticket: parseKanbanTicket(id, text) }
      } catch {
        return { state: 'unavailable' }
      }
    },
  }
}

/** 検証用の身元に返す合成の盤。実在しない番号（BOXP-9xxxx）だけを使う。 */
const SYNTHETIC = [
  '## Task Board',
  '- [ ] これは検証用の合成の盤です。',
  '## Draft',
  '- [ ] 題名だけのメモ（合成）',
  '## Backlog',
  '- [ ] [[Tickets/BOXP-90001|BOXP-90001: 合成の票（Backlog）]] #ticket priority::low assignee::boxp',
  '## Ready',
  '- [ ] [[Tickets/BOXP-90002|BOXP-90002: 合成の票（Ready）]] #ticket priority::high assignee::claude-opus repo::boxp/arch',
  '## In Progress',
  '- [ ] [[Tickets/BOXP-90003|BOXP-90003: 合成の票（作業中）]] #ticket priority::medium assignee::codex',
  '## Waiting',
  '- [ ] [[Tickets/BOXP-90004|BOXP-90004: 合成の票（待機）]] #ticket priority::medium assignee::claude-opus wait::until=2030-01-01T00:00:00Z',
  '## Blocked',
  '- [ ] [[Tickets/BOXP-90005|BOXP-90005: 合成の票（返事待ち）]] #ticket priority::critical assignee::boxp',
  '## Done',
  '- [x] [[Tickets/BOXP-90006|BOXP-90006: 合成の票（完了）]] #ticket priority::medium assignee::boxp',
].join('\n')
export const syntheticBoard = () => parseKanbanBoard(SYNTHETIC)
export const syntheticTicket = (id: string): KanbanTicket | undefined =>
  /^BOXP-9000[1-6]$/.test(id)
    ? {
        schema: 'kohako-kanban-ticket/v1',
        id,
        title: '合成の票',
        fields: { status: 'backlog', priority: 'medium', assignee: 'boxp' },
        sections: [
          { name: 'Summary', body: '検証用の合成の票です。実在の票ではありません。', locked: false },
          { name: 'Notes', body: '- 合成のメモ', locked: false },
        ],
      }
    : undefined

/**
 * 段 2a: 家から runner の適用口（`POST /apply`）へ渡す並べ替え・メモ。
 * 現行仕様: vault Projects/kohako-home/kanban-board-spec.md「段 2a の家と BFF」。BFF は盤を書かず、形を確かめて渡すだけ。
 */
export const REORDER_LANES = ['Draft', 'Backlog', 'Ready', 'Waiting', 'Blocked'] as const
const LOCKED_LANES = ['In Progress', 'Done']
const OP_ID = /^[A-Za-z0-9_-]{8,64}$/
const TICKET_ID = /^BOXP-\d{1,6}$/
/** 段 2b-1: 題名・優先度を書き換えられる列（作業中と Waiting は書かない）。 */
export const EDIT_LANES = ['Draft', 'Backlog', 'Ready', 'Blocked', 'Done'] as const
const EDIT_LOCKED_LANES = ['In Progress', 'Waiting']
export const PRIORITIES = ['critical', 'high', 'medium', 'low'] as const
// biome-ignore lint/suspicious/noControlCharactersInRegex: 制御文字を拒むための判定
const CONTROL = /[\u0000-\u001f\u007f]/
/** 題名に入れない書式（fail-closed）: runner は行のどこからでも `key::value` を札として読むので `::` は全部、リンクを崩す [[ ]] | も入れない。 */
const CARD_SYNTAX = /::|\[\[|\]\]|\|/
/** 段 2b-2a: 家から書き換えられる本文の節（Plan・Conditions・Notes は書かない）。 */
export const EDIT_SECTIONS = ['Summary', 'Acceptance Criteria', 'Context'] as const
// biome-ignore lint/suspicious/noControlCharactersInRegex: 改行・タブ以外の制御文字を拒むための判定
const SECTION_CONTROL = /[\u0000-\u0008\u000b-\u001f\u007f]/
/** 見出しを入れない（fail-closed）: 行頭の `## ` は節の区切り、`# ` は題名の行として読まれるので、h1・h2 の形は全部拒む。 */
const HEADING_LINE = /^ {0,3}#{1,2}(?:[ \t]|$)/m
const sectionTextOk = (s: unknown): s is string =>
  typeof s === 'string' && [...s].length <= 8000 && !SECTION_CONTROL.test(s)

/** 段 2b-2b: 起票できる列（担当は本人に決める。AI の作業を始めさせる起票は出さない）。 */
export const CREATE_LANES = ['Backlog', 'Ready', 'Blocked'] as const
const CREATE_LOCKED_LANES = ['In Progress', 'Waiting', 'Done']
const APPLIED_TICKET = /^BOXP-\d{1,6}$/
/** 段 2b-3a: 列の移動は Backlog・Ready・Blocked・Done の間だけ（担当が本人の票かは runner が確かめる）。 */
export const MOVE_LANES = ['Backlog', 'Ready', 'Blocked', 'Done'] as const
const MOVE_LOCKED_LANES = ['In Progress', 'Waiting']
export const MOVE_REASONS = ['unneeded', 'moved', 'other'] as const
/** 段 2b-3b: 担当は本人 boxp へ戻すだけ（AI へ変えると作業が始まるので出さない）。列は移動と同じ。 */
export const OWNER = 'boxp'
const ASSIGNEE = /^[a-z0-9][a-z0-9._-]{0,63}$/

export type ApplyBody =
  | ReviewBody
  | { op: 'reorder'; op_id: string; lane: string; line: string; before: string | null }
  | {
      op: 'create'
      op_id: string
      lane: (typeof CREATE_LANES)[number]
      title: string
      priority: (typeof PRIORITIES)[number]
      summary: string
    }
  | { op: 'note'; op_id: string; ticket: string; text: string }
  | {
      op: 'move'
      op_id: string
      ticket: string
      lane: (typeof MOVE_LANES)[number]
      line: string
      to: (typeof MOVE_LANES)[number]
      close?: 'completed' | 'cancelled'
      reason?: (typeof MOVE_REASONS)[number]
    }
  | {
      op: 'assign'
      op_id: string
      ticket: string
      lane: (typeof MOVE_LANES)[number]
      line: string
      from: string
      to: typeof OWNER
    }
  | {
      op: 'edit'
      op_id: string
      ticket: string
      lane: string
      line: string
      field: 'priority' | 'title'
      from: string
      to: string
    }
  | {
      op: 'section'
      op_id: string
      ticket: string
      lane: string
      line: string
      section: (typeof EDIT_SECTIONS)[number]
      from: string
      to: string
    }

function editValueOk(field: 'priority' | 'title', to: unknown): to is string {
  if (typeof to !== 'string') return false
  if (field === 'priority') return (PRIORITIES as readonly string[]).includes(to)
  return [...to].length >= 1 && [...to].length <= 120 && to === to.trim() && !CONTROL.test(to) && !CARD_SYNTAX.test(to)
}

export function validateApply(
  x: unknown,
): { ok: true; body: ApplyBody } | { ok: false; reason: 'bad_request' | 'lane_locked' } {
  const bad = { ok: false as const, reason: 'bad_request' as const }
  if (!x || typeof x !== 'object' || Array.isArray(x)) return bad
  const r = x as Record<string, unknown>
  if (typeof r.op_id !== 'string' || !OP_ID.test(r.op_id)) return bad
  if (typeof r.op === 'string' && r.op.startsWith('review-')) {
    const body = reviewBody(r, r.op_id)
    return body ? { ok: true, body } : bad
  }
  if (r.op === 'reorder') {
    if (typeof r.lane !== 'string' || typeof r.line !== 'string') return bad
    if (!(r.before === null || typeof r.before === 'string')) return bad
    if (LOCKED_LANES.includes(r.lane)) return { ok: false, reason: 'lane_locked' }
    if (!(REORDER_LANES as readonly string[]).includes(r.lane)) return bad
    return { ok: true, body: { op: 'reorder', op_id: r.op_id, lane: r.lane, line: r.line, before: r.before } }
  }
  if (r.op === 'edit') {
    if (typeof r.ticket !== 'string' || !TICKET_ID.test(r.ticket)) return bad
    if (typeof r.lane !== 'string') return bad
    if (EDIT_LOCKED_LANES.includes(r.lane)) return { ok: false, reason: 'lane_locked' }
    if (!(EDIT_LANES as readonly string[]).includes(r.lane)) return bad
    if (typeof r.line !== 'string' || !r.line.trim() || r.line.includes('\n')) return bad
    if (r.field !== 'priority' && r.field !== 'title') return bad
    if (typeof r.from !== 'string' || [...r.from].length > 200 || CONTROL.test(r.from)) return bad
    if (!editValueOk(r.field, r.to) || r.to === r.from) return bad
    const { op_id, ticket, lane, line, field, from, to } = r as Record<string, string>
    return {
      ok: true,
      body: { op: 'edit', op_id, ticket, lane, line, field: field as 'priority' | 'title', from, to },
    }
  }
  if (r.op === 'section') {
    if (typeof r.ticket !== 'string' || !TICKET_ID.test(r.ticket)) return bad
    if (typeof r.lane !== 'string') return bad
    if (EDIT_LOCKED_LANES.includes(r.lane)) return { ok: false, reason: 'lane_locked' }
    if (!(EDIT_LANES as readonly string[]).includes(r.lane)) return bad
    if (typeof r.line !== 'string' || !r.line.trim() || r.line.includes('\n')) return bad
    if (!(EDIT_SECTIONS as readonly unknown[]).includes(r.section)) return bad
    if (!sectionTextOk(r.from)) return bad
    if (typeof r.to !== 'string') return bad
    const to = r.to.trim()
    if (!sectionTextOk(to) || HEADING_LINE.test(to) || to.includes('kohako-home op:') || to === r.from) return bad
    const { op_id, ticket, lane, line, section, from } = r as Record<string, string>
    return {
      ok: true,
      body: { op: 'section', op_id, ticket, lane, line, section: section as (typeof EDIT_SECTIONS)[number], from, to },
    }
  }
  if (r.op === 'create') {
    if (typeof r.lane !== 'string') return bad
    if (CREATE_LOCKED_LANES.includes(r.lane)) return { ok: false, reason: 'lane_locked' }
    if (!(CREATE_LANES as readonly string[]).includes(r.lane)) return bad
    if (typeof r.title !== 'string') return bad
    const title = r.title.trim()
    if (!editValueOk('title', title) || !editValueOk('priority', r.priority)) return bad
    if (!(r.summary === undefined || typeof r.summary === 'string') || r.summary?.includes('\r')) return bad
    const summary = (r.summary ?? '').trim()
    if (!sectionTextOk(summary) || HEADING_LINE.test(summary) || summary.includes('kohako-home op:')) return bad
    return {
      ok: true,
      body: {
        op: 'create',
        op_id: r.op_id,
        lane: r.lane as (typeof CREATE_LANES)[number],
        title,
        priority: r.priority as (typeof PRIORITIES)[number],
        summary,
      },
    }
  }
  if (r.op === 'move') {
    if (typeof r.ticket !== 'string' || !TICKET_ID.test(r.ticket)) return bad
    if (typeof r.lane !== 'string' || typeof r.to !== 'string') return bad
    if (MOVE_LOCKED_LANES.includes(r.lane) || MOVE_LOCKED_LANES.includes(r.to))
      return { ok: false, reason: 'lane_locked' }
    const lanes = MOVE_LANES as readonly string[]
    if (!lanes.includes(r.lane) || !lanes.includes(r.to) || r.lane === r.to) return bad
    if (typeof r.line !== 'string' || !r.line.trim() || r.line.includes('\n')) return bad
    const closeOk =
      r.to === 'Done'
        ? (r.close === 'completed' && r.reason === undefined) ||
          (r.close === 'cancelled' && (MOVE_REASONS as readonly unknown[]).includes(r.reason))
        : r.close === undefined && r.reason === undefined
    if (!closeOk) return bad
    const body: Extract<ApplyBody, { op: 'move' }> = {
      op: 'move',
      op_id: r.op_id,
      ticket: r.ticket,
      lane: r.lane as (typeof MOVE_LANES)[number],
      line: r.line,
      to: r.to as (typeof MOVE_LANES)[number],
    }
    if (r.close !== undefined) body.close = r.close as 'completed' | 'cancelled'
    if (r.reason !== undefined) body.reason = r.reason as (typeof MOVE_REASONS)[number]
    return { ok: true, body }
  }
  if (r.op === 'assign') {
    if (typeof r.ticket !== 'string' || !TICKET_ID.test(r.ticket)) return bad
    if (typeof r.lane !== 'string') return bad
    if (MOVE_LOCKED_LANES.includes(r.lane)) return { ok: false, reason: 'lane_locked' }
    if (!(MOVE_LANES as readonly string[]).includes(r.lane)) return bad
    if (typeof r.line !== 'string' || !r.line.trim() || r.line.includes('\n')) return bad
    if (typeof r.from !== 'string' || !ASSIGNEE.test(r.from) || r.from === OWNER) return bad
    if (r.to !== OWNER) return bad
    return {
      ok: true,
      body: {
        op: 'assign',
        op_id: r.op_id,
        ticket: r.ticket,
        lane: r.lane as (typeof MOVE_LANES)[number],
        line: r.line,
        from: r.from,
        to: OWNER,
      },
    }
  }
  if (r.op === 'note') {
    if (typeof r.ticket !== 'string' || !TICKET_ID.test(r.ticket)) return bad
    if (typeof r.text !== 'string' || !r.text.trim() || r.text.length > 4000) return bad
    return { ok: true, body: { op: 'note', op_id: r.op_id, ticket: r.ticket, text: r.text } }
  }
  return bad
}

// 段 2b-3a: busy（その票の run が動いている）も 200 で返る。
const RESULTS = ['applied', 'conflict', 'held', 'busy', 'rejected']
/** URL と token（16 文字以上）の両方がある時だけ開く。無ければ undefined（閲覧のみ）。 */
export function createKanbanApply(opts: { url: string; token: string; fetch: typeof fetch }) {
  if (!opts.url || opts.token.length < 16) return undefined
  const unavailable = { status: 503, body: { error: 'apply_unavailable' } as Record<string, unknown> }
  async function forward(body: ApplyBody | { op: 'review-delivery'; op_id: string; [key: string]: unknown }) {
    try {
      const r = await opts.fetch(opts.url, {
        method: 'POST',
        headers: {
          authorization: `Bearer ${opts.token}`,
          'content-type': 'application/json',
          ...(body.op === 'review-delivery' && body.action === 'record' ? { 'x-kohako-review': 'record' } : {}),
        },
        body: JSON.stringify(body),
        signal: AbortSignal.timeout(10000),
        redirect: 'error',
      })
      if (r.status !== 200 && r.status !== 400) return unavailable
      const data = (await r.json()) as unknown
      if (!data || typeof data !== 'object' || Array.isArray(data)) return unavailable
      const d = data as Record<string, unknown>
      if (d.op_id !== body.op_id || typeof d.result !== 'string' || !RESULTS.includes(d.result)) return unavailable
      if ((r.status === 400) !== (d.result === 'rejected')) return unavailable
      // 段 2b-2b: 起こした票の番号は形が正しい時だけ家へ返す。
      if ('ticket' in d && !(typeof d.ticket === 'string' && APPLIED_TICKET.test(d.ticket))) delete d.ticket
      return { status: r.status, body: d }
    } catch {
      return unavailable
    }
  }
  return {
    async apply(x: unknown): Promise<{ status: number; body: Record<string, unknown> }> {
      const v = validateApply(x)
      return v.ok ? forward(v.body) : { status: 400, body: { result: 'rejected', reason: v.reason } }
    },
    // Only the server builds delivery operations. Never forward a browser body here.
    delivery(data: { op: 'review-delivery'; op_id: string; [key: string]: unknown }) {
      return forward(data)
    },
  }
}
