import { describe, expect, it } from 'vitest'
import { createKanbanApply, validateApply } from './kanban.js'

// 期待値は vault Projects/kohako-home/kanban-board-spec.md「段 2a の家と BFF」の例から作る。実装から写さない。
// 票番号・行はすべて合成。

describe('validateApply（BFF で確かめる形）', () => {
  it('並べ替えは決まった項目だけを送る', () => {
    expect(
      validateApply({ op: 'reorder', op_id: 'op-0000001', lane: 'Ready', line: '- [ ] A', before: null, extra: 1 }),
    ).toEqual({ ok: true, body: { op: 'reorder', op_id: 'op-0000001', lane: 'Ready', line: '- [ ] A', before: null } })
    expect(
      validateApply({ op: 'reorder', op_id: 'op-0000001', lane: 'Backlog', line: '- [ ] A', before: '- [ ] B' }),
    ).toMatchObject({ ok: true, body: { before: '- [ ] B' } })
    for (const lane of ['Draft', 'Backlog', 'Ready', 'Waiting', 'Blocked'])
      expect(validateApply({ op: 'reorder', op_id: 'op-0000001', lane, line: 'x', before: null }).ok).toBe(true)
  })
  it('作業中と Done は並べ替えない（lane_locked）', () => {
    for (const lane of ['In Progress', 'Done'])
      expect(validateApply({ op: 'reorder', op_id: 'op-0000001', lane, line: 'x', before: null })).toEqual({
        ok: false,
        reason: 'lane_locked',
      })
  })
  it('形が違えば bad_request', () => {
    const bad = [
      null,
      [],
      'x',
      { op: 'move', op_id: 'op-0000001' },
      { op: 'reorder', op_id: 'x', lane: 'Ready', line: 'a', before: null },
      { op: 'reorder', op_id: 'op 0000001', lane: 'Ready', line: 'a', before: null },
      { op: 'reorder', op_id: 'a'.repeat(65), lane: 'Ready', line: 'a', before: null },
      { op: 'reorder', op_id: 'op-0000001', lane: 'Archive', line: 'a', before: null },
      { op: 'reorder', op_id: 'op-0000001', lane: 'Ready', line: 1, before: null },
      { op: 'reorder', op_id: 'op-0000001', lane: 'Ready', line: 'a' },
      { op: 'reorder', op_id: 'op-0000001', lane: 'Ready', line: 'a', before: 3 },
      { op: 'note', op_id: 'op-0000002', ticket: 'BOXP-7001', text: '  ' },
      { op: 'note', op_id: 'op-0000002', ticket: 'BOXP-7001', text: 'a'.repeat(4001) },
      { op: 'note', op_id: 'op-0000002', ticket: 'boxp-7001', text: 'a' },
      { op: 'note', op_id: 'op-0000002', ticket: 'BOXP-1234567', text: 'a' },
      { op: 'note', op_id: 'op-0000002', ticket: 'BOXP-7001' },
    ]
    for (const b of bad) expect(validateApply(b)).toEqual({ ok: false, reason: 'bad_request' })
  })
  it('メモは票と文だけを送る', () => {
    expect(validateApply({ op: 'note', op_id: 'op-0000002', ticket: 'BOXP-7001', text: '見たよ', lane: 'x' })).toEqual({
      ok: true,
      body: { op: 'note', op_id: 'op-0000002', ticket: 'BOXP-7001', text: '見たよ' },
    })
    expect(validateApply({ op: 'note', op_id: 'op-0000002', ticket: 'BOXP-7001', text: 'a'.repeat(4000) }).ok).toBe(
      true,
    )
  })
})

// 段 2b-1: 題名と優先度の編集（kanban-board-spec.md「段 2b-1」の BFF の例）
describe('validateApply edit（題名・優先度）', () => {
  const ok = {
    op: 'edit',
    op_id: 'op-0000003',
    ticket: 'BOXP-7001',
    lane: 'Ready',
    line: '- [ ] A',
    field: 'priority',
    from: 'medium',
    to: 'high',
  }
  it('決まった項目だけを送る', () => {
    expect(validateApply({ ...ok, x: 1 })).toEqual({ ok: true, body: ok })
    for (const lane of ['Draft', 'Backlog', 'Ready', 'Blocked', 'Done'])
      expect(validateApply({ ...ok, lane }).ok).toBe(true)
    for (const to of ['critical', 'high', 'low']) expect(validateApply({ ...ok, to }).ok).toBe(true)
    expect(validateApply({ ...ok, field: 'title', from: '合成の票', to: '合成の票 [改]' }).ok).toBe(true)
    expect(validateApply({ ...ok, field: 'title', from: 'a', to: '題'.repeat(120) }).ok).toBe(true)
    expect(validateApply({ ...ok, field: 'title', from: 'a', to: '😀'.repeat(120) }).ok).toBe(true)
  })
  it('作業中と Waiting は書かない（lane_locked）', () => {
    for (const lane of ['In Progress', 'Waiting'])
      expect(validateApply({ ...ok, lane })).toEqual({ ok: false, reason: 'lane_locked' })
  })
  it('形が違えば bad_request', () => {
    const bad = [
      { ...ok, to: 'urgent' },
      { ...ok, to: 'High' },
      { ...ok, to: 'medium' },
      { ...ok, field: 'assignee' },
      { ...ok, lane: 'Archive' },
      { ...ok, ticket: 'BOXP-1/../x' },
      { ...ok, line: 'a\nb' },
      { ...ok, line: 3 },
      { ...ok, from: null },
      { ...ok, from: 'a\nb' },
      { ...ok, from: 'a'.repeat(201) },
      { ...ok, field: 'title', to: '' },
      { ...ok, field: 'title', to: ' 前に空白' },
      { ...ok, field: 'title', to: '後に空白 ' },
      { ...ok, field: 'title', to: '改\n行' },
      { ...ok, field: 'title', to: 'タブ\tあり' },
      { ...ok, field: 'title', to: '題'.repeat(121) },
      { ...ok, field: 'title', to: '合成 rev::r9' },
      { ...ok, field: 'title', to: 'a::b' },
      { ...ok, field: 'title', to: 'a [[b' },
      { ...ok, field: 'title', to: 'a ]] b' },
      { ...ok, field: 'title', to: 'a | b' },
      { ...ok, field: 'title', from: '同じ', to: '同じ' },
    ]
    for (const b of bad) expect(validateApply(b), JSON.stringify(b)).toEqual({ ok: false, reason: 'bad_request' })
  })
})

describe('createKanbanApply（runner の適用口へ渡す）', () => {
  const TOKEN = 'synthetic-token-0123456789'
  const runner =
    (status: number, body: unknown, seen: { url?: string; init?: RequestInit }[] = []) =>
    async (url: string | URL | Request, init?: RequestInit) => {
      seen.push({ url: String(url), init })
      return new Response(typeof body === 'string' ? body : JSON.stringify(body), { status })
    }
  const req = { op: 'reorder', op_id: 'op-0000001', lane: 'Ready', line: '- [ ] A', before: null }

  it('URL か token が無い（token が 16 文字未満も）なら開かない', () => {
    expect(createKanbanApply({ url: '', token: TOKEN, fetch: runner(200, {}) as never })).toBeUndefined()
    expect(createKanbanApply({ url: 'http://r/apply', token: '', fetch: runner(200, {}) as never })).toBeUndefined()
    expect(
      createKanbanApply({ url: 'http://r/apply', token: 'short', fetch: runner(200, {}) as never }),
    ).toBeUndefined()
  })
  it('token を付けて決まった項目だけを送り、200 の結果をそのまま返す', async () => {
    const seen: { url?: string; init?: RequestInit }[] = []
    const a = createKanbanApply({
      url: 'http://r/apply',
      token: TOKEN,
      fetch: runner(200, { op_id: 'op-0000001', result: 'applied', replayed: false }, seen) as never,
    })
    expect(await a?.apply({ ...req, extra: 'x' })).toEqual({
      status: 200,
      body: { op_id: 'op-0000001', result: 'applied', replayed: false },
    })
    expect(seen[0].url).toBe('http://r/apply')
    expect(seen[0].init?.method).toBe('POST')
    expect(new Headers(seen[0].init?.headers).get('authorization')).toBe(`Bearer ${TOKEN}`)
    expect(JSON.parse(String(seen[0].init?.body))).toEqual(req)
  })
  it('runner の 400 rejected もそのまま返す。conflict・held も 200 のまま', async () => {
    const body = { op_id: 'op-0000001', result: 'rejected', replayed: false, reason: 'unknown_lane' }
    expect(await createKanbanApply({ url: 'u', token: TOKEN, fetch: runner(400, body) as never })?.apply(req)).toEqual({
      status: 400,
      body,
    })
    for (const result of ['conflict', 'held']) {
      const b = { op_id: 'op-0000001', result, replayed: true, reason: 'x' }
      expect(await createKanbanApply({ url: 'u', token: TOKEN, fetch: runner(200, b) as never })?.apply(req)).toEqual({
        status: 200,
        body: b,
      })
    }
  })
  it('形が違えば runner へ送らない', async () => {
    const seen: { url?: string; init?: RequestInit }[] = []
    const a = createKanbanApply({ url: 'u', token: TOKEN, fetch: runner(200, {}, seen) as never })
    expect(await a?.apply({ ...req, lane: 'Done' })).toEqual({
      status: 400,
      body: { result: 'rejected', reason: 'lane_locked' },
    })
    expect(await a?.apply({ ...req, op_id: 'x' })).toEqual({
      status: 400,
      body: { result: 'rejected', reason: 'bad_request' },
    })
    expect(seen).toEqual([])
  })
  it('届かない・401・404・405・413・500・形の違う本文は 503 apply_unavailable', async () => {
    const unavailable = { status: 503, body: { error: 'apply_unavailable' } }
    for (const [s, b] of [
      [401, { error: 'unauthorized' }],
      [404, {}],
      [405, {}],
      [413, {}],
      [500, { op_id: 'op-0000001', result: 'applied' }],
      [200, 'not json'],
      [200, { op_id: 'op-0000001', result: 'done' }],
      [200, { result: 'applied' }],
      [400, { error: 'x' }],
    ] as const)
      expect(await createKanbanApply({ url: 'u', token: TOKEN, fetch: runner(s, b) as never })?.apply(req)).toEqual(
        unavailable,
      )
    const down = async () => {
      throw new TypeError('fetch failed')
    }
    expect(await createKanbanApply({ url: 'u', token: TOKEN, fetch: down as never })?.apply(req)).toEqual(unavailable)
  })
})

// 段 2b-2a: 本文の節の編集（vault の仕様「段 2b-2a」の例から。票は合成）。
describe('validateApply section（本文の節）', () => {
  const base = {
    op: 'section',
    op_id: 'op-s000001',
    ticket: 'BOXP-7001',
    lane: 'Ready',
    line: '- [ ] [[Tickets/BOXP-7001|BOXP-7001: 合成の票]] #ticket rev::r1',
    section: 'Summary',
    from: '合成',
  }
  it('決まった項目だけを、to の前後の空白を除いて送る', () => {
    expect(validateApply({ ...base, to: '\n 合成の要約\n\n- 箇条 \n\n', x: 1 })).toEqual({
      ok: true,
      body: {
        op: 'section',
        op_id: 'op-s000001',
        ticket: 'BOXP-7001',
        lane: 'Ready',
        line: base.line,
        section: 'Summary',
        from: '合成',
        to: '合成の要約\n\n- 箇条',
      },
    })
    for (const section of ['Summary', 'Acceptance Criteria', 'Context'])
      expect(validateApply({ ...base, section, to: '新しい' }).ok).toBe(true)
    expect(validateApply({ ...base, section: 'Context', from: '', to: '背景の文' }).ok).toBe(true)
    expect(validateApply({ ...base, to: '' }).ok).toBe(true)
    for (const good of ['### 小見出し', '#タグ', 'a\n    ## コードの字下げ', 'a\tb'])
      expect(validateApply({ ...base, to: good }).ok, good).toBe(true)
  })
  it('作業中と Waiting は lane_locked', () => {
    for (const lane of ['In Progress', 'Waiting'])
      expect(validateApply({ ...base, lane, to: 'x' })).toEqual({ ok: false, reason: 'lane_locked' })
  })
  it('形の違いは送らない（bad_request）', () => {
    const bad = { ok: false, reason: 'bad_request' }
    for (const section of ['Plan', 'Notes', 'Conditions', 'summary', undefined])
      expect(validateApply({ ...base, section, to: 'x' }), String(section)).toEqual(bad)
    for (const to of [
      '## 新しい節',
      '    ## 前後の空白を除くと見出し',
      '前\n# BOXP-7001: 偽',
      '   ## 字下げ',
      'a\n#\nb',
      'a\n##\tタブ',
      'kohako-home op:x',
      'a\r\nb',
      'a\u0007b',
      'あ'.repeat(8001),
      1,
    ])
      expect(validateApply({ ...base, to }), String(to).slice(0, 20)).toEqual(bad)
    expect(validateApply({ ...base, to: '  合成  \n\n' })).toEqual(bad)
    expect(validateApply({ ...base, from: 'a\rb', to: 'x' })).toEqual(bad)
    expect(validateApply({ ...base, from: 'a'.repeat(8001), to: 'x' })).toEqual(bad)
    expect(validateApply({ ...base, ticket: 'X-1', to: 'x' })).toEqual(bad)
    expect(validateApply({ ...base, line: 'a\nb', to: 'x' })).toEqual(bad)
    expect(validateApply({ ...base, to: 'あ'.repeat(8000) }).ok).toBe(true)
  })
})

// 段 2b-2b: 起票。期待値は仕様ノート「段 2b-2b: 起票」の例から作る。
describe('validateApply create（起票）', () => {
  const base = { op: 'create', op_id: 'op-c000001', lane: 'Ready', title: '合成の新しい票', priority: 'high' }
  it('決まった項目だけを、題名と Summary の前後の空白を除いて送る', () => {
    expect(validateApply({ ...base, summary: '\n 要約 \n', assignee: 'claude-opus', x: 1 })).toEqual({
      ok: true,
      body: {
        op: 'create',
        op_id: 'op-c000001',
        lane: 'Ready',
        title: '合成の新しい票',
        priority: 'high',
        summary: '要約',
      },
    })
    expect(validateApply({ ...base, title: '  合成  ' })).toMatchObject({
      ok: true,
      body: { title: '合成', summary: '' },
    })
    for (const lane of ['Backlog', 'Ready', 'Blocked']) expect(validateApply({ ...base, lane }).ok, lane).toBe(true)
    for (const p of ['critical', 'high', 'medium', 'low'])
      expect(validateApply({ ...base, priority: p }).ok, p).toBe(true)
    expect(validateApply({ ...base, title: 'a]b\\c' }).ok).toBe(true)
    expect(validateApply({ ...base, title: 'あ'.repeat(120) }).ok).toBe(true)
    expect(validateApply({ ...base, summary: '### 小見出し\n本文' }).ok).toBe(true)
  })
  it('作業中・Waiting・Done は lane_locked', () => {
    for (const lane of ['In Progress', 'Waiting', 'Done'])
      expect(validateApply({ ...base, lane })).toEqual({ ok: false, reason: 'lane_locked' })
  })
  it('形の違いは送らない（bad_request）', () => {
    const bad = { ok: false, reason: 'bad_request' }
    for (const lane of ['Draft', 'Archive', 'Review', undefined])
      expect(validateApply({ ...base, lane }), String(lane)).toEqual(bad)
    for (const title of ['a::b', '[[x', 'x]]', 'a|b', '', '   ', 'あ'.repeat(121), 'a\u0007', 1])
      expect(validateApply({ ...base, title }), String(title).slice(0, 10)).toEqual(bad)
    expect(validateApply({ ...base, priority: 'urgent' })).toEqual(bad)
    for (const summary of ['## 節', 'a\n# BOXP-1: 偽', 'kohako-home op:x', 'a\u0007', 'a\r\nb', 'あ'.repeat(8001), 1])
      expect(validateApply({ ...base, summary }), String(summary).slice(0, 10)).toEqual(bad)
  })
})

describe('createKanbanApply create の応答', () => {
  const TOKEN = 'synthetic-token-0123456789'
  const runner = (body: unknown) => async () => new Response(JSON.stringify(body), { status: 200 })
  const req = { op: 'create', op_id: 'op-c000001', lane: 'Ready', title: '合成', priority: 'medium' }
  it('ticket は BOXP-数字 の形の時だけ返す', async () => {
    const ok = { op_id: 'op-c000001', result: 'applied', replayed: false, ticket: 'BOXP-7006' }
    expect((await createKanbanApply({ url: 'u', token: TOKEN, fetch: runner(ok) as never })?.apply(req))?.body).toEqual(
      ok,
    )
    for (const ticket of ['../x', 'BOXP-x', 7006]) {
      const r = await createKanbanApply({ url: 'u', token: TOKEN, fetch: runner({ ...ok, ticket }) as never })?.apply(
        req,
      )
      expect(r?.body, String(ticket)).toEqual({ op_id: 'op-c000001', result: 'applied', replayed: false })
    }
  })
})

// 段 2b-3a: move（担当が本人の票の列の移動）。期待値は vault の仕様ノート「段 2b-3a」の BFF の項から。
describe('validateApply move', () => {
  const base = { op: 'move', op_id: 'op-m000001', ticket: 'BOXP-7001', lane: 'Ready', line: '- [ ] A', to: 'Backlog' }
  it('決まった項目だけを送る', () => {
    expect(validateApply({ ...base, x: 1 })).toEqual({
      ok: true,
      body: { op: 'move', op_id: 'op-m000001', ticket: 'BOXP-7001', lane: 'Ready', line: '- [ ] A', to: 'Backlog' },
    })
    expect(validateApply({ ...base, to: 'Done', close: 'completed' })).toMatchObject({
      ok: true,
      body: { to: 'Done', close: 'completed' },
    })
    expect(validateApply({ ...base, to: 'Done', close: 'cancelled', reason: 'moved' })).toMatchObject({
      ok: true,
      body: { to: 'Done', close: 'cancelled', reason: 'moved' },
    })
    for (const [lane, to] of [
      ['Backlog', 'Ready'],
      ['Blocked', 'Backlog'],
      ['Done', 'Ready'],
    ])
      expect(validateApply({ ...base, lane, to }).ok, `${lane}->${to}`).toBe(true)
  })
  it('作業中と Waiting は lane_locked', () => {
    for (const [lane, to] of [
      ['Ready', 'In Progress'],
      ['Ready', 'Waiting'],
      ['Waiting', 'Ready'],
      ['In Progress', 'Done'],
    ])
      expect(validateApply({ ...base, lane, to, close: to === 'Done' ? 'completed' : undefined })).toEqual({
        ok: false,
        reason: 'lane_locked',
      })
  })
  it('形の違いは送らない（bad_request）', () => {
    const bad = { ok: false, reason: 'bad_request' }
    for (const [lane, to] of [
      ['Ready', 'Draft'],
      ['Ready', 'Archive'],
      ['Draft', 'Ready'],
      ['Ready', 'Ready'],
    ])
      expect(validateApply({ ...base, lane, to }), `${lane}->${to}`).toEqual(bad)
    for (const extra of [
      { to: 'Done' },
      { to: 'Backlog', close: 'completed' },
      { to: 'Done', close: 'cancelled' },
      { to: 'Done', close: 'completed', reason: 'moved' },
      { to: 'Done', close: 'maybe' },
      { to: 'Done', close: 'cancelled', reason: 'why' },
      { to: 'Backlog', reason: 'moved' },
    ])
      expect(validateApply({ ...base, ...extra }), JSON.stringify(extra)).toEqual(bad)
    expect(validateApply({ ...base, ticket: 'X-1' })).toEqual(bad)
    expect(validateApply({ ...base, line: 'a\nb' })).toEqual(bad)
  })
})

describe('createKanbanApply busy の応答', () => {
  const TOKEN = 'synthetic-token-0123456789'
  it('runner の busy（200）はそのまま家へ返す', async () => {
    const busy = { op_id: 'op-m000001', result: 'busy', replayed: false, reason: 'running' }
    const fetch = async () => new Response(JSON.stringify(busy), { status: 200 })
    const req = { op: 'move', op_id: 'op-m000001', ticket: 'BOXP-7001', lane: 'Ready', line: '- [ ] A', to: 'Backlog' }
    expect(await createKanbanApply({ url: 'u', token: TOKEN, fetch: fetch as never })?.apply(req)).toEqual({
      status: 200,
      body: busy,
    })
  })
})

// 段 2b-3b: assign（担当を本人へ戻す）。期待値は vault の仕様ノート「段 2b-3b」の BFF の項から。
describe('validateApply assign', () => {
  const base = {
    op: 'assign',
    op_id: 'op-a000001',
    ticket: 'BOXP-7001',
    lane: 'Ready',
    line: '- [ ] A',
    from: 'claude-opus',
    to: 'boxp',
  }
  it('決まった項目だけを送る', () => {
    expect(validateApply({ ...base, x: 1 })).toEqual({ ok: true, body: base })
    for (const lane of ['Backlog', 'Ready', 'Blocked', 'Done'])
      expect(validateApply({ ...base, lane }).ok, lane).toBe(true)
    for (const from of ['codex', 'hermes-agent', 'a.b_c-1'])
      expect(validateApply({ ...base, from }).ok, from).toBe(true)
  })
  it('作業中と Waiting は lane_locked', () => {
    for (const lane of ['In Progress', 'Waiting'])
      expect(validateApply({ ...base, lane })).toEqual({ ok: false, reason: 'lane_locked' })
  })
  it('形の違いは送らない（bad_request）', () => {
    const bad = { ok: false, reason: 'bad_request' }
    for (const extra of [
      { to: 'claude-opus' },
      { to: undefined },
      { from: 'boxp' },
      { from: 'Bad Name' },
      { from: '' },
      { from: '-x' },
      { from: 'a'.repeat(65) },
      { lane: 'Draft' },
      { lane: 'Archive' },
      { ticket: 'X-1' },
      { line: 'a\nb' },
    ])
      expect(validateApply({ ...base, ...extra }), JSON.stringify(extra)).toEqual(bad)
  })
})
