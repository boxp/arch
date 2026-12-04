import { describe, expect, it } from 'vitest'
import type { BoardColumn, BoardItem, BoardTicket } from './board'
import type { KV } from './noteStore'
import {
  applyLocalMove,
  CLOSE_CHOICES,
  type MoveIntent,
  moveAfter,
  moveBody,
  moveItems,
  moveMessage,
  moveOp,
  moveStore,
  moveTargets,
  type PendingMove,
} from './moveUi'

// 期待値は vault Projects/kohako-home/kanban-board-spec.md の「段 2b-3a の家の画面」と 974 の文言（W 番号）から作る。
const LINE =
  '- [ ] [[Tickets/BOXP-7001|BOXP-7001: 合成の票]] #ticket status::ready priority::medium assignee::boxp rev::r1'
const card = (over: Partial<BoardTicket> = {}): BoardTicket => ({
  type: 'ticket',
  id: 'BOXP-7001',
  title: '合成の票',
  priority: 'medium',
  assignee: 'boxp',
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

describe('段 2b-3a の家: 項目を出す条件', () => {
  it('担当が本人の Backlog・Ready・Blocked の票は「移動」と「Done へ」', () => {
    for (const lane of ['Backlog', 'Ready', 'Blocked'])
      expect(moveItems(col(lane, []), card(), true)).toEqual({ move: true, done: true })
  })
  it('Done のカードは「移動」だけ', () => {
    expect(moveItems(col('Done', []), card({ done: true }), true)).toEqual({ move: true, done: false })
  })
  it('AI 担当・担当なし・重複・閲覧のみ・禁じた列では出さない', () => {
    const none = { move: false, done: false }
    expect(moveItems(col('Ready', []), card({ assignee: 'claude-opus' }), true)).toEqual(none)
    expect(moveItems(col('Ready', []), card({ assignee: null }), true)).toEqual(none)
    expect(moveItems(col('Ready', []), card({ duplicate: true }), true)).toEqual(none)
    expect(moveItems(col('Ready', []), card(), false)).toEqual(none)
    for (const lane of ['Draft', 'In Progress', 'Waiting']) expect(moveItems(col(lane, []), card(), true)).toEqual(none)
    expect(moveItems(col('Archive', [], 'archive'), card(), true)).toEqual(none)
  })
})

describe('段 2b-3a の家: 列を選ぶ（S4）と Done へ動かす（S10）', () => {
  it('行は Backlog・Ready・Blocked・Done、今の列は今ここ、Done は W-47', () => {
    expect(moveTargets('Ready')).toEqual([
      { lane: 'Backlog', current: false },
      { lane: 'Ready', current: true },
      { lane: 'Blocked', current: false },
      { lane: 'Done', current: false, note: '完了か取りやめを選びます' },
    ])
    expect(
      moveTargets('Done')
        .filter((t) => t.current)
        .map((t) => t.lane),
    ).toEqual(['Done'])
  })
  it('選択肢は W-58 の 4 つで、初めは完了した', () => {
    expect(CLOSE_CHOICES.map((c) => c.label)).toEqual([
      '完了した',
      '取りやめる（不要になった）',
      '取りやめる（別の票へ移した）',
      '取りやめる（その他）',
    ])
    expect(CLOSE_CHOICES.map((c) => [c.close, c.reason])).toEqual([
      ['completed', undefined],
      ['cancelled', 'unneeded'],
      ['cancelled', 'moved'],
      ['cancelled', 'other'],
    ])
  })
})

describe('段 2b-3a の家: 送る本文', () => {
  const base: MoveIntent = { ticket: 'BOXP-7001', lane: 'Ready', line: LINE, to: 'Backlog' }
  it('Backlog へ', () => {
    expect(moveBody('op-m000001', base)).toEqual({
      op: 'move',
      op_id: 'op-m000001',
      ticket: 'BOXP-7001',
      lane: 'Ready',
      line: LINE,
      to: 'Backlog',
    })
  })
  it('Done へ取りやめ（別の票へ移した）', () => {
    expect(moveBody('op-m000002', { ...base, to: 'Done', close: 'cancelled', reason: 'moved' })).toEqual({
      op: 'move',
      op_id: 'op-m000002',
      ticket: 'BOXP-7001',
      lane: 'Ready',
      line: LINE,
      to: 'Done',
      close: 'cancelled',
      reason: 'moved',
    })
  })
  it('Done へ完了は reason を送らない', () => {
    const b = moveBody('op-m000003', { ...base, to: 'Done', close: 'completed' })
    expect(b.close).toBe('completed')
    expect('reason' in b).toBe(false)
  })
})

describe('段 2b-3a の家: 帯', () => {
  const i: MoveIntent = { ticket: 'BOXP-7001', lane: 'Ready', line: LINE, to: 'Backlog' }
  const cancel: MoveIntent = { ...i, to: 'Done', close: 'cancelled', reason: 'unneeded' }
  it('applied', () => {
    expect(moveMessage(i, { status: 200, result: 'applied' })).toEqual({
      text: 'BOXP-7001 を Backlog へ動かしました',
      alert: false,
    })
    expect(moveMessage({ ...i, to: 'Done', close: 'completed' }, { status: 200, result: 'applied' }).text).toBe(
      'BOXP-7001 を Done へ動かしました',
    )
    expect(moveMessage(cancel, { status: 200, result: 'applied' }).text).toBe('BOXP-7001 を取りやめて閉じました')
  })
  it('conflict は W-74 と札 W-75', () => {
    expect(moveMessage(i, { status: 200, result: 'conflict', reason: 'line_not_found' })).toEqual({
      text: 'BOXP-7001 は先に更新されていました。最新の盤を表示しています',
      alert: true,
      tag: '先に更新されていました。動かしていません',
    })
  })
  it('held・busy・rejected・通信の失敗', () => {
    expect(moveMessage(i, { status: 200, result: 'held', reason: 'conflict_copy' })).toEqual({
      text: '盤に競合の写しがあります。Obsidian でどちらを残すか決めるまで、書き込みを止めています。',
      alert: true,
    })
    expect(moveMessage(i, { status: 200, result: 'held', reason: 'assignee' }).text).toBe(
      '担当が本人の票だけ動かせます',
    )
    expect(moveMessage(i, { status: 200, result: 'held', reason: 'revision' }).text).toBe(
      'BOXP-7001 は保留中のため動かしていません',
    )
    expect(moveMessage(i, { status: 200, result: 'busy', reason: 'running' }).text).toBe(
      '作業中のため動かせませんでした',
    )
    expect(moveMessage(i, { status: 400, result: 'rejected', reason: 'bad_lane' }).text).toBe(
      'この場所へは動かせません',
    )
    for (const r of [{ status: 503 }, { status: 0 }, { status: 200 }])
      expect(moveMessage(i, r)).toEqual({ text: '通信が切れているため、今は動かせません', alert: true })
  })
})

describe('段 2b-3a の家: 画面の上で動かす先の列のいちばん上へ', () => {
  it('元の列から抜き、先の列の先頭へ（読めない行は動かさない）', () => {
    const a = card()
    const other = card({ id: 'BOXP-7002', line: '- [ ] B' })
    const un: BoardItem = { type: 'unreadable', line: '- x', lineNo: 9 }
    const cols = [col('Backlog', [un, other]), col('Ready', [a])]
    const out = applyLocalMove(cols, 1, LINE, 'Backlog')
    expect(out[0].items).toEqual([a, un, other])
    expect(out[1].items).toEqual([])
    expect(cols[1].items).toEqual([a]) // 元は変えない
  })
  it('行が見つからない・先の列が無い時はそのまま', () => {
    const cols = [col('Ready', [card()])]
    expect(applyLocalMove(cols, 0, '- [ ] 無い', 'Backlog')).toBe(cols)
    expect(applyLocalMove(cols, 0, LINE, 'Backlog')).toBe(cols)
  })
})

describe('段 2b-3a の家: 操作ID の決まり（例）', () => {
  const i: MoveIntent = { ticket: 'BOXP-7001', lane: 'Ready', line: LINE, to: 'Backlog' }
  let n = 0
  const fresh = () => `op-new${++n}`
  it('503 → 同じ移動は同じ操作ID → applied → 次は新しい', () => {
    const x = moveOp(null, i, fresh)
    const p = moveAfter(x.pending, { status: 503 })
    expect(p?.opId).toBe(x.opId)
    const y = moveOp(p, i, fresh)
    expect(y.opId).toBe(x.opId)
    const q = moveAfter(y.pending, { status: 200, result: 'applied' })
    expect(q).toBeNull()
    expect(moveOp(q, i, fresh).opId).not.toBe(x.opId)
  })
  it('busy の後も同じ操作ID、違う列へは新しい操作ID、conflict の後は新しい', () => {
    const x = moveOp(null, i, fresh)
    const p = moveAfter(x.pending, { status: 200, result: 'busy', reason: 'running' })
    expect(moveOp(p, i, fresh).opId).toBe(x.opId)
    expect(moveOp(p, { ...i, to: 'Blocked' }, fresh).opId).not.toBe(x.opId)
    const c = moveAfter(x.pending, { status: 200, result: 'conflict' })
    expect(moveOp(c, i, fresh).opId).not.toBe(x.opId)
  })
  it('close・reason が違えば違う中身', () => {
    const d: MoveIntent = { ...i, to: 'Done', close: 'cancelled', reason: 'moved' }
    const x = moveOp(null, d, fresh)
    const p = moveAfter(x.pending, { status: 503 })
    expect(moveOp(p, { ...d, reason: 'other' }, fresh).opId).not.toBe(x.opId)
    expect(moveOp(p, { ...d, close: 'completed', reason: undefined }, fresh).opId).not.toBe(x.opId)
  })
})

describe('段 2b-3a の家: 操作ID の決まり（全順序・深さ 4）', () => {
  // 期待のモデル: 「やりかけ」は直前に不明か busy だった移動とその操作ID。同じ中身なら前の操作ID、ほかは新しい。
  const A: MoveIntent = { ticket: 'BOXP-7001', lane: 'Ready', line: LINE, to: 'Backlog' }
  const B: MoveIntent = { ...A, to: 'Done', close: 'completed' }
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
  type Step = [MoveIntent, (typeof replies)[number]]
  const steps: Step[] = [A, B].flatMap((m) => replies.map((r) => [m, r] as Step))
  const seqs = (d: number): Step[][] => (d === 0 ? [[]] : seqs(d - 1).flatMap((s) => steps.map((x) => [...s, x])))
  it('毎手、モデルと同じ操作ID を選ぶ', () => {
    let count = 0
    for (const seq of seqs(4)) {
      let n = 0
      const fresh = () => `id${++n}`
      let pending: PendingMove | null = null
      let model: { m: MoveIntent; id: string } | null = null
      for (const [m, r] of seq) {
        const before = n
        const o = moveOp(pending, m, fresh)
        if (model && model.m === m) expect(o.opId).toBe(model.id)
        else {
          expect(n).toBe(before + 1)
          expect(o.opId).toBe(`id${n}`)
        }
        pending = moveAfter(o.pending, r)
        model = unknownOrBusy(r) ? { m, id: o.opId } : null
        expect(pending?.opId ?? null).toBe(model?.id ?? null)
      }
      count++
    }
    expect(count).toBe(12 ** 4)
  })
})

describe('段 2b-3a の家: やりかけの移動を端末に覚える', () => {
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
  const p: PendingMove = { ticket: 'BOXP-7001', lane: 'Ready', line: LINE, to: 'Backlog', opId: 'op-m000001' }
  it('1 票 1 鍵 kohako-home-move:{票} に書き、読み戻せ、消せる', () => {
    const kv = memKV()
    moveStore(kv).set(p)
    expect([...kv.m.keys()]).toEqual(['kohako-home-move:BOXP-7001'])
    expect(moveStore(kv).get('BOXP-7001')).toEqual(p)
    moveStore(kv).clear('BOXP-7001')
    expect(kv.m.size).toBe(0)
  })
  it('壊れた値は読まない', () => {
    const kv = memKV()
    for (const v of ['x', '{}', JSON.stringify({ ...p, opId: 'x' }), JSON.stringify({ ...p, ticket: 'BOXP-1' })]) {
      kv.m.set('kohako-home-move:BOXP-7001', v)
      expect(moveStore(kv).get('BOXP-7001')).toBeNull()
    }
  })
  it('保存できない時はメモリにだけ持つ', () => {
    const bad: KV = {
      length: 0,
      key: () => null,
      getItem: () => null,
      setItem: () => {
        throw new Error('quota')
      },
      removeItem: () => {},
    }
    const s = moveStore(bad)
    s.set(p)
    expect(s.get('BOXP-7001')).toEqual(p)
    const s2 = moveStore(null)
    s2.set(p)
    expect(s2.get('BOXP-7001')).toEqual(p)
    s2.clear('BOXP-7001')
    expect(s2.get('BOXP-7001')).toBeNull()
  })
})
