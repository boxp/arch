import { describe, expect, it } from 'vitest'
import { createKanban, parseKanbanBoard, parseKanbanTicket, syntheticBoard } from './kanban.js'

// 期待値は Projects/kohako-home/kanban-board-spec.md（BOXP-982）の例から作る。実装から写さない。
const board = [
  '---',
  '',
  'kanban-plugin: board',
  '',
  '---',
  '',
  '## Task Board',
  '',
  '- [ ] チケット実体は `Tickets/BOXP-N.md` に1件1ノートで作る。',
  '',
  '## Draft',
  '',
  '- [ ] 題名だけのメモ',
  'メモの続きの文',
  '',
  '## Backlog',
  '',
  '- [ ] [[Tickets/BOXP-7|BOXP-7: 重なった票]] #ticket status::backlog priority::low assignee::boxp rev::r1',
  '',
  '## Ready',
  '',
  '- [ ] [[Tickets/BOXP-12|BOXP-12: 盤を作る]] #ticket status::ready priority::high assignee::claude-opus repo::boxp/arch rev::abc',
  '- [ ] [[Tickets/BOXP-7|BOXP-7: 重なった票]] #ticket status::ready priority::low assignee::boxp rev::r2',
  '',
  '## In Progress',
  '',
  '- [ ] [[Tickets/BOXP-20|BOXP-20: 作業中の票]] #ticket status::in-progress priority::medium assignee::codex repo::boxp/arch repo::boxp/lolice',
  '',
  '## Waiting',
  '',
  '- [ ] [[Tickets/BOXP-30|BOXP-30: 時刻を待つ]] #ticket status::waiting priority::medium assignee::claude-opus wait::until=2026-12-05T00:00:00Z',
  '- [ ] [[Tickets/BOXP-31|BOXP-31: 票を待つ]] #ticket status::waiting priority::urgent assignee::claude-opus wait::for=BOXP-1032,BOXP-1033,BOXP-1034',
  '',
  '## Blocked',
  '',
  '- [ ] [[Tickets/BOXP-40|BOXP-40: 返事待ち]] #ticket status::blocked priority::critical assignee::boxp',
  '',
  '## Review',
  '',
  '- [ ] [[Tickets/BOXP-50|BOXP-50: 古い列]] #ticket status::review',
  '',
  '## Done',
  '',
  '- [x] [[Tickets/BOXP-60|BOXP-60: 済んだ]] #ticket status::done priority::medium assignee::boxp done::2026-12-03',
  '- [x] [BOXP-58: 古い形](Tickets/BOXP-58) #ticket status::done',
  '',
  '',
  '***',
  '',
  '## Archive',
  '',
  '- [x] [[Tickets/BOXP-7|BOXP-7: 重なった票]] #ticket status::done',
  '',
  '***',
  '',
  '## Archive',
  '',
  '- [x] [[Tickets/BOXP-2|BOXP-2: もっと古い]] #ticket status::done',
  '',
  '%% kanban:settings',
  '```',
  '{"kanban-plugin":"board"}',
  '```',
  '%%',
].join('\n')

describe('parseKanbanBoard', () => {
  const parsed = parseKanbanBoard(board)
  const col = (i: number) => parsed.columns[i]
  it('列はファイルの順。frontmatter と kanban:settings は列にしない', () => {
    expect(parsed.columns.map((c) => [c.name, c.kind])).toEqual([
      ['Task Board', 'rules'],
      ['Draft', 'lane'],
      ['Backlog', 'lane'],
      ['Ready', 'lane'],
      ['In Progress', 'lane'],
      ['Waiting', 'lane'],
      ['Blocked', 'lane'],
      ['Review', 'unknown'],
      ['Done', 'lane'],
      ['Archive', 'archive'],
      ['Archive', 'archive'],
    ])
    expect(JSON.stringify(parsed)).not.toContain('kanban-plugin')
  })
  it('票のカードは番号・題名・札を持ち、status と rev は出さない', () => {
    const card = col(3).items[0]
    expect(card).toMatchObject({
      type: 'ticket',
      id: 'BOXP-12',
      title: '盤を作る',
      priority: 'high',
      assignee: 'claude-opus',
      repos: ['boxp/arch'],
      line: '- [ ] [[Tickets/BOXP-12|BOXP-12: 盤を作る]] #ticket status::ready priority::high assignee::claude-opus repo::boxp/arch rev::abc',
      done: false,
    })
    expect(card).not.toHaveProperty('status')
    expect(card).not.toHaveProperty('rev')
    expect(col(4).items[0]).toMatchObject({ id: 'BOXP-20', repos: ['boxp/arch', 'boxp/lolice'] })
  })
  it('古いリンクの形も票のカード', () => {
    expect(col(8).items[1]).toMatchObject({ type: 'ticket', id: 'BOXP-58', title: '古い形', done: true })
  })
  it('文だけのカードと読めない行はファイルの位置に元の文字のまま', () => {
    expect(col(0).items).toEqual([
      {
        type: 'text',
        text: 'チケット実体は `Tickets/BOXP-N.md` に1件1ノートで作る。',
        line: expect.any(String),
        lineNo: 9,
        done: false,
      },
    ])
    expect(col(1).items.map((i) => [i.type, i.line])).toEqual([
      ['text', '- [ ] 題名だけのメモ'],
      ['unreadable', 'メモの続きの文'],
    ])
  })
  it('Archive 以外の列に同じ票が 2 枚以上あれば全部に重複', () => {
    const b7 = parsed.columns.flatMap((c) =>
      c.items
        .filter((i) => i.type === 'ticket' && i.id === 'BOXP-7')
        .map((i) => [c.kind, i.type === 'ticket' && i.duplicate]),
    )
    expect(b7).toEqual([
      ['lane', true],
      ['lane', true],
      ['archive', false],
    ])
  })
  it('件数と Blocked の数、版（sha256）を返す', () => {
    expect(col(8).count).toBe(2)
    expect(parsed.blocked).toBe(1)
    expect(parsed.version).toMatch(/^[0-9a-f]{64}$/)
    expect(parseKanbanBoard(`${board}\n`).version).not.toBe(parsed.version)
  })
  it('待機の札: 時刻と依存票', () => {
    expect(col(5).items[0]).toMatchObject({ wait: { until: '2026-12-05T00:00:00Z' } })
    expect(col(5).items[1]).toMatchObject({
      wait: { tickets: ['BOXP-1032', 'BOXP-1033', 'BOXP-1034'] },
      priority: 'urgent',
    })
  })
  it('表示文の \\] は ] として読み、票のカードにする（Obsidian がエスケープした形）', () => {
    const b = parseKanbanBoard(
      '## Done\n- [x] [[Tickets/BOXP-7001|BOXP-7001: [合成\\] 見本の票]] #ticket priority::low\n',
    )
    expect(b.columns[0].items[0]).toMatchObject({
      type: 'ticket',
      id: 'BOXP-7001',
      title: '[合成] 見本の票',
      priority: 'low',
    })
  })
  it('札はリンクの後ろだけから読む', () => {
    const b = parseKanbanBoard(
      '## Ready\n- [ ] [[Tickets/BOXP-9|BOXP-9: priority::low の説明]] #ticket priority::high\n',
    )
    expect(b.columns[0].items[0]).toMatchObject({ id: 'BOXP-9', title: 'priority::low の説明', priority: 'high' })
  })
  it('CRLF の盤は LF の盤と同じ列・カード・件数。版は元の入力の hash', () => {
    const crlf = parseKanbanBoard(board.replace(/\n/g, '\r\n'))
    const strip = (b: typeof parsed) =>
      b.columns.map((c) => [c.name, c.kind, c.count, c.items.map((i) => [i.type, i.type === 'ticket' ? i.id : ''])])
    expect(strip(crlf)).toEqual(strip(parsed))
    expect(crlf.blocked).toBe(parsed.blocked)
    expect(crlf.version).not.toBe(parsed.version)
    expect(JSON.stringify(crlf)).not.toContain('\\r')
  })
  it('見出しの無い盤・空の列', () => {
    expect(parseKanbanBoard('').columns).toEqual([])
    const empty = parseKanbanBoard('## Draft\n\n\n## Ready\n')
    expect(empty.columns.map((c) => [c.name, c.count])).toEqual([
      ['Draft', 0],
      ['Ready', 0],
    ])
  })
})

describe('parseKanbanTicket', () => {
  const text = [
    '---',
    'id: BOXP-12',
    'status: ready',
    'priority: high',
    'assignee: claude-opus',
    'repo: boxp/arch',
    'board_rev: abc',
    'todo_rev: 123',
    'created: 2026-12-03',
    'tags:',
    '  - ticket',
    '---',
    '',
    '# BOXP-12: 盤を作る',
    '',
    '## Summary',
    '',
    '家に盤を作る。',
    '',
    '## Conditions',
    '',
    '- CD-01 【制約】本番を試験に使わない',
    '',
    '## Notes',
    '',
    '- 2026-12-03: 始めた',
  ].join('\n')
  it('題名・表示する項目・節をファイルの順で返し、機械用の項目は出さない', () => {
    const t = parseKanbanTicket('BOXP-12', text)
    expect(t.title).toBe('盤を作る')
    expect(t.fields).toEqual({
      status: 'ready',
      priority: 'high',
      assignee: 'claude-opus',
      repo: 'boxp/arch',
      created: '2026-12-03',
    })
    expect(t.sections.map((s) => [s.name, s.locked])).toEqual([
      ['Summary', false],
      ['Conditions', true],
      ['Notes', false],
    ])
    expect(t.sections[0].body).toBe('家に盤を作る。')
    expect(JSON.stringify(t)).not.toContain('board_rev')
    expect(JSON.stringify(t)).not.toContain('todo_rev')
  })
  it('CRLF の票も LF と同じ項目と節', () => {
    const lf = parseKanbanTicket('BOXP-12', text)
    expect(parseKanbanTicket('BOXP-12', text.replace(/\n/g, '\r\n'))).toEqual(lf)
  })
})

describe('createKanban', () => {
  const okFetch = (map: Record<string, unknown>) =>
    (async (url: string | URL | Request) => {
      const body = map[String(url)]
      if (body === undefined) return new Response('nf', { status: 404 })
      return new Response(JSON.stringify(body), { status: 200 })
    }) as typeof fetch
  const base = 'http://board.test/api/kohako/raw'
  it('読み取り口が未設定なら disabled', async () => {
    const k = createKanban({ base: '', fetch: okFetch({}), now: () => 0 })
    expect(await k.board()).toEqual({ state: 'disabled' })
    expect(await k.ticket('BOXP-1')).toEqual({ state: 'disabled' })
  })
  it('盤の Markdown を解析して返す。読めなければ unavailable（件数 0 と区別）', async () => {
    const k = createKanban({
      base,
      fetch: okFetch({ [`${base}/board`]: { schema: 'kohako-board-raw/v1', text: board } }),
      now: () => Date.parse('2026-12-03T00:00:00Z'),
    })
    const r = await k.board()
    expect(r.state).toBe('ok')
    if (r.state === 'ok') {
      expect(r.board.columns).toHaveLength(11)
      expect(r.fetchedAt).toBe('2026-12-03T00:00:00.000Z')
    }
    const bad = createKanban({ base, fetch: okFetch({}), now: () => 0 })
    expect(await bad.board()).toEqual({ state: 'unavailable' })
  })
  it('票番号は BOXP-数字だけ。無い票は not_found', async () => {
    const k = createKanban({
      base,
      fetch: okFetch({
        [`${base}/tickets/BOXP-12`]: { schema: 'kohako-ticket-raw/v1', id: 'BOXP-12', text: '# BOXP-12: 盤\n' },
      }),
      now: () => 0,
    })
    expect(await k.ticket('../x')).toEqual({ state: 'not_found' })
    expect(await k.ticket('BOXP-99')).toEqual({ state: 'not_found' })
    expect(await k.ticket('BOXP-12')).toMatchObject({ state: 'ok', ticket: { id: 'BOXP-12', title: '盤' } })
  })
  it('合成の盤は実在の票番号を含まない', () => {
    const s = syntheticBoard()
    expect(s.columns.length).toBeGreaterThan(3)
    for (const c of s.columns) for (const i of c.items) if (i.type === 'ticket') expect(i.id).toMatch(/^BOXP-9\d{4}$/)
  })
})
