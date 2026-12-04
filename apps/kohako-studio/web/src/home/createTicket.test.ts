import { describe, expect, it } from 'vitest'
import {
  type CreateEvent,
  type CreateState,
  createAllowed,
  createBody,
  createCheck,
  createMessage,
  createOpen,
  createStep,
} from './createTicket'
import { type KV, noteStore, storeKey } from './noteStore'

// 仕様: vault Projects/kohako-home/kanban-board-spec.md「段 2b-2b の家の画面」。票番号・題名はすべて合成。

class Mem implements KV {
  m = new Map<string, string>()
  get length() {
    return this.m.size
  }
  key(i: number) {
    return Array.from(this.m.keys())[i] ?? null
  }
  getItem(k: string) {
    return this.m.get(k) ?? null
  }
  setItem(k: string, v: string) {
    this.m.set(k, v)
  }
  removeItem(k: string) {
    this.m.delete(k)
  }
}

const ok = { writable: true, stale: false, open: true, canStore: true }

describe('「＋」を出す条件', () => {
  it('Backlog・Ready・Blocked だけ', () => {
    for (const lane of ['Backlog', 'Ready', 'Blocked']) expect(createAllowed({ ...ok, lane })).toBe(true)
    for (const lane of ['Draft', 'In Progress', 'Waiting', 'Done', 'Archive', 'Task Board（決まり）'])
      expect(createAllowed({ ...ok, lane })).toBe(false)
  })
  it('閲覧のみ・盤が古い・畳んだ列・保存できない端末では出さない', () => {
    expect(createAllowed({ ...ok, lane: 'Ready', writable: false })).toBe(false)
    expect(createAllowed({ ...ok, lane: 'Ready', stale: true })).toBe(false)
    expect(createAllowed({ ...ok, lane: 'Ready', open: false })).toBe(false)
    expect(createAllowed({ ...ok, lane: 'Ready', canStore: false })).toBe(false)
  })
})

describe('確かめと送る本文', () => {
  it('前後の空白を除いて送る', () => {
    expect(createCheck('  合成  ')).toEqual({ kind: 'send', to: '合成' })
  })
  it('空・:: を含む・121 文字は送らない', () => {
    expect(createCheck('   ')).toEqual({ kind: 'error', text: '題名を入力してください' })
    expect(createCheck('a::b')).toEqual({ kind: 'error', text: '題名に使えない文字があります' })
    expect(createCheck('あ'.repeat(121))).toEqual({ kind: 'error', text: '題名は 120 文字までです' })
    expect(createCheck('あ'.repeat(120))).toEqual({ kind: 'send', to: 'あ'.repeat(120) })
  })
  it('送る本文は op・op_id・lane・title・priority だけ', () => {
    expect(createBody('Ready', '合成の新しい票', 'high', 'op-c000001')).toEqual({
      op: 'create',
      op_id: 'op-c000001',
      lane: 'Ready',
      title: '合成の新しい票',
      priority: 'high',
    })
  })
})

describe('結果の帯', () => {
  it('applied は {票} を {列} に追加しました', () => {
    expect(createMessage('Ready', { status: 200, result: 'applied', ticket: 'BOXP-7006' })).toEqual({
      text: 'BOXP-7006 を Ready に追加しました',
      alert: false,
      outcome: 'applied',
    })
    expect(createMessage('Backlog', { status: 200, result: 'applied' }).text).toBe('Backlog にカードを追加しました')
  })
  it('確かな返事', () => {
    expect(createMessage('Ready', { status: 200, result: 'conflict', reason: 'id_taken' })).toEqual({
      text: '盤は先に更新されていました。最新の盤を表示しています',
      alert: true,
      outcome: 'definite',
    })
    expect(createMessage('Ready', { status: 200, result: 'held', reason: 'conflict_copy' }).text).toBe(
      '盤に競合の写しがあります。Obsidian でどちらを残すか決めるまで、書き込みを止めています。',
    )
    expect(createMessage('Ready', { status: 200, result: 'held', reason: 'revision' }).text).toBe(
      '保留中のため追加していません',
    )
    expect(createMessage('Ready', { status: 400 })).toEqual({
      text: 'カードを追加できませんでした',
      alert: true,
      outcome: 'definite',
    })
  })
  it('返事が無い・503・500 は分からない', () => {
    for (const status of [0, 500, 502, 503])
      expect(createMessage('Ready', { status })).toEqual({
        text: '追加できたか確かめられませんでした。「追加」で同じ内容を送り直してください',
        alert: true,
        outcome: 'unknown',
      })
    // 200 でも result の無い応答は分からない扱い
    expect(createMessage('Ready', { status: 200 }).outcome).toBe('unknown')
  })
})

describe('操作ID の決まり（例）', () => {
  let n = 0
  const fresh = () => `op-new${String(++n).padStart(4, '0')}`
  it('503 の後は欄を変えられず、追加は同じ操作ID・同じ題名', () => {
    let s: CreateState | null = createOpen('op-first01')
    s = createStep(s, { kind: 'input', text: '合成' }, fresh)
    s = createStep(s, { kind: 'send' }, fresh)
    s = createStep(s, { kind: 'reply', outcome: 'unknown' }, fresh)
    expect(s).toMatchObject({ text: '合成', opId: 'op-first01', locked: true, sending: false })
    s = createStep(s, { kind: 'input', text: '別' }, fresh)
    expect(s?.text).toBe('合成')
    s = createStep(s, { kind: 'send' }, fresh)
    expect(s).toMatchObject({ text: '合成', opId: 'op-first01', sending: true })
  })
  it('400 の後は欄を直せて新しい操作ID', () => {
    let s: CreateState | null = createOpen('op-first01')
    s = createStep(s, { kind: 'input', text: '合成' }, fresh)
    s = createStep(s, { kind: 'send' }, fresh)
    s = createStep(s, { kind: 'reply', outcome: 'definite' }, fresh)
    expect(s?.locked).toBe(false)
    expect(s?.opId).not.toBe('op-first01')
    s = createStep(s, { kind: 'input', text: '合成2' }, fresh)
    expect(s?.text).toBe('合成2')
  })
  it('applied で閉じる。やめるで閉じる', () => {
    let s: CreateState | null = createStep(createOpen('op-first01'), { kind: 'input', text: '合成' }, fresh)
    s = createStep(createStep(s, { kind: 'send' }, fresh), { kind: 'reply', outcome: 'applied' }, fresh)
    expect(s).toBeNull()
    expect(createStep(createOpen('op-first01'), { kind: 'cancel' }, fresh)).toBeNull()
  })
  it('送っている間は欄を変えられない', () => {
    let s: CreateState | null = createStep(createOpen('op-first01'), { kind: 'input', text: '合成' }, fresh)
    s = createStep(s, { kind: 'send' }, fresh)
    expect(createStep(s, { kind: 'input', text: '別' }, fresh)?.text).toBe('合成')
  })
  it('再読み込みの後、操作ID 付きの記録を入れると固定', () => {
    expect(createOpen('op-new9999', { text: '合成', opId: 'op-first01' })).toEqual({
      text: '合成',
      opId: 'op-first01',
      locked: true,
      sending: false,
    })
    expect(createOpen('op-new9999', { text: '合成' })).toEqual({
      text: '合成',
      opId: 'op-new9999',
      locked: false,
      sending: false,
    })
  })
})

describe('操作ID の決まり（全順序、深さ 6）', () => {
  const EVENTS: CreateEvent[] = [
    { kind: 'input', text: 'A' },
    { kind: 'input', text: 'B' },
    { kind: 'send' },
    { kind: 'reply', outcome: 'applied' },
    { kind: 'reply', outcome: 'definite' },
    { kind: 'reply', outcome: 'unknown' },
    { kind: 'cancel' },
  ]
  it('結果が分からないまま、違う操作ID・違う題名で送らない。同じ操作ID を違う題名で送らない', {
    timeout: 60000,
  }, () => {
    let count = 0
    const walk = (
      s: CreateState | null,
      depth: number,
      sent: Map<string, string>,
      unknown: string | null,
      n: number,
    ) => {
      count++
      if (depth === 0) return
      for (const e of EVENTS) {
        let k = n
        const fresh = () => `op-gen${String(++k).padStart(4, '0')}`
        // 開いていない時は開いてから
        const before = s ?? createOpen(fresh())
        // 返事は送っている時だけ来る
        if (e.kind === 'reply' && !before.sending) continue
        if (e.kind === 'send' && (before.sending || !before.text.trim())) continue
        const after = createStep(before, e, fresh)
        let un = unknown
        const nextSent = new Map(sent)
        if (e.kind === 'send' && after) {
          const t = after.text.trim()
          const prev = sent.get(after.opId)
          expect(prev === undefined || prev === t).toBe(true)
          if (un !== null) {
            expect(after.opId).toBe(un)
            expect(t).toBe(sent.get(un))
          }
          nextSent.set(after.opId, t)
        }
        if (e.kind === 'reply') un = e.outcome === 'unknown' ? before.opId : null
        if (e.kind === 'cancel' || after === null) un = e.kind === 'cancel' ? un : null
        // やめた後に開き直すと新しい欄（不明のまま閉じたら、それ以上同じ列から送らないことは本人の選択）
        walk(after, depth - 1, nextSent, after === null ? null : un, k)
      }
    }
    walk(null, 6, new Map(), null, 0)
    expect(count).toBeGreaterThan(1000)
  })
})

describe('端末への保存（kohako-home-create:{列}:{ページID}）', () => {
  it('列を鍵に書けて、別のページから読める', () => {
    const kv = new Mem()
    expect(noteStore(kv, 'p1', () => 1, 'create').save('Ready', '合成', 'op-first01')).toBe(true)
    expect(kv.getItem(storeKey('create', 'Ready', 'p1'))).not.toBeNull()
    expect(noteStore(kv, 'p2', () => 2, 'create').others('Ready')).toMatchObject([
      { ticket: 'Ready', text: '合成', opId: 'op-first01' },
    ])
  })
  it('列でない鍵の記録は並べない', () => {
    const kv = new Mem()
    kv.setItem(storeKey('create', 'Draft', 'p1'), JSON.stringify({ ticket: 'Draft', text: 'x', at: 1, v: 1 }))
    kv.setItem(storeKey('create', 'BOXP-7001', 'p1'), JSON.stringify({ ticket: 'BOXP-7001', text: 'x', at: 1, v: 1 }))
    const p = noteStore(kv, 'p2', () => 2, 'create')
    expect(p.others('Draft')).toEqual([])
    expect(p.others('BOXP-7001')).toEqual([])
  })
  it('メモの鍵には列を入れない（票番号だけ）', () => {
    const kv = new Mem()
    kv.setItem(storeKey('note', 'Ready', 'p1'), JSON.stringify({ ticket: 'Ready', text: 'x', at: 1, v: 1 }))
    expect(noteStore(kv, 'p2').others('Ready')).toEqual([])
  })
})
