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
