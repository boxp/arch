import type { Notes } from './notes.js'

// BOXP-1043: 家の Incident Board（閲覧のみ）。現行仕様 vault Projects/kohako-home/incident-board-spec.md。
// BOXP-1017 段 2 のノートの読み取り口を使い、Incidents/Incident Board.md と Incidents/Tickets/INC-N.md だけを読む。
// 本文を保存もログもしない。書く操作は無い。

export const BOARD_PATH = 'Incidents/Incident Board.md'
export const INCIDENT_ID = /^INC-\d{1,6}$/
const ticketPath = (id: string) => `Incidents/Tickets/${id}.md`

export type IncidentGroup = 'active' | 'followup' | 'resolved'
const GROUP: Record<string, IncidentGroup> = {
  Reported: 'active',
  Triage: 'active',
  Mitigating: 'active',
  Monitoring: 'active',
  'Follow-up': 'followup',
  Resolved: 'resolved',
}
const RULES_COLUMN = 'Incident Board'
const groupOf = (lane: string): IncidentGroup => (Object.hasOwn(GROUP, lane) ? GROUP[lane] : 'active')

/** コードブロックの開閉（``` と ~~~。閉じは開きと同じ文字で同じ長さ以上）。fence を返す。 */
export function fenceStep(fence: string | null, line: string): string | null {
  const m = /^ {0,3}(`{3,}|~{3,})(.*)$/.exec(line)
  if (!m) return fence
  if (fence === null) return m[1][0] === '`' && m[2].includes('`') ? null : m[1]
  return m[1][0] === fence[0] && m[1].length >= fence.length && m[2].trim() === '' ? null : fence
}

export type IncidentCard = {
  id: string
  title: string
  lane: string
  group: IncidentGroup
  status: string | null
  severity: string | null
  service: string | null
}

const CARD = /^- \[[ xX]\] \[\[Incidents\/Tickets\/(INC-\d{1,6})(?:\.md)?\|(?:INC-\d{1,6}:\s*)?([^\]]*)\]\](.*)$/

/** 盤の Markdown を Obsidian Kanban の並びのまま読む。決まりの列は出さない。 */
export function parseIncidentBoard(text: string): { cards: IncidentCard[]; unreadable: string[] } {
  const cards: IncidentCard[] = [],
    unreadable: string[] = []
  let lane: string | null = null,
    fence: string | null = null,
    settings = false
  for (const raw of text.split(/\r?\n/)) {
    const line = raw.trimEnd()
    if (line.startsWith('%% kanban:settings')) settings = true
    if (settings) continue
    const wasFence = fence
    fence = fenceStep(fence, line)
    if (wasFence !== null || fence !== null) continue
    const h = /^## (.+)$/.exec(line)
    if (h) {
      lane = h[1].trim()
      continue
    }
    if (!lane || lane === RULES_COLUMN || !/^- \[[ xX]\]/.test(line)) continue
    const m = CARD.exec(line)
    if (!m) {
      unreadable.push(line)
      continue
    }
    const tag = (k: string) => new RegExp(`(?:^|\\s)${k}::(\\S+)`).exec(m[3])?.[1] ?? null
    cards.push({
      id: m[1],
      title: m[2].trim() || m[1],
      lane,
      group: groupOf(lane),
      status: tag('status'),
      severity: tag('severity'),
      service: tag('service'),
    })
  }
  return { cards, unreadable }
}

/** frontmatter の `key: value` だけ（入れ子・複数行は読まない）。空の値は null。 */
export function frontmatter(text: string): { front: Record<string, string | null>; rest: string } {
  const t = text.startsWith('\uFEFF') ? text.slice(1) : text
  const m = /^---\r?\n(?:([\s\S]*?)\r?\n)?---(?:\r?\n|$)/.exec(t)
  if (!m) return { front: {}, rest: t }
  const front: Record<string, string | null> = {}
  for (const line of (m[1] ?? '').split(/\r?\n/)) {
    const kv = /^([A-Za-z_][A-Za-z0-9_-]*):(.*)$/.exec(line)
    if (!kv) continue
    let v = kv[2].trim()
    if (/^".*"$/.test(v) || /^'.*'$/.test(v)) v = v.slice(1, -1)
    front[kv[1]] = v === '' ? null : v
  }
  return { front, rest: t.slice(m[0].length) }
}

export type IncidentItem = IncidentCard & {
  ticketStatus: string | null
  started: string | null
  detected: string | null
  impactResolved: string | null
  resolved: string | null
  actionsOpen: number | null
  actionsNextDue: string | null
  readError: 'unavailable' | null
}

const FIELDS = [
  'status',
  'severity',
  'service',
  'started',
  'detected',
  'mitigated',
  'impact_resolved',
  'resolved',
  'commander',
  'assignee',
] as const
export type IncidentDetail = {
  id: string
  title: string
  fields: Record<(typeof FIELDS)[number], string | null>
  currentStatus: string | null
  body: string
  sections: string[]
}

/** 票の Markdown から詳細。返すのは決めた欄と本文だけ（機械用の欄は返さない）。 */
export function parseIncident(id: string, text: string): IncidentDetail {
  const { front, rest } = frontmatter(text)
  const lines = rest.split(/\r?\n/)
  let title = id
  const kept: string[] = []
  let current: string[] | null = null,
    inCurrent = false,
    fence: string | null = null
  const own = new RegExp(`^${id}:\\s*`)
  for (const line of lines) {
    const wasFence = fence
    fence = fenceStep(fence, line)
    if (wasFence === null && fence === null) {
      const h1 = /^# (.+)$/.exec(line)
      if (h1) {
        if (title === id && own.test(h1[1])) title = h1[1].replace(own, '').trim() || id
        continue
      }
      const h2 = /^## (.+)$/.exec(line)
      if (h2) {
        inCurrent = h2[1].trim() === 'Current Status'
        if (inCurrent) {
          current = []
          continue
        }
      }
    }
    if (inCurrent) current?.push(line)
    else kept.push(line)
  }
  const body = kept.join('\n').trim()
  const sections: string[] = []
  fence = null
  for (const line of body.split('\n')) {
    const wasFence = fence
    fence = fenceStep(fence, line)
    const h2 = wasFence === null && fence === null && /^## (.+)$/.exec(line)
    if (h2) sections.push(h2[1].trim())
  }
  const cs = current?.join('\n').trim()
  return {
    id,
    title,
    fields: Object.fromEntries(FIELDS.map((k) => [k, front[k] ?? null])) as IncidentDetail['fields'],
    currentStatus: cs ? cs : null,
    body,
    sections,
  }
}

export type IncidentListResult =
  | { state: 'ok'; fetchedAt: string; active: number; items: IncidentItem[]; unreadable: string[] }
  | { state: 'unavailable' }
export type IncidentResult =
  | { state: 'ok'; fetchedAt: string; incident: IncidentDetail }
  | { state: 'not_found' | 'unavailable' }

function itemOf(card: IncidentCard, text: string | null): IncidentItem {
  const f = text === null ? {} : frontmatter(text).front
  const n = f.actions_open == null ? null : Number.parseInt(f.actions_open, 10)
  return {
    ...card,
    ticketStatus: f.status ?? null,
    started: f.started ?? null,
    detected: f.detected ?? null,
    impactResolved: f.impact_resolved ?? null,
    resolved: f.resolved ?? null,
    actionsOpen: n === null || Number.isNaN(n) ? null : n,
    actionsNextDue: f.actions_next_due ?? null,
    readError: text === null ? 'unavailable' : null,
  }
}

export function createIncidents(opts: { notes: Notes; now: () => number }) {
  const read = async (path: string) => {
    const r = await opts.notes.note(path)
    return r.state === 'ok' ? r.note.text : r.state === 'not_found' ? undefined : null
  }
  return {
    async list(): Promise<IncidentListResult> {
      const text = await read(BOARD_PATH)
      if (typeof text !== 'string') return { state: 'unavailable' }
      const { cards, unreadable } = parseIncidentBoard(text)
      const texts = await Promise.all(cards.map((c) => read(ticketPath(c.id)).catch(() => null)))
      const items = cards.map((c, i) => itemOf(c, texts[i] ?? null))
      return {
        state: 'ok',
        fetchedAt: new Date(opts.now()).toISOString(),
        active: items.filter((x) => x.group === 'active').length,
        items,
        unreadable,
      }
    },
    async incident(id: string): Promise<IncidentResult> {
      if (!INCIDENT_ID.test(id)) return { state: 'not_found' }
      const text = await read(ticketPath(id))
      if (text === undefined) return { state: 'not_found' }
      if (text === null) return { state: 'unavailable' }
      return { state: 'ok', fetchedAt: new Date(opts.now()).toISOString(), incident: parseIncident(id, text) }
    },
  }
}
export type Incidents = ReturnType<typeof createIncidents>

// 検証用の身元に返す合成の障害。実在の障害の番号・題名・本文は使わない。
const SYNTHETIC_BOARD = [
  '## Incident Board',
  '- [ ] 決まり',
  '## Mitigating',
  '- [ ] [[Incidents/Tickets/INC-9003|INC-9003: 見本の API 応答の遅延]] #incident status::mitigating severity::sev2 service::sample-api',
  '## Follow-up',
  '- [ ] [[Incidents/Tickets/INC-9002|INC-9002: 見本の画面の停止]] #incident status::follow-up severity::sev3 service::sample-web',
  '## Resolved',
  '- [ ] [[Incidents/Tickets/INC-9001|INC-9001: 見本の集計の失敗]] #incident status::resolved severity::sev4 service::sample-batch',
  '- [ ] [[Incidents/Tickets/INC-9004|INC-9004: 見本の通知の遅れ]] #incident status::resolved severity::sev3 service::sample-notify',
  '- [ ] [[Incidents/Tickets/INC-9005|INC-9005: 見本の同期の失敗]] #incident status::resolved severity::sev4 service::sample-sync',
].join('\n')
const SYNTHETIC_BODY = (id: string, title: string) =>
  [
    `# ${id}: ${title}`,
    '',
    '## Summary',
    '',
    `${title}（検証用の合成の障害）。`,
    '',
    '## Current Status',
    '',
    '- State: 見本の状態',
    '- Next action: 見本の確認',
    '',
    '## Impact',
    '',
    '- Affected service: 見本',
    '',
    '## Timeline',
    '',
    '- 2026-12-03T23:15:00Z: 検知（見本）',
    '- 2026-12-03T23:40:00Z: 緩和（見本）',
    '',
    '## Follow-up Tasks',
    '',
    '- [ ] [[Tickets/BOXP-90011|BOXP-90011: 見本の再発防止]]',
    '',
    '## Notes',
    '',
    ...Array.from(
      { length: 30 },
      (_, i) => `- 2026-12-04 00:${String(i).padStart(2, '0')} UTC [sample]: 見本のメモ ${i + 1}`,
    ),
  ].join('\n')
const SYNTHETIC_FRONT: Record<string, string[]> = {
  'INC-9003': ['status: mitigating', 'started: 2026-12-03T23:12:00Z', 'detected: 2026-12-03T23:15:00Z'],
  'INC-9002': [
    'status: follow-up',
    'started: 2026-11-29T10:00:00Z',
    'impact_resolved: 2026-11-30T01:00:00Z',
    'actions_open: 1',
    'actions_next_due: 2026-12-10',
  ],
  'INC-9001': ['status: resolved', 'resolved: 2026-11-28T03:00:00Z'],
  'INC-9004': ['status: resolved', 'resolved: 2026-11-20T03:00:00Z'],
  'INC-9005': ['status: resolved', 'resolved: 2026-11-10T03:00:00Z'],
}
const syntheticFiles = (): Record<string, string> => {
  const files: Record<string, string> = { [BOARD_PATH]: SYNTHETIC_BOARD }
  for (const c of parseIncidentBoard(SYNTHETIC_BOARD).cards)
    files[ticketPath(c.id)] = [
      '---',
      `id: ${c.id}`,
      `severity: ${c.severity}`,
      `service: ${c.service}`,
      ...(SYNTHETIC_FRONT[c.id] ?? []),
      '---',
      SYNTHETIC_BODY(c.id, c.title),
    ].join('\n')
  return files
}
export const syntheticIncidents = (now: () => number) =>
  createIncidents({
    now,
    notes: {
      async note(path) {
        const text = syntheticFiles()[path]
        return text === undefined
          ? { state: 'not_found' }
          : { state: 'ok', fetchedAt: new Date(now()).toISOString(), note: { path, title: path, text, version: 's' } }
      },
    },
  })
