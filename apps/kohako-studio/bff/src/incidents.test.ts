import { createServer } from 'node:http'
import { expect, it } from 'vitest'
import { createApp } from './app.js'
import { createIncidents, parseIncident, parseIncidentBoard } from './incidents.js'
import type { NoteResult } from './notes.js'

// 期待値は現行仕様 Projects/kohako-home/incident-board-spec.md「BFF の口」と「例（合成の盤）」から。

const BOARD = [
  '---',
  '',
  'kanban-plugin: board',
  '',
  '---',
  '',
  '## Incident Board',
  '',
  '- [ ] 決まりの文',
  '',
  '## Mitigating',
  '',
  '- [ ] [[Incidents/Tickets/INC-9003|INC-9003: 見本の遅延]] #incident status::mitigating severity::sev2 service::sample-api',
  '',
  '## Follow-up',
  '',
  '- [ ] [[Incidents/Tickets/INC-9002|INC-9002: 見本の停止]] #incident status::follow-up severity::sev3 service::sample-web',
  '',
  '## Resolved',
  '',
  '- [ ] [[Incidents/Tickets/INC-9001|INC-9001: 見本の失敗]] #incident status::resolved severity::sev4 service::sample-batch',
  '- [ ] 読めない行',
  '',
  '%% kanban:settings',
  '```',
  '{"kanban-plugin":"board"}',
  '```',
  '%%',
].join('\n')

const ticket = (id: string, front: string[], body: string[]) =>
  ['---', `id: ${id}`, ...front, '---', '', ...body].join('\n')

const T9003 = ticket(
  'INC-9003',
  [
    'status: mitigating',
    'severity: sev2',
    'service: sample-api',
    'dedupe_key: secret-ish',
    'detector: alertmanager',
    'started: 2026-12-03T23:12:00Z',
    'detected: 2026-12-03T23:15:00Z',
    'detected_evidence: "ログの一部"',
    'impact_resolved: ',
    'commander: boxp',
    'assignee: claude-opus',
  ],
  [
    '# INC-9003: 見本の遅延',
    '',
    '## Summary',
    '',
    '見本の要約',
    '',
    '## Current Status',
    '',
    '- State: 緩和中',
    '- Next action: 見本の確認',
    '',
    '## Timeline',
    '',
    '- 2026-12-03T23:15:00Z: 検知',
    '',
    '## Follow-up Tasks',
    '',
    '- [ ] BOXP-90011',
  ],
)
const T9002 = ticket(
  'INC-9002',
  ['status: resolved', 'impact_resolved: 2026-11-30T01:00:00Z', 'actions_open: 1', 'actions_next_due: 2026-12-10'],
  ['# INC-9002: 見本の停止', '', '## Summary', '', '要約'],
)

const notesOf = (files: Record<string, string>, calls: string[] = []) => ({
  note: async (path: string): Promise<NoteResult> => {
    calls.push(path)
    const text = files[path]
    return text === undefined
      ? { state: 'not_found' }
      : { state: 'ok', fetchedAt: 'f', note: { path, title: 't', text, version: 'v' } }
  },
})

it('一覧: 盤のレーン順・決まりの列を除く・group と active・読めない行・カードと票の status の食い違い', () => {
  const b = parseIncidentBoard(BOARD)
  expect(b.cards.map((c) => [c.id, c.lane, c.group, c.status, c.severity, c.service, c.title])).toEqual([
    ['INC-9003', 'Mitigating', 'active', 'mitigating', 'sev2', 'sample-api', '見本の遅延'],
    ['INC-9002', 'Follow-up', 'followup', 'follow-up', 'sev3', 'sample-web', '見本の停止'],
    ['INC-9001', 'Resolved', 'resolved', 'resolved', 'sev4', 'sample-batch', '見本の失敗'],
  ])
  expect(b.unreadable).toEqual(['- [ ] 読めない行'])
})

it('一覧: 読めない行は末尾の空白も含めて元の行のまま返す', () => {
  expect(parseIncidentBoard('## Resolved\n\n- [ ] 読めない行  \n').unreadable).toEqual(['- [ ] 読めない行  '])
})

it('一覧: 知らない名前のレーンは active（隠さない）', () => {
  const b = parseIncidentBoard(
    '## Investigating\n- [ ] [[Incidents/Tickets/INC-7|INC-7: x]] #incident status::investigating severity::sev1 service::s\n',
  )
  expect(b.cards.map((c) => [c.id, c.group])).toEqual([['INC-7', 'active']])
})

it('list: 票の frontmatter を足し、読めない票は readError で一覧全体は失敗にしない', async () => {
  const calls: string[] = []
  const inc = createIncidents({
    notes: notesOf(
      {
        'Incidents/Incident Board.md': BOARD,
        'Incidents/Tickets/INC-9003.md': T9003,
        'Incidents/Tickets/INC-9002.md': T9002,
      },
      calls,
    ),
    now: () => Date.parse('2026-12-04T00:00:00Z'),
  })
  const r = await inc.list()
  expect(r.state).toBe('ok')
  if (r.state !== 'ok') return
  expect(r.active).toBe(1)
  expect(r.unreadable).toEqual(['- [ ] 読めない行'])
  expect(r.items[0]).toEqual({
    id: 'INC-9003',
    title: '見本の遅延',
    lane: 'Mitigating',
    group: 'active',
    severity: 'sev2',
    service: 'sample-api',
    status: 'mitigating',
    ticketStatus: 'mitigating',
    started: '2026-12-03T23:12:00Z',
    detected: '2026-12-03T23:15:00Z',
    impactResolved: null,
    resolved: null,
    actionsOpen: null,
    actionsNextDue: null,
    readError: null,
  })
  expect(r.items[1]).toMatchObject({
    id: 'INC-9002',
    status: 'follow-up',
    ticketStatus: 'resolved',
    impactResolved: '2026-11-30T01:00:00Z',
    actionsOpen: 1,
    actionsNextDue: '2026-12-10',
  })
  expect(r.items[2]).toMatchObject({ id: 'INC-9001', readError: 'unavailable', started: null, ticketStatus: null })
  // 読むのは盤と Incidents/Tickets/INC-N.md だけ。
  expect(calls.every((p) => p === 'Incidents/Incident Board.md' || /^Incidents\/Tickets\/INC-\d+\.md$/.test(p))).toBe(
    true,
  )
})

it('list: 盤を読めない → unavailable', async () => {
  const inc = createIncidents({ notes: notesOf({}), now: Date.now })
  expect((await inc.list()).state).toBe('unavailable')
})

it('詳細: 機械用の欄を返さず、Current Status を分け、本文から frontmatter・# 行・Current Status を除く', () => {
  const d = parseIncident('INC-9003', T9003)
  expect(d.title).toBe('見本の遅延')
  expect(d.fields).toEqual({
    status: 'mitigating',
    severity: 'sev2',
    service: 'sample-api',
    started: '2026-12-03T23:12:00Z',
    detected: '2026-12-03T23:15:00Z',
    mitigated: null,
    impact_resolved: null,
    resolved: null,
    commander: 'boxp',
    assignee: 'claude-opus',
  })
  expect(d.currentStatus).toBe('- State: 緩和中\n- Next action: 見本の確認')
  expect(d.sections).toEqual(['Summary', 'Timeline', 'Follow-up Tasks'])
  expect(d.body).not.toContain('dedupe_key')
  expect(d.body).not.toContain('# INC-9003')
  expect(d.body).not.toContain('Current Status')
  expect(d.body.startsWith('## Summary')).toBe(true)
  expect(JSON.stringify(d)).not.toContain('secret-ish')
  expect(JSON.stringify(d)).not.toContain('ログの一部')
})

it('詳細: Current Status が無い古い票は null、題名が無ければ番号', () => {
  const d = parseIncident('INC-1', '---\nid: INC-1\nstarted: 2026-07-05 01:30\n---\n## Summary\n\nx\n')
  expect([d.title, d.currentStatus, d.fields.started, d.sections]).toEqual([
    'INC-1',
    null,
    '2026-07-05 01:30',
    ['Summary'],
  ])
})

it('口: 本人に一覧と詳細、検証用に合成だけ、ほかは 403、GET 以外 405、番号の形でなければ 404、未設定は 503', async () => {
  const calls: string[] = []
  const notes = notesOf(
    {
      'Incidents/Incident Board.md': BOARD,
      'Incidents/Tickets/INC-9003.md': T9003,
      'Incidents/Tickets/INC-9002.md': T9002,
    },
    calls,
  )
  const mk = (n?: unknown) =>
    createServer(
      createApp({
        authenticate: async (h) => (h.authorization as 'owner' | 'verifier' | 'g2' | 'notifier' | 'telop') ?? null,
        g2Mode: 'write',
        notes: n as never,
      }),
    )
  const on = mk(notes),
    off = mk()
  for (const s of [on, off]) await new Promise<void>((resolve) => s.listen(0, '127.0.0.1', resolve))
  const go = (s: typeof on, who: string, route: string, method = 'GET') =>
    fetch(`http://127.0.0.1:${(s.address() as { port: number }).port}/kohako/api/v1/${route}`, {
      method,
      headers: { authorization: who },
    })
  try {
    const r = await go(on, 'owner', 'incidents')
    const body = await r.json()
    expect([r.status, r.headers.get('cache-control'), body.schema, body.active, body.items.length]).toEqual([
      200,
      'private, no-store',
      'kohako-incidents/v1',
      1,
      3,
    ])
    const d = await go(on, 'owner', 'incidents/INC-9003')
    const db = await d.json()
    expect([d.status, db.schema, db.incident.id, db.incident.title]).toEqual([
      200,
      'kohako-incident/v1',
      'INC-9003',
      '見本の遅延',
    ])
    expect((await go(on, 'owner', 'incidents/INC-404')).status).toBe(404)
    expect((await go(on, 'owner', 'incidents/BOXP-1')).status).toBe(404)
    expect((await go(on, 'owner', 'incidents/INC-1/x')).status).toBe(404)
    expect((await go(on, 'owner', 'incidents', 'POST')).status).toBe(405)
    for (const who of ['g2', 'notifier', 'telop']) expect((await go(on, who, 'incidents')).status).toBe(403)
    // 検証用: 合成の障害だけ。読み取り口へ問い合わせない。
    const before = calls.length
    const v = await (await go(on, 'verifier', 'incidents')).json()
    expect(v.items.every((x: { id: string }) => /^INC-90\d\d$/.test(x.id))).toBe(true)
    expect(v.items.some((x: { title: string }) => x.title.includes('見本'))).toBe(true)
    const vd = await go(on, 'verifier', `incidents/${v.items[0].id}`)
    expect(vd.status).toBe(200)
    expect((await go(on, 'verifier', 'incidents/INC-12')).status).toBe(404)
    expect(calls.length).toBe(before)
    const o = await go(off, 'owner', 'incidents')
    expect([o.status, await o.json()]).toEqual([503, { error: 'incidents_disabled' }])
  } finally {
    for (const s of [on, off]) s.close()
  }
})

it('一覧: レーン名が constructor / __proto__ でも active（継承プロパティを拾わない）', () => {
  const b = parseIncidentBoard(
    [
      '## constructor',
      '- [ ] [[Incidents/Tickets/INC-8|INC-8: x]] #incident status::x severity::sev1 service::s',
      '## __proto__',
      '- [ ] [[Incidents/Tickets/INC-9|INC-9: y]] #incident status::y severity::sev1 service::s',
    ].join('\n'),
  )
  expect(b.cards.map((c) => [c.id, c.group])).toEqual([
    ['INC-8', 'active'],
    ['INC-9', 'active'],
  ])
})

it('詳細: 題名は `# INC-N: 題名` の H1 だけ。別の H1 しか無ければ番号', () => {
  expect(parseIncident('INC-3', '# 調査メモ\n\n## Summary\n\nx\n').title).toBe('INC-3')
  expect(parseIncident('INC-3', '# 調査メモ\n# INC-3: 本当の題名\n').title).toBe('本当の題名')
})

it('詳細: BOM 付き・空の frontmatter も frontmatter として扱い、本文に残さない', () => {
  const d = parseIncident('INC-4', '﻿---\nstatus: resolved\ncommander: x\n---\n# INC-4: t\n## Summary\n')
  expect([d.fields.status, d.body.includes('commander'), d.body.includes('---')]).toEqual(['resolved', false, false])
  const e = parseIncident('INC-5', '---\n---\n# INC-5: t\n## Summary\n')
  expect([e.title, e.body]).toEqual(['t', '## Summary'])
})

it('詳細: ~~~ のコードブロック内の見出しは節にも Current Status にもしない', () => {
  const d = parseIncident(
    'INC-6',
    ['# INC-6: t', '## Summary', '~~~', '## Current Status', '## Fake', '```', '~~~', '## Impact'].join('\n'),
  )
  expect([d.currentStatus, d.sections]).toEqual([null, ['Summary', 'Impact']])
})

it('口: 405・404 の早期応答にも private, no-store（本人・検証用以外は手前の共通の 403・no-store）', async () => {
  const s = createServer(
    createApp({
      authenticate: async (h) => (h.authorization as 'owner') ?? null,
      g2Mode: 'write',
    }),
  )
  await new Promise<void>((resolve) => s.listen(0, '127.0.0.1', resolve))
  const go = (who: string, route: string, method = 'GET') =>
    fetch(`http://127.0.0.1:${(s.address() as { port: number }).port}/kohako/api/v1/${route}`, {
      method,
      headers: { authorization: who },
    })
  try {
    for (const [who, route, method, status] of [
      ['owner', 'incidents', 'POST', 405],
      ['owner', 'incidents/BOXP-1', 'GET', 404],
    ] as const) {
      const r = await go(who, route, method)
      expect([r.status, r.headers.get('cache-control')]).toEqual([status, 'private, no-store'])
    }
  } finally {
    s.close()
  }
})
