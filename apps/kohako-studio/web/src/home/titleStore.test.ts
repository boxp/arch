import { describe, expect, it } from 'vitest'
import { leaveNeedsConfirm } from './board'
import { type KV, noteKey, noteStore, storeKey } from './noteStore'
import { titleAdoptAllowed, titleDraftApply } from './ticketEdit'

// 仕様: vault Projects/kohako-home/kanban-board-spec.md「段 2b-1 の家の画面」の題名の「端末への保存」。票番号はすべて合成。

class Mem implements KV {
  m = new Map<string, string>()
  failSet = false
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
    if (this.failSet) throw new Error('QuotaExceededError')
    this.m.set(k, v)
  }
  removeItem(k: string) {
    this.m.delete(k)
  }
}
const A = 'BOXP-7001'
const B = 'BOXP-7002'

describe('題名の下書きの端末への保存', () => {
  it('鍵は kohako-home-title:{票}:{ページID}、済みの印は kohako-home-title-done:', () => {
    expect(storeKey('title', A, 'p1')).toBe('kohako-home-title:BOXP-7001:p1')
    expect(storeKey('title-done', A, 'p1')).toBe('kohako-home-title-done:BOXP-7001:p1')
    expect(storeKey('note', A, 'p1')).toBe(noteKey(A, 'p1'))
  })
  it('題名の保存はメモの鍵と混ざらない', () => {
    const kv = new Mem()
    const note = noteStore(kv, 'p1'),
      title = noteStore(kv, 'p1', Date.now, 'title')
    note.save(A, 'メモ')
    title.save(A, '題名')
    expect(
      noteStore(kv, 'p2')
        .others(A)
        .map((r) => r.text),
    ).toEqual(['メモ'])
    expect(
      noteStore(kv, 'p2', Date.now, 'title')
        .others(A)
        .map((r) => r.text),
    ).toEqual(['題名'])
  })
  it('例: 「A 改」→ 保存 → conflict → 再読み込み → 未保存の題名に「A 改」→ 欄に入れる（置き換え）', () => {
    const kv = new Mem()
    const p = noteStore(kv, 'P', () => 1, 'title')
    let m = new Map<string, string>()
    m = titleDraftApply(m, { kind: 'input', id: A, text: 'A 改' }, p.save)
    m = titleDraftApply(m, { kind: 'result', id: A, to: 'A 改', applied: false }, p.save)
    expect(m.get(A)).toBe('A 改')
    // 再読み込み: 新しいページ、画面の一覧は空
    const q = noteStore(kv, 'Q', () => 2, 'title')
    const left = q.others(A)
    expect(left.map((r) => r.text)).toEqual(['A 改'])
    const res = q.adopt(A, left[0] as (typeof left)[number], '')
    expect(res).toMatchObject({ ok: true, text: 'A 改' })
    expect(JSON.parse(kv.getItem(storeKey('title', A, 'Q')) ?? '').text).toBe('A 改')
    expect(q.others(A)).toEqual([])
  })
  it('例: 「A 改」→ applied（to=「A 改」）→ 自分の鍵は消え、再読み込みしても並ばない', () => {
    const kv = new Mem()
    const p = noteStore(kv, 'P', Date.now, 'title')
    let m = new Map<string, string>()
    m = titleDraftApply(m, { kind: 'input', id: A, text: 'A 改' }, p.save)
    m = titleDraftApply(m, { kind: 'result', id: A, to: 'A 改', applied: true }, p.save)
    expect(m.has(A)).toBe(false)
    expect(kv.length).toBe(0)
    expect(noteStore(kv, 'Q', Date.now, 'title').others(A)).toEqual([])
  })
  it('やめる・今と同じ → その票の鍵だけ消す。ほかの票の鍵は変えない', () => {
    const kv = new Mem()
    const p = noteStore(kv, 'P', Date.now, 'title')
    let m = new Map<string, string>()
    m = titleDraftApply(m, { kind: 'input', id: A, text: 'A 改' }, p.save)
    m = titleDraftApply(m, { kind: 'input', id: B, text: 'B 改' }, p.save)
    const bBefore = kv.getItem(storeKey('title', B, 'P'))
    m = titleDraftApply(m, { kind: 'cancel', id: A }, p.save)
    expect(kv.getItem(storeKey('title', A, 'P'))).toBeNull()
    expect(kv.getItem(storeKey('title', B, 'P'))).toBe(bBefore)
    m = titleDraftApply(m, { kind: 'same', id: B }, p.save)
    expect(kv.length).toBe(0)
  })
  it('例: localStorage が例外 → 保存できない。題名の下書きがあれば離れる前に確認', () => {
    const kv = new Mem()
    kv.failSet = true
    const p = noteStore(kv, 'P', Date.now, 'title')
    const m = titleDraftApply(new Map(), { kind: 'input', id: A, text: 'A 改' }, p.save)
    expect(p.ok()).toBe(false)
    expect(leaveNeedsConfirm(m, false, p.ok())).toBe(true)
    expect(leaveNeedsConfirm(m, false, true)).toBe(false)
  })
  it('不変条件: 2 ページ × 操作の全順序（深さ 4）で、生きているページの下書きはそのページの鍵にそのままあり、ほかのページの鍵は変えない', () => {
    const evs = ['inA', 'inB', 'cancelA', 'okA', 'ngA', 'reload'] as const
    type Op = { page: 0 | 1; ev: (typeof evs)[number] }
    const all: Op[] = []
    for (const page of [0, 1] as const) for (const ev of evs) all.push({ page, ev })
    const walk = (seq: Op[]) => {
      const kv = new Mem()
      let n = 0
      const mk = () => {
        const id = `pg${n++}`
        return { id, s: noteStore(kv, id, () => n, 'title'), m: new Map<string, string>() }
      }
      const pages = [mk(), mk()]
      for (const { page, ev } of seq) {
        if (ev === 'reload') {
          pages[page] = mk()
          continue
        }
        const pg = pages[page] as ReturnType<typeof mk>
        const other = pages[1 - page] as ReturnType<typeof mk>
        const mine = (k: string) => k.endsWith(`:${pg.id}`)
        const before = new Map(Array.from(kv.m).filter(([k]) => !mine(k)))
        const e =
          ev === 'inA'
            ? ({ kind: 'input', id: A, text: `A${n++}` } as const)
            : ev === 'inB'
              ? ({ kind: 'input', id: B, text: `B${n++}` } as const)
              : ev === 'cancelA'
                ? ({ kind: 'cancel', id: A } as const)
                : ({ kind: 'result', id: A, to: pg.m.get(A)?.trim() ?? '', applied: ev === 'okA' } as const)
        pg.m = titleDraftApply(pg.m, e, pg.s.save)
        expect(new Map(Array.from(kv.m).filter(([k]) => !mine(k))), JSON.stringify(seq)).toEqual(before)
        for (const p of [pg, other])
          for (const id of [A, B]) {
            const stored = kv.getItem(storeKey('title', id, p.id))
            expect(stored ? JSON.parse(stored).text : undefined, JSON.stringify(seq)).toBe(p.m.get(id) || undefined)
          }
      }
    }
    const rec = (seq: Op[], d: number) => {
      walk(seq)
      if (d === 0) return
      for (const o of all) rec([...seq, o], d - 1)
    }
    rec([], 4)
  })
})

describe('欄に入れる（題名）: 自分の書きかけを上書きしない', () => {
  it('書きかけが無い・空白だけ・同じ文 → 入れる。違う書きかけ・その票の送信中 → 入れない', () => {
    expect(titleAdoptAllowed(undefined, 'A 改', false)).toBe(true)
    expect(titleAdoptAllowed('  ', 'A 改', false)).toBe(true)
    expect(titleAdoptAllowed('A 改', 'A 改', false)).toBe(true)
    expect(titleAdoptAllowed('A 別', 'A 改', false)).toBe(false)
    expect(titleAdoptAllowed(undefined, 'A 改', true)).toBe(false)
  })
})
