import { describe, expect, it } from 'vitest'
import type { Board, BoardColumn, BoardItem, BoardTicket } from './board'
import {
  type AssignIntent,
  assignAfter,
  assignBody,
  assignMessage,
  assignOp,
  assignStore,
  assignTarget,
  type PendingAssign,
} from './assignUi'
import type { KV } from './noteStore'

// 期待値は vault Projects/kohako-home/kanban-board-spec.md の「段 2b-3b の家の画面」と 974 の文言（W 番号）から作る。
const LINE =
  '- [ ] [[Tickets/BOXP-7001|BOXP-7001: 合成の票]] #ticket status::ready priority::medium assignee::claude-opus rev::r1'
const card = (over: Partial<BoardTicket> = {}): BoardTicket => ({
  type: 'ticket',
  id: 'BOXP-7001',
  title: '合成の票',
  priority: 'medium',
  assignee: 'claude-opus',
  repos: [],
  wait: null,
  doneAt: null,
  duplicate: false,
  done: false,
  line: LINE,
  lineNo: 1,
  ...over,
})
const col = (name: string, items: BoardItem[], kind: BoardColumn['kind'] = 'lane'): BoardColumn => ({
  name,
  kind,
  count: items.length,
  items,
})
const board = (cols: BoardColumn[]): Board => ({ version: 'v', blocked: 0, columns: cols })
const ok = { writable: true, stale: false }

describe('段 2b-3b の家: 「自分の担当にする」を出す条件', () => {
  it('Ready の AI 担当の票で、票の担当もカードと同じなら出す', () => {
    expect(assignTarget(board([col('Ready', [card()])]), 'BOXP-7001', 'claude-opus', ok)).toEqual({
      ticket: 'BOXP-7001',
      lane: 'Ready',
      line: LINE,
      from: 'claude-opus',
    })
  })
  it('Backlog・Blocked・Done でも出す', () => {
    for (const lane of ['Backlog', 'Blocked', 'Done'])
      expect(assignTarget(board([col(lane, [card()])]), 'BOXP-7001', 'claude-opus', ok)?.lane).toBe(lane)
    const done =
      '- [x] [[Tickets/BOXP-7001|BOXP-7001: 合成の票]] #ticket status::done assignee::codex rev::r1 done::2026-12-01'
    expect(
      assignTarget(
        board([col('Done', [card({ assignee: 'codex', line: done, done: true })])]),
        'BOXP-7001',
        'codex',
        ok,
      )?.from,
    ).toBe('codex')
  })
  it('担当が boxp・担当なし・担当の札が 2 つ・形の違う担当では出さない', () => {
    const t = (over: Partial<BoardTicket>, ticketAssignee: string | undefined) =>
      assignTarget(board([col('Ready', [card(over)])]), 'BOXP-7001', ticketAssignee, ok)
    expect(t({ assignee: 'boxp', line: LINE.replace('claude-opus', 'boxp') }, 'boxp')).toBeNull()
    expect(t({ assignee: null, line: LINE.replace(' assignee::claude-opus', '') }, undefined)).toBeNull()
    expect(t({ line: LINE.replace('rev::r1', 'assignee::codex rev::r1') }, 'claude-opus')).toBeNull()
    expect(t({ assignee: 'Bad', line: LINE.replace('claude-opus', 'Bad') }, 'Bad')).toBeNull()
  })
  it('票の担当がカードと違えば出さない', () => {
    expect(assignTarget(board([col('Ready', [card()])]), 'BOXP-7001', 'codex', ok)).toBeNull()
    expect(assignTarget(board([col('Ready', [card()])]), 'BOXP-7001', undefined, ok)).toBeNull()
  })
  it('禁じた列・重複・rev なし・閲覧のみ・盤が古い・盤なしでは出さない', () => {
    for (const lane of ['In Progress', 'Waiting', 'Draft'])
      expect(assignTarget(board([col(lane, [card()])]), 'BOXP-7001', 'claude-opus', ok)).toBeNull()
    expect(assignTarget(board([col('Archive', [card()], 'archive')]), 'BOXP-7001', 'claude-opus', ok)).toBeNull()
    expect(assignTarget(board([col('Ready', [card({ duplicate: true })])]), 'BOXP-7001', 'claude-opus', ok)).toBeNull()
    expect(
      assignTarget(
        board([col('Ready', [card({ line: LINE.replace(' rev::r1', '') })])]),
        'BOXP-7001',
        'claude-opus',
        ok,
      ),
    ).toBeNull()
    expect(
      assignTarget(board([col('Ready', [card()])]), 'BOXP-7001', 'claude-opus', { writable: false, stale: false }),
    ).toBeNull()
    expect(
      assignTarget(board([col('Ready', [card()])]), 'BOXP-7001', 'claude-opus', { writable: true, stale: true }),
    ).toBeNull()
    expect(assignTarget(null, 'BOXP-7001', 'claude-opus', ok)).toBeNull()
  })
  it('Archive 以外に 2 枚あれば出さない（Archive の 1 枚は数えない）', () => {
    expect(
      assignTarget(board([col('Ready', [card()]), col('Backlog', [card()])]), 'BOXP-7001', 'claude-opus', ok),
    ).toBeNull()
    expect(
      assignTarget(board([col('Ready', [card()]), col('Archive', [card()], 'archive')]), 'BOXP-7001', 'claude-opus', ok)
        ?.lane,
    ).toBe('Ready')
  })
})

const A: AssignIntent = { ticket: 'BOXP-7001', lane: 'Ready', line: LINE, from: 'claude-opus' }

describe('段 2b-3b の家: 送る本文と帯', () => {
  it('送る本文', () => {
    expect(assignBody('X1234567', A)).toEqual({
      op: 'assign',
      op_id: 'X1234567',
      ticket: 'BOXP-7001',
      lane: 'Ready',
      line: LINE,
      from: 'claude-opus',
      to: 'boxp',
    })
  })
  it('結果の帯', () => {
    expect(assignMessage('BOXP-7001', { status: 200, result: 'applied' })).toEqual({
      text: 'BOXP-7001 を自分の担当にしました',
      alert: false,
    })
    expect(assignMessage('BOXP-7001', { status: 200, result: 'conflict', reason: 'changed' })).toEqual({
      text: 'BOXP-7001 は先に更新されていました。最新の盤を表示しています',
      alert: true,
    })
    expect(assignMessage('BOXP-7001', { status: 200, result: 'held', reason: 'conflict_copy' }).text).toBe(
      'この票か盤に競合の写しがあります。Obsidian でどちらを残すか決めるまで、書き込みを止めています。',
    )
    expect(assignMessage('BOXP-7001', { status: 200, result: 'held', reason: 'wait' })).toEqual({
      text: 'BOXP-7001 は保留中のため担当を変えていません',
      alert: true,
    })
    expect(assignMessage('BOXP-7001', { status: 200, result: 'busy', reason: 'running' }).text).toBe(
      '作業中のため担当を変えられませんでした',
    )
    expect(assignMessage('BOXP-7001', { status: 400, result: 'rejected' }).text).toBe('担当を変えられませんでした')
    expect(assignMessage('BOXP-7001', { status: 400 }).text).toBe('担当を変えられませんでした')
    expect(assignMessage('BOXP-7001', { status: 503 }).text).toBe('通信が切れているため、今は変更できません')
    expect(assignMessage('BOXP-7001', { status: 0 }).alert).toBe(true)
  })
})

describe('段 2b-3b の家: 操作ID の決まり（例）', () => {
  it('busy の後の同じ中身は同じ操作ID、conflict の後は新しい', () => {
    let n = 0
    const fresh = () => `id-000000${++n}`
    const o1 = assignOp(null, A, fresh)
    const p1 = assignAfter(o1.pending, { status: 200, result: 'busy', reason: 'running' })
    const o2 = assignOp(p1, A, fresh)
    expect(o2.opId).toBe(o1.opId)
    const p2 = assignAfter(o2.pending, { status: 200, result: 'conflict' })
    expect(p2).toBeNull()
    expect(assignOp(p2, A, fresh).opId).not.toBe(o1.opId)
  })
})

describe('段 2b-3b の家: 操作ID の決まり（全順序・深さ 4）', () => {
  const B: AssignIntent = { ...A, lane: 'Backlog' }
  const replies = [
    { status: 200, result: 'applied' },
    { status: 200, result: 'conflict' },
    { status: 200, result: 'held', reason: 'revision' },
    { status: 400, result: 'rejected' },
    { status: 200, result: 'busy', reason: 'running' },
    { status: 503 },
  ]
  const unknownOrBusy = (r: { status: number; result?: string }) =>
    r.result === 'busy' || !((r.status === 200 || r.status === 400) && typeof r.result === 'string')
  type Step = [AssignIntent, (typeof replies)[number]]
  const steps: Step[] = [A, B].flatMap((m) => replies.map((r) => [m, r] as Step))
  const seqs = (d: number): Step[][] => (d === 0 ? [[]] : seqs(d - 1).flatMap((s) => steps.map((x) => [...s, x])))
  it('毎手、モデルと同じ操作ID を選ぶ', () => {
    let count = 0
    for (const seq of seqs(4)) {
      let n = 0
      const fresh = () => `id${++n}`
      let pending: PendingAssign | null = null
      let model: { m: AssignIntent; id: string } | null = null
      for (const [m, r] of seq) {
        const before = n
        const o = assignOp(pending, m, fresh)
        if (model && model.m === m) expect(o.opId).toBe(model.id)
        else {
          expect(n).toBe(before + 1)
          expect(o.opId).toBe(`id${n}`)
        }
        pending = assignAfter(o.pending, r)
        model = unknownOrBusy(r) ? { m, id: o.opId } : null
        expect(pending?.opId ?? null).toBe(model?.id ?? null)
      }
      count++
    }
    expect(count).toBe(12 ** 4)
  }, 60000)
})

describe('段 2b-3b の家: やりかけを端末に覚える', () => {
  const memKV = (): KV & { m: Map<string, string> } => {
    const m = new Map<string, string>()
    return {
      m,
      get length() {
        return m.size
      },
      key: (i) => [...m.keys()][i] ?? null,
      getItem: (k) => m.get(k) ?? null,
      setItem: (k, v) => void m.set(k, v),
      removeItem: (k) => void m.delete(k),
    }
  }
  const p: PendingAssign = { ...A, opId: 'op-a000001' }
  it('鍵 kohako-home-assign:{票} に覚え、読み直しても同じものが返る', () => {
    const kv = memKV()
    assignStore(kv).set(p)
    expect(JSON.parse(kv.m.get('kohako-home-assign:BOXP-7001') ?? '')).toEqual(p)
    expect(assignStore(kv).get('BOXP-7001')).toEqual(p)
    assignStore(kv).clear('BOXP-7001')
    expect(kv.m.size).toBe(0)
  })
  it('503 → 再読み込み → 同じカードで押すと同じ操作ID', () => {
    const kv = memKV()
    const s1 = assignStore(kv)
    const o = assignOp(s1.get('BOXP-7001'), A, () => 'op-a000009')
    const after = assignAfter(o.pending, { status: 503 })
    if (after) s1.set(after)
    expect(assignOp(assignStore(kv).get('BOXP-7001'), A, () => 'op-new00001').opId).toBe('op-a000009')
  })
  it('壊れた値・違う票・形の違う操作ID は読まない', () => {
    const kv = memKV()
    kv.m.set('kohako-home-assign:BOXP-7001', '{')
    expect(assignStore(kv).get('BOXP-7001')).toBeNull()
    kv.m.set('kohako-home-assign:BOXP-7001', JSON.stringify({ ...p, ticket: 'BOXP-7002' }))
    expect(assignStore(kv).get('BOXP-7001')).toBeNull()
    kv.m.set('kohako-home-assign:BOXP-7001', JSON.stringify({ ...p, opId: 'x' }))
    expect(assignStore(kv).get('BOXP-7001')).toBeNull()
  })
  it('保存できない時はページのメモリにだけ持つ', () => {
    const kv = memKV()
    kv.setItem = () => {
      throw new Error('quota')
    }
    const s = assignStore(kv)
    s.set(p)
    expect(s.get('BOXP-7001')).toEqual(p)
    expect(assignStore(null).get('BOXP-7001')).toBeNull()
  })
})
