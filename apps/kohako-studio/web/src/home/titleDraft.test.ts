import { describe, expect, it } from 'vitest'
import { type TitleDraftEvent, titleDraftStep } from './ticketEdit'

// 期待値は vault Projects/kohako-home/kanban-board-spec.md の「段 2b-1 の家の画面」の
// 「題名の書きかけは票ごとに覚える」と、その例の表から作る（実装からは写さない）。
const A = 'BOXP-7001'
const B = 'BOXP-7002'
const run = (evs: TitleDraftEvent[]) => evs.reduce((m, e) => titleDraftStep(m, e), new Map<string, string>())

describe('段 2b-1: 題名の下書きは票ごと（例の表）', () => {
  it('A の送信中に B へ入力し、A が conflict → A の文も B の文も残る', () => {
    const m = run([
      { kind: 'input', id: A, text: 'A 改' },
      { kind: 'input', id: B, text: 'B 改' },
      { kind: 'result', id: A, to: 'A 改', applied: false },
    ])
    expect(m.get(A)).toBe('A 改')
    expect(m.get(B)).toBe('B 改')
  })
  it('A を保存して閉じた後に conflict → A の文は残る（閉じても消えない）', () => {
    const m = run([
      { kind: 'input', id: A, text: 'A 改' },
      { kind: 'result', id: A, to: 'A 改', applied: false },
    ])
    expect(m.get(A)).toBe('A 改')
    expect(m.has(B)).toBe(false)
  })
  it('A が applied（送った文のまま）→ A は消え、B は残る', () => {
    const m = run([
      { kind: 'input', id: A, text: 'A 改' },
      { kind: 'input', id: B, text: 'B の文' },
      { kind: 'result', id: A, to: 'A 改', applied: true },
    ])
    expect(m.has(A)).toBe(false)
    expect(m.get(B)).toBe('B の文')
  })
  it('送った後に書き足していれば applied でも残る', () => {
    const m = run([
      { kind: 'input', id: A, text: 'A 改' },
      { kind: 'input', id: A, text: 'A 改 2' },
      { kind: 'result', id: A, to: 'A 改', applied: true },
    ])
    expect(m.get(A)).toBe('A 改 2')
  })
  it('前後の空白を除いて送った文と同じなら applied で消える', () => {
    expect(
      run([
        { kind: 'input', id: A, text: '  A 改 ' },
        { kind: 'result', id: A, to: 'A 改', applied: true },
      ]).has(A),
    ).toBe(false)
  })
  it('やめる・今と同じ → 消える', () => {
    expect(
      run([
        { kind: 'input', id: A, text: 'A 改' },
        { kind: 'cancel', id: A },
      ]).has(A),
    ).toBe(false)
    expect(
      run([
        { kind: 'input', id: A, text: 'A 改' },
        { kind: 'same', id: A },
      ]).has(A),
    ).toBe(false)
  })
  it('元の一覧は変えない', () => {
    const before = new Map([[A, 'x']])
    titleDraftStep(before, { kind: 'cancel', id: A })
    expect(before.get(A)).toBe('x')
  })
})

describe('段 2b-1: 題名の下書きの不変条件（2 票 × 操作の全順序、深さ 5）', () => {
  const evs: TitleDraftEvent[] = []
  for (const id of [A, B]) {
    for (const text of ['t1', ' t1 ', 't2']) evs.push({ kind: 'input', id, text })
    evs.push({ kind: 'cancel', id }, { kind: 'same', id })
    for (const applied of [true, false]) evs.push({ kind: 'result', id, to: 't1', applied })
  }
  const may = (d: string | undefined, e: TitleDraftEvent) =>
    e.kind === 'cancel' || e.kind === 'same' || (e.kind === 'result' && e.applied && d?.trim() === e.to)

  it('ほかの票の操作では変わらず、許された 3 つの場合のほかでは消えず、入力はその文になる', () => {
    let count = 0
    const walk = (m: Map<string, string>, depth: number) => {
      if (depth === 0) return
      for (const e of evs) {
        const next = titleDraftStep(m, e)
        count++
        for (const id of [A, B]) {
          if (id !== e.id) expect(next.get(id)).toBe(m.get(id))
        }
        const was = m.get(e.id)
        const now = next.get(e.id)
        if (e.kind === 'input') expect(now).toBe(e.text)
        else if (may(was, e)) expect(now).toBeUndefined()
        else expect(now).toBe(was)
        walk(next, depth - 1)
      }
    }
    walk(new Map(), 5)
    expect(count).toBeGreaterThan(14 ** 4)
  }, 60000)
})
