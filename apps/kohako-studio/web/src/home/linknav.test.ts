import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { backLabel, type HistoryLike, LinkNav, ticketPlace } from './linknav'
import type { BoardColumn } from './board'
// BOXP-1017 段 1: kanban-board-spec「リンクから票を開く」の表と例から。

/** ブラウザーの履歴の代わり（pushState は先を捨てて積む、go は移って popstate を呼ぶ）。 */
class FakeHistory implements HistoryLike {
  entries: { state: unknown; url: string }[]
  index = 0
  onPop: () => void = () => {}
  constructor(url: string) {
    this.entries = [{ state: null, url }]
  }
  get state() {
    return this.entries[this.index].state
  }
  get url() {
    return this.entries[this.index].url
  }
  pushState(state: unknown, _t: string, url: string) {
    this.entries = this.entries.slice(0, this.index + 1)
    this.entries.push({ state, url })
    this.index++
  }
  replaceState(state: unknown, _t: string, url?: string) {
    this.entries[this.index] = { state, url: url ?? this.url }
  }
  go(n: number) {
    this.index = Math.max(0, Math.min(this.entries.length - 1, this.index + n))
    this.onPop()
  }
  back() {
    this.go(-1)
  }
}

describe('戻るの文字', () => {
  it('来た所の名前', () => {
    expect(backLabel({ kind: 'inbox' })).toBe('受信箱へ戻る')
    expect(backLabel({ kind: 'history' })).toBe('履歴へ戻る')
    expect(backLabel({ kind: 'room' })).toBe('部屋へ戻る')
    expect(backLabel({ kind: 'ticket', id: 'BOXP-1031' })).toBe('BOXP-1031 へ戻る')
    // BOXP-1017 段 2: プレビューの中のリンクから来た時
    expect(backLabel({ kind: 'note' })).toBe('前のノートへ戻る')
  })
})

describe('戻り方（受信箱の通知から順に押した例）', () => {
  it('0 → 1 → 2 → 戻る → ‹ で受信箱、開く前の様子が戻る', () => {
    const h = new FakeHistory('/home'),
      nav = new LinkNav(h)
    // 0: 受信箱を開いて返信を書きかけ。直接開いた所なので ‹ は無い
    expect(nav.depth()).toBe(0)
    expect(nav.backText()).toBeUndefined()
    // 1: 通知の中の BOXP-1031
    nav.follow('#board/BOXP-1031', { kind: 'inbox' }, { drawer: 'inbox', scroll: 120 })
    expect(h.url).toBe('#board/BOXP-1031')
    expect(nav.depth()).toBe(1)
    expect(nav.backText()).toBe('受信箱へ戻る')
    // 2: 票の欄の本文の BOXP-1032
    nav.follow('#board/BOXP-1032', { kind: 'ticket', id: 'BOXP-1031' }, { drawer: null, scroll: 0, pane: 300 })
    expect(h.url).toBe('#board/BOXP-1032')
    expect(nav.depth()).toBe(2)
    expect(nav.backText()).toBe('BOXP-1031 へ戻る')
    // 3: ブラウザーの戻る → 1 の画面（票の欄の送り位置も戻る）
    h.back()
    expect(h.url).toBe('#board/BOXP-1031')
    expect(nav.backText()).toBe('受信箱へ戻る')
    expect(nav.snapshot()).toEqual({ drawer: null, scroll: 0, pane: 300 })
    // 4: ‹ 受信箱へ戻る → 0（受信箱と送り位置）
    nav.back()
    expect(h.url).toBe('/home')
    expect(nav.depth()).toBe(0)
    expect(nav.backText()).toBeUndefined()
    expect(nav.snapshot()).toEqual({ drawer: 'inbox', scroll: 120 })
  })
  it('× は積んだ分を全部戻り、リンクを押す前の画面へ', () => {
    const h = new FakeHistory('/home'),
      nav = new LinkNav(h)
    nav.follow('#board/BOXP-1031', { kind: 'inbox' }, { drawer: 'inbox', scroll: 5 })
    nav.follow('#board/BOXP-1032', { kind: 'ticket', id: 'BOXP-1031' }, { drawer: null, scroll: 0 })
    expect(nav.closeAll()).toBe(true)
    expect(h.url).toBe('/home')
    expect(nav.depth()).toBe(0)
    expect(nav.snapshot()).toEqual({ drawer: 'inbox', scroll: 5 })
  })
  it('部屋から開いて × → 部屋（引き出しは開き直さない）', () => {
    const h = new FakeHistory('/home'),
      nav = new LinkNav(h)
    nav.follow('#board/BOXP-5', { kind: 'room' }, { drawer: null, scroll: 0 })
    expect(nav.backText()).toBe('部屋へ戻る')
    nav.closeAll()
    expect(h.url).toBe('/home')
    expect(nav.snapshot()).toEqual({ drawer: null, scroll: 0 })
  })
  it('#board/BOXP-5 を直接開いた時は積んでいないので × は何もしない（呼び手が票の欄だけ閉じる）', () => {
    const h = new FakeHistory('#board/BOXP-5'),
      nav = new LinkNav(h)
    expect(nav.backText()).toBeUndefined()
    expect(nav.closeAll()).toBe(false)
    expect(h.url).toBe('#board/BOXP-5')
  })
  it('盤のカードを押した時の replaceState（state を引き継ぐ）では深さと戻る先が変わらない', () => {
    const h = new FakeHistory('/home'),
      nav = new LinkNav(h)
    nav.follow('#board/BOXP-1', { kind: 'history' }, { drawer: 'history', scroll: 9 })
    h.replaceState(h.state, '', '#board/BOXP-2')
    expect(nav.depth()).toBe(1)
    expect(nav.backText()).toBe('履歴へ戻る')
    nav.closeAll()
    expect(nav.snapshot()).toEqual({ drawer: 'history', scroll: 9 })
  })
  it('開く前の画面の state（ほかの部品が持つもの）は消さない', () => {
    const h = new FakeHistory('/home'),
      nav = new LinkNav(h)
    h.replaceState({ other: 1 }, '')
    nav.follow('#board/BOXP-1', { kind: 'room' }, { drawer: null, scroll: 0 })
    nav.back()
    expect(h.state).toMatchObject({ other: 1 })
  })
  it('壊れた state（数でない深さ）は積んでいないものとして扱う', () => {
    const h = new FakeHistory('/home'),
      nav = new LinkNav(h)
    h.replaceState({ kohakoLink: 'x', back: 1 }, '')
    expect(nav.depth()).toBe(0)
    expect(nav.backText()).toBeUndefined()
    expect(nav.snapshot()).toBeUndefined()
  })
})

const col = (name: string, kind: BoardColumn['kind'], ids: string[]): BoardColumn => ({
  name,
  kind,
  count: ids.length,
  items: ids.map((id, i) => ({
    type: 'ticket',
    id,
    title: id,
    priority: null,
    assignee: null,
    repos: [],
    wait: null,
    doneAt: null,
    duplicate: false,
    done: false,
    line: '',
    lineNo: i,
  })),
})

describe('盤の外の票の場所', () => {
  const columns = [
    col('Ready', 'lane', ['BOXP-1']),
    col('Done', 'lane', ['BOXP-2']),
    col('Archive', 'archive', ['BOXP-3']),
  ]
  it('Archive 以外の列にある → 列の名前', () => {
    expect(ticketPlace(columns, 'BOXP-1', 'ready')).toEqual({ label: 'Ready', column: 'Ready' })
    expect(ticketPlace(columns, 'BOXP-2', 'done')).toEqual({ label: 'Done', column: 'Done' })
  })
  it('Archive の列にだけある → アーカイブ', () => {
    expect(ticketPlace(columns, 'BOXP-3', 'done')).toEqual({ label: 'アーカイブ' })
  })
  it('盤のどこにも無く status が done → 盤の外（完了済み）と補足', () => {
    expect(ticketPlace(columns, 'BOXP-9', 'done')).toEqual({
      label: '盤の外（完了済み）',
      note: '完了から日数がたったカードは盤から退避されます。票はそのまま読めます',
    })
  })
  it('盤のどこにも無く status が done 以外・無し → 盤にカードがありません', () => {
    expect(ticketPlace(columns, 'BOXP-9', 'in-progress')).toEqual({ label: '盤にカードがありません' })
    expect(ticketPlace(columns, 'BOXP-9', undefined)).toEqual({ label: '盤にカードがありません' })
  })
  it('盤をまだ読めていない → ―', () => {
    expect(ticketPlace(null, 'BOXP-1', 'done')).toEqual({ label: '―' })
  })
})

it('資料の行選択は置換、文中リンクは積む（Lean 5操作）', () => {
  const traces = readFileSync(new URL('./files1238/traces.txt', import.meta.url), 'utf8')
    .trim()
    .split('\n')
  expect(traces).toHaveLength(88)
  for (const line of traces) {
    const [ops, d] = line.split(' ')
    const h = new FakeHistory('#files'),
      nav = new LinkNav(h)
    for (const op of ops) {
      if (op === 'T') {
        nav.file(
          '#note/a.md',
          (resume) => {
            h.onPop = () => {
              h.onPop = () => {}
              resume()
            }
          },
          () => {},
        )
        expect(nav.backText()).toBe('資料へ戻る')
      } else if (op === 'L') nav.follow('#note/b.md', { kind: 'note' }, { drawer: null, scroll: 0 })
      else if (op === 'B') nav.back()
      else nav.closeAll()
    }
    expect(h.index, ops).toBe(Number(d))
    expect(nav.depth(), ops).toBe(Number(d))
  }
})
