import { describe, expect, it } from 'vitest'
import { type KV, noteStore, storeKey } from './noteStore'
import {
  canStoreDrafts,
  SECTION_STORE_KIND,
  sectionBody,
  sectionCheck,
  sectionEditable,
  sectionInput,
  sectionMessage,
} from './sectionEdit'
import { titleDraftApply } from './ticketEdit'

// 期待値は vault Projects/kohako-home/kanban-board-spec.md の「段 2b-2a の家の画面」の例から作る。票番号・文はすべて合成。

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
const LINE = '- [ ] [[Tickets/BOXP-7001|BOXP-7001: 合成の票]] #ticket status::ready priority::medium rev::r1'
const T = { lane: 'Ready', line: LINE, title: '合成の票', priority: 'medium' }

describe('段 2b-2a 家: 編集を出す節', () => {
  it('Summary・Acceptance Criteria・Context だけ', () => {
    for (const s of ['Summary', 'Acceptance Criteria', 'Context']) expect(sectionEditable(s), s).toBe(true)
    for (const s of ['Plan', 'Notes', 'Conditions', 'summary', 'Context ']) expect(sectionEditable(s), s).toBe(false)
  })
})

describe('段 2b-2a 家: 保存の確かめ', () => {
  it('前後の空白を除いて送る（複数行・空も送る）', () => {
    expect(sectionCheck('合成の要約\n\n- 箇条', '合成', 'Summary')).toEqual({
      kind: 'send',
      to: '合成の要約\n\n- 箇条',
    })
    expect(sectionCheck('  背景の文  ', '', 'Context')).toEqual({ kind: 'send', to: '背景の文' })
    expect(sectionCheck('', '合成', 'Summary')).toEqual({ kind: 'send', to: '' })
    expect(sectionCheck(' \n ', '合成', 'Summary')).toEqual({ kind: 'send', to: '' })
  })
  it('今と同じなら送らない', () => {
    expect(sectionCheck('  合成 \n', '合成', 'Summary')).toEqual({ kind: 'same' })
    expect(sectionCheck('', '', 'Context')).toEqual({ kind: 'same' })
  })
  it('h1・h2 の見出しの行は送らない', () => {
    const text = '見出し（# と ##）は使えません。### 以下を使ってください'
    for (const s of ['## 新しい節', 'a\n# 偽', 'a\n   ## 字下げ', 'a\n#\nb', 'a\n##', '    ## x'])
      expect(sectionCheck(s, '合成', 'Summary'), s).toEqual({ kind: 'error', text })
  })
  it('### 以下・#タグ・4 個字下げ（2 行目以降）は送る', () => {
    for (const s of ['### 小見出し', '#タグ', 'a\n    ## 字下げ（4 個）'])
      expect(sectionCheck(s, '合成', 'Summary').kind, s).toBe('send')
  })
  it('8000 文字まで', () => {
    expect(sectionCheck('あ'.repeat(8000), '', 'Context').kind).toBe('send')
    expect(sectionCheck('あ'.repeat(8001), '', 'Context')).toEqual({
      kind: 'error',
      text: 'Contextは 8000 文字までです',
    })
  })
  it('制御文字・kohako-home op: は使えない（改行・タブはよい）', () => {
    const err = { kind: 'error', text: 'Acceptance Criteriaに使えない文字があります' }
    expect(sectionCheck('a\u0007b', '', 'Acceptance Criteria')).toEqual(err)
    expect(sectionCheck('a\rb', '', 'Acceptance Criteria')).toEqual(err)
    expect(sectionCheck('kohako-home op:x', '', 'Acceptance Criteria')).toEqual(err)
    expect(sectionCheck('a\tb\nc', '', 'Acceptance Criteria').kind).toBe('send')
  })
})

describe('段 2b-2a 家: 送る本文', () => {
  it('section の依頼', () => {
    expect(sectionBody('BOXP-7001', T, 'Summary', '合成', '合成の要約\n\n- 箇条', 'op12345678')).toEqual({
      op: 'section',
      op_id: 'op12345678',
      ticket: 'BOXP-7001',
      lane: 'Ready',
      line: LINE,
      section: 'Summary',
      from: '合成',
      to: '合成の要約\n\n- 箇条',
    })
  })
})

describe('段 2b-2a 家: 結果の帯', () => {
  it('節の名前で出す', () => {
    expect(sectionMessage('BOXP-7001', 'Summary', { status: 200, result: 'applied' })).toEqual({
      text: 'Summaryを変更しました',
      alert: false,
      applied: true,
    })
    expect(sectionMessage('BOXP-7001', 'Context', { status: 400 }).text).toBe('Contextを変更できませんでした')
    expect(sectionMessage('BOXP-7001', 'Context', { status: 200, result: 'conflict', reason: 'changed' }).text).toBe(
      'BOXP-7001 は先に更新されていました。最新の盤を表示しています',
    )
    expect(
      sectionMessage('BOXP-7001', 'Context', { status: 200, result: 'conflict', reason: 'section_not_found' }).text,
    ).toBe('BOXP-7001 は先に更新されていました。最新の盤を表示しています')
    expect(sectionMessage('BOXP-7001', 'Context', { status: 503 }).text).toBe(
      '通信が切れているため、今は変更できません',
    )
  })
})

describe('段 2b-2a 家: 端末への保存', () => {
  it('保存できる端末か（試しの書き込み・消去が通る時だけ、跡を残さない）', () => {
    const kv = new Mem()
    expect(canStoreDrafts(kv)).toBe(true)
    expect(kv.m.size).toBe(0)
    kv.failSet = true
    expect(canStoreDrafts(kv)).toBe(false)
    expect(canStoreDrafts(null)).toBe(false)
  })
  it('節ごとに鍵を分ける', () => {
    expect(storeKey(SECTION_STORE_KIND.Summary, 'BOXP-7001', 'p1')).toBe('kohako-home-sec-summary:BOXP-7001:p1')
    expect(storeKey(SECTION_STORE_KIND['Acceptance Criteria'], 'BOXP-7001', 'p1')).toBe(
      'kohako-home-sec-ac:BOXP-7001:p1',
    )
    expect(storeKey(SECTION_STORE_KIND.Context, 'BOXP-7001', 'p1')).toBe('kohako-home-sec-context:BOXP-7001:p1')
  })
  it('8000 文字まで保存して、再読み込み後のページに残りとして並ぶ。節どうし・題名とは混ざらない', () => {
    const kv = new Mem()
    const p1 = noteStore(kv, 'p1', () => 1, SECTION_STORE_KIND.Summary)
    const long = 'あ'.repeat(8000)
    expect(p1.save('BOXP-7001', long)).toBe(true)
    const p2 = noteStore(kv, 'p2', () => 2, SECTION_STORE_KIND.Summary)
    expect(p2.others('BOXP-7001').map((r) => r.text)).toEqual([long])
    expect(noteStore(kv, 'p2', () => 2, SECTION_STORE_KIND.Context).others('BOXP-7001')).toEqual([])
    expect(noteStore(kv, 'p2', () => 2, 'title').others('BOXP-7001')).toEqual([])
    expect(noteStore(kv, 'p2', () => 2, 'note').others('BOXP-7001')).toEqual([])
  })
  it('メモ・題名の上限は 4000 文字のまま', () => {
    const kv = new Mem()
    noteStore(kv, 'p1', () => 1, 'title').save('BOXP-7001', 'あ'.repeat(4001))
    expect(noteStore(kv, 'p2', () => 2, 'title').others('BOXP-7001')).toEqual([])
  })
  it('書きかけは題名と同じ規則: applied で送った文のままなら自分の鍵を消す', () => {
    const kv = new Mem()
    const st = noteStore(kv, 'p1', () => 1, SECTION_STORE_KIND.Context)
    const save = (id: string, text: string) => st.save(id, text)
    let d = titleDraftApply(new Map(), { kind: 'input', id: 'BOXP-7001', text: '  背景の文 ' }, save)
    expect(kv.m.has('kohako-home-sec-context:BOXP-7001:p1')).toBe(true)
    d = titleDraftApply(d, { kind: 'result', id: 'BOXP-7001', to: '背景の文', applied: true }, save)
    expect(d.size).toBe(0)
    expect(kv.m.has('kohako-home-sec-context:BOXP-7001:p1')).toBe(false)
  })
})

// 容量の限られた端末（実ブラウザーの localStorage と同じく、残りに入らない書き込みだけが失敗する）。
class Quota extends Mem {
  constructor(public cap: number) {
    super()
  }
  used(except?: string) {
    let n = 0
    for (const [k, v] of this.m) if (k !== except) n += k.length + v.length
    return n
  }
  override setItem(k: string, v: string) {
    if (this.used(k) + k.length + v.length > this.cap) throw new Error('QuotaExceededError')
    super.setItem(k, v)
  }
}

describe('段 2b-2a 家: 入力欄には端末に保存できた文しか置かない', () => {
  const big = 'あ'.repeat(4500)
  const setup = (cap: number) => {
    const kv = new Quota(cap)
    const st = noteStore(kv, 'P1', () => 1, SECTION_STORE_KIND.Summary)
    return { kv, st, save: (id: string, t: string) => st.save(id, t) }
  }
  const recordOf = (kv: KV, id: string) =>
    noteStore(kv, 'P2', () => 2, SECTION_STORE_KIND.Summary)
      .others(id)
      .map((r) => r.text)
  it('書きかけ 合成A の後、残りの容量に入らない 4500 文字を貼ると欄は 合成A に戻り、記録も 合成A', () => {
    const { kv, st, save } = setup(1000)
    const a = sectionInput(new Map(), 'BOXP-7001', '合成A', '合成', save)
    expect(a).toMatchObject({ field: '合成A', error: null })
    const b = sectionInput(a.drafts, 'BOXP-7001', big, '合成', save)
    expect(b.field).toBe('合成A')
    expect(b.error).toBe('store')
    expect(b.drafts.get('BOXP-7001')).toBe('合成A')
    expect(recordOf(kv, 'BOXP-7001')).toEqual(['合成A'])
    expect(st.ok()).toBe(false)
  })
  it('書きかけが無い時に保存できない入力は、欄を今の本文に戻し記録は無い', () => {
    const { kv, save } = setup(100)
    const r = sectionInput(new Map(), 'BOXP-7001', big, '合成', save)
    expect(r.field).toBe('合成')
    expect(r.error).toBe('store')
    expect(r.drafts.has('BOXP-7001')).toBe(false)
    expect(recordOf(kv, 'BOXP-7001')).toEqual([])
  })
  it('8001 文字になる入力は保存せず直前の文に戻す（8000 文字の注意）', () => {
    const { kv, save } = setup(1_000_000)
    const a = sectionInput(new Map(), 'BOXP-7001', '合成A', '合成', save)
    const b = sectionInput(a.drafts, 'BOXP-7001', 'x'.repeat(8001), '合成', save)
    expect(b).toMatchObject({ field: '合成A', error: 'max' })
    expect(recordOf(kv, 'BOXP-7001')).toEqual(['合成A'])
    expect(sectionInput(a.drafts, 'BOXP-7001', 'x'.repeat(8000), '合成', save).error).toBe(null)
  })
  it('保存できない注意の後、短い文で保存できれば注意は消える（ok に戻る）', () => {
    const { st, save } = setup(1000)
    const a = sectionInput(new Map(), 'BOXP-7001', big, '合成', save)
    expect(st.ok()).toBe(false)
    const b = sectionInput(a.drafts, 'BOXP-7001', '短い', '合成', save)
    expect(b).toMatchObject({ field: '短い', error: null })
    expect(st.ok()).toBe(true)
  })
  it('全順序（入力 5 種 × 深さ 5）: 欄の書きかけはいつも端末の記録と同じ', () => {
    const inputs = ['合成A', '合成AB', big, 'x'.repeat(8001), '']
    const walk = (depth: number, seq: string[]) => {
      if (depth === 0) {
        const { kv, save } = setup(6000)
        let drafts = new Map<string, string>()
        for (const t of seq) {
          const r = sectionInput(drafts, 'BOXP-7001', t, '合成', save)
          drafts = r.drafts
          const d = drafts.get('BOXP-7001')
          const rec = recordOf(kv, 'BOXP-7001')
          if (d) {
            expect(r.field).toBe(d)
            expect(rec).toEqual([d])
          } else {
            expect(rec).toEqual([])
            expect(r.field).toBe(d === '' ? '' : '合成')
          }
        }
        return
      }
      for (const t of inputs) walk(depth - 1, [...seq, t])
    }
    walk(5, [])
  }, 60_000)
})
