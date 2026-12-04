import { describe, expect, it } from 'vitest'
import {
  assigneeKind,
  boardEntryLabel,
  boardHash,
  freshness,
  initiallyCollapsed,
  matchesFilter,
  moreLabel,
  priorityBadge,
  statusLine,
  type BoardTicket,
  applyLocalReorder,
  reorderBefore,
  reorderMessage,
  reorderableLane,
  noteDraftAfter,
  noteFieldAfter,
  noteFieldInit,
  noteMessage,
  noteKeepsOp,
  leaveNeedsConfirm,
} from './board'

// 期待値は vault Projects/kohako-home/kanban-board-spec.md と 974 の文言（W 番号）から作る。
const t = (over: Partial<BoardTicket> = {}): BoardTicket => ({
  type: 'ticket',
  id: 'BOXP-12',
  title: '盤を作る',
  priority: 'medium',
  assignee: 'claude-opus',
  repos: ['boxp/arch'],
  wait: null,
  doneAt: null,
  duplicate: false,
  done: false,
  line: '',
  lineNo: 1,
  ...over,
})

describe('鮮度（W-04・W-05）', () => {
  it('5 秒未満は たった今確認、60 秒までは 確認 N 秒前、超えたら古い情報', () => {
    expect(freshness(4000)).toEqual({ stale: false, text: 'たった今確認' })
    expect(freshness(12000)).toEqual({ stale: false, text: '確認 12 秒前' })
    expect(freshness(60000)).toEqual({ stale: false, text: '確認 60 秒前' })
    expect(freshness(180000)).toEqual({ stale: true, text: '古い情報（3分前）' })
    expect(freshness(null)).toEqual({ stale: true, text: '古い情報（時刻不明）' })
  })
})

describe('入口（W-01・W-02）', () => {
  it('Blocked の件数を読み上げに含め、0 件・未取得は 盤 だけ', () => {
    expect(boardEntryLabel(4)).toBe('盤、Blocked 4 件')
    expect(boardEntryLabel(0)).toBe('盤')
    expect(boardEntryLabel(null)).toBe('盤')
  })
})

describe('#board の解釈', () => {
  it('#board は盤、#board/BOXP-N はその票、それ以外は盤ではない', () => {
    expect(boardHash('#board')).toEqual({ open: true })
    expect(boardHash('#board/BOXP-1031')).toEqual({ open: true, ticket: 'BOXP-1031' })
    expect(boardHash('#board/boxp-1')).toEqual({ open: true })
    expect(boardHash('#inbox')).toEqual({ open: false })
    expect(boardHash('')).toEqual({ open: false })
  })
})

describe('カードの状態の 1 行', () => {
  it('Waiting の時刻は W-21、依存票は W-22（複数は ほか N 件）', () => {
    expect(statusLine('Waiting', t({ wait: { until: '2026-12-05T00:00:00Z' } }), 'UTC')).toEqual({
      kind: 'waiting',
      text: '12/5 00:00 に再開',
    })
    expect(statusLine('Waiting', t({ wait: { tickets: ['BOXP-1032'] } }))).toEqual({
      kind: 'waiting',
      text: 'BOXP-1032 の完了待ち',
    })
    expect(statusLine('Waiting', t({ wait: { tickets: ['BOXP-1032', 'BOXP-1033', 'BOXP-1034'] } }))).toEqual({
      kind: 'waiting',
      text: 'BOXP-1032 ほか 2 件の完了待ち',
    })
  })
  it('Blocked で担当が本人なら あなたの返事待ち（W-23）、AI なら出さない', () => {
    expect(statusLine('Blocked', t({ assignee: 'boxp' }))).toEqual({ kind: 'reply', text: 'あなたの返事待ち' })
    expect(statusLine('Blocked', t())).toBeNull()
  })
  it('In Progress で担当が AI なら 作業中（経過は段 1 では出さない）', () => {
    expect(statusLine('In Progress', t())).toEqual({ kind: 'working', text: '作業中' })
    expect(statusLine('In Progress', t({ assignee: 'boxp' }))).toBeNull()
    expect(statusLine('Ready', t())).toBeNull()
  })
})

describe('札', () => {
  it('担当: 本人・AI・担当なし（W-19）', () => {
    expect(assigneeKind('boxp')).toBe('owner')
    expect(assigneeKind('claude-opus')).toBe('ai')
    expect(assigneeKind(null)).toBe('none')
  })
  it('優先度: 高だけ「高」、urgent・critical は「最優先」、ほかは札なし', () => {
    expect(priorityBadge('high')).toBe('高')
    expect(priorityBadge('urgent')).toBe('最優先')
    expect(priorityBadge('critical')).toBe('最優先')
    expect(priorityBadge('medium')).toBeNull()
    expect(priorityBadge(null)).toBeNull()
  })
})

describe('畳む・続き', () => {
  it('決まりの列、Done、アーカイブは初めは畳む', () => {
    expect(initiallyCollapsed({ name: 'Task Board', kind: 'rules' })).toBe(true)
    expect(initiallyCollapsed({ name: 'Done', kind: 'lane' })).toBe(true)
    expect(initiallyCollapsed({ name: 'Archive', kind: 'archive' })).toBe(true)
    expect(initiallyCollapsed({ name: 'Blocked', kind: 'lane' })).toBe(false)
  })
  it('W-14: 残り 30 枚以上は さらに 30 枚表示、未満は 残り N 枚を表示', () => {
    expect(moreLabel(100)).toBe('さらに 30 枚表示')
    expect(moreLabel(30)).toBe('さらに 30 枚表示')
    expect(moreLabel(7)).toBe('残り 7 枚を表示')
  })
})

describe('絞り込み（W-07・W-08）', () => {
  it('自分・AI・検索（題名・番号・担当・repo）', () => {
    expect(matchesFilter(t({ assignee: 'boxp' }), 'mine', '')).toBe(true)
    expect(matchesFilter(t(), 'mine', '')).toBe(false)
    expect(matchesFilter(t(), 'ai', '')).toBe(true)
    expect(matchesFilter(t({ assignee: null }), 'ai', '')).toBe(false)
    expect(matchesFilter(t(), 'all', 'boxp-12')).toBe(true)
    expect(matchesFilter(t(), 'all', '盤')).toBe(true)
    expect(matchesFilter(t(), 'all', 'arch')).toBe(true)
    expect(matchesFilter(t(), 'all', 'opus')).toBe(true)
    expect(matchesFilter(t(), 'all', 'lolice')).toBe(false)
    expect(matchesFilter({ type: 'text', text: 'メモ', done: false, line: '', lineNo: 1 }, 'all', 'メモ')).toBe(true)
    expect(matchesFilter({ type: 'text', text: 'メモ', done: false, line: '', lineNo: 1 }, 'mine', '')).toBe(false)
  })
})

describe('段 2a: 並べ替えの before（仕様の「家の before」の例）', () => {
  const col = (lines: string[]) => ({
    name: 'Ready',
    kind: 'lane' as const,
    count: lines.length,
    items: lines.map((l, i) =>
      l.startsWith('?')
        ? { type: 'unreadable' as const, line: l, lineNo: i }
        : t({ id: `BOXP-${7001 + i}`, line: l, lineNo: i }),
    ),
  })
  const c = col(['- [ ] A', '- [ ] B', '- [ ] C', '- [ ] D'])
  it('いちばん上へ・上へ・下へ', () => {
    expect(reorderBefore(c, '- [ ] C', 'top')).toEqual({ before: '- [ ] A' })
    expect(reorderBefore(c, '- [ ] C', 'up')).toEqual({ before: '- [ ] B' })
    expect(reorderBefore(c, '- [ ] B', 'down')).toEqual({ before: '- [ ] D' })
    expect(reorderBefore(c, '- [ ] C', 'down')).toEqual({ before: null })
  })
  it('先頭は上へ動かせず、末尾は下へ動かせない', () => {
    expect(reorderBefore(c, '- [ ] A', 'up')).toBeNull()
    expect(reorderBefore(c, '- [ ] A', 'top')).toBeNull()
    expect(reorderBefore(c, '- [ ] D', 'down')).toBeNull()
    expect(reorderBefore(c, '- [ ] Z', 'up')).toBeNull()
  })
  it('読めない行は数えない', () => {
    const u = col(['?? A', '- [ ] B', '?? C', '- [ ] D'])
    expect(reorderBefore(u, '- [ ] D', 'up')).toEqual({ before: '- [ ] B' })
    expect(reorderBefore(u, '- [ ] B', 'top')).toBeNull()
    expect(reorderBefore(u, '- [ ] B', 'down')).toEqual({ before: null })
  })
  it('並べ替えられる列は Draft・Backlog・Ready・Waiting・Blocked だけ', () => {
    for (const n of ['Draft', 'Backlog', 'Ready', 'Waiting', 'Blocked']) expect(reorderableLane(n)).toBe(true)
    for (const n of ['In Progress', 'Done', 'Archive', 'Task Board']) expect(reorderableLane(n)).toBe(false)
  })
  it('画面の上で動かす（applyLocalReorder）', () => {
    const moved = applyLocalReorder(c, '- [ ] C', { before: '- [ ] A' })
    expect(moved.items.map((x) => x.line)).toEqual(['- [ ] C', '- [ ] A', '- [ ] B', '- [ ] D'])
    const last = applyLocalReorder(c, '- [ ] B', { before: null })
    expect(last.items.map((x) => x.line)).toEqual(['- [ ] A', '- [ ] C', '- [ ] D', '- [ ] B'])
    expect(c.items.map((x) => x.line)).toEqual(['- [ ] A', '- [ ] B', '- [ ] C', '- [ ] D'])
  })
})

describe('段 2a: 結果の帯（974 の W 番号）', () => {
  it('並べ替え', () => {
    expect(reorderMessage('BOXP-7001', { status: 200, result: 'applied' })).toEqual({
      text: 'BOXP-7001 の並び順を変えました',
      alert: false,
    })
    expect(reorderMessage('BOXP-7001', { status: 200, result: 'conflict' })).toEqual({
      text: 'BOXP-7001 は先に更新されていました。最新の盤を表示しています',
      alert: true,
      tag: '先に更新されていました。動かしていません',
    })
    expect(reorderMessage('BOXP-7001', { status: 200, result: 'held' })).toEqual({
      text: 'BOXP-7001 は保留中のため動かしていません',
      alert: true,
    })
    expect(reorderMessage('BOXP-7001', { status: 400, result: 'rejected' })).toEqual({
      text: 'この場所へは動かせません',
      alert: true,
    })
    for (const r of [{ status: 503 }, { status: 0 }, { status: 403 }])
      expect(reorderMessage('BOXP-7001', r)).toEqual({ text: '通信が切れているため、今は動かせません', alert: true })
  })
})

describe('段 2a: 競合の写し（W-87）と、返事が来た失敗の後の操作ID', () => {
  const W87 = '盤に競合の写しがあります。Obsidian でどちらを残すか決めるまで、書き込みを止めています。'
  it('並べ替えで held（conflict_copy）は W-87、ほかの held は保留中の帯', () => {
    expect(reorderMessage('BOXP-7001', { status: 200, result: 'held', reason: 'conflict_copy' })).toEqual({
      text: W87,
      alert: true,
    })
    expect(reorderMessage('BOXP-7001', { status: 200, result: 'held', reason: 'duplicate_cards' })).toEqual({
      text: 'BOXP-7001 は保留中のため動かしていません',
      alert: true,
    })
  })
  it('メモの帯', () => {
    expect(noteMessage({ status: 200, result: 'applied' })).toEqual({ text: 'メモを追加しました', alert: false })
    // メモは held にならない（runner が返しても、知らない結果として失敗の帯）。
    expect(noteMessage({ status: 200, result: 'held', reason: 'conflict_copy' })).toEqual({
      text: 'メモを追加できませんでした',
      alert: true,
    })
    for (const r of [{ status: 400, result: 'rejected' }, { status: 503 }, { status: 0 }])
      expect(noteMessage(r)).toEqual({ text: 'メモを追加できませんでした', alert: true })
  })
  it('書けたか分からない失敗だけ同じ操作ID を残す', () => {
    expect(noteKeepsOp({ status: 503 })).toBe(true)
    expect(noteKeepsOp({ status: 0 })).toBe(true)
    expect(noteKeepsOp({ status: 200, result: 'held', reason: 'conflict_copy' })).toBe(false)
    expect(noteKeepsOp({ status: 200, result: 'conflict' })).toBe(false)
    expect(noteKeepsOp({ status: 400, result: 'rejected' })).toBe(false)
    expect(noteKeepsOp({ status: 200, result: 'applied' })).toBe(false)
  })
})

describe('段 2a: メモの欄（送信後に残す文）', () => {
  it('成功で欄が送った文のままなら空、書き足されていれば残す、失敗はそのまま', () => {
    expect(noteFieldAfter('見たよ', '見たよ', true)).toBe('')
    expect(noteFieldAfter('見たよ', '見たよ 次も', true)).toBe('見たよ 次も')
    expect(noteFieldAfter('見たよ', '見たよ', false)).toBe('見たよ')
  })
})

describe('段 2a: メモの欄を作る時（送信中に開き直す）', () => {
  it('送信中の票を開き直した欄は送った文で読み取り専用、別の票の欄は空で書ける', () => {
    const sending = { ticket: 'BOXP-7001', text: '見たよ', opId: 'home-aaaaaaaa' }
    expect(noteFieldInit('BOXP-7001', null, sending, true)).toEqual({ text: '見たよ', locked: true })
    expect(noteFieldInit('BOXP-7002', null, sending, true)).toEqual({ text: '', locked: false })
  })
  it('送信中でなければ、下書き→失敗した文の順で残し、書ける', () => {
    const failed = { ticket: 'BOXP-7001', text: '見たよ', opId: 'home-aaaaaaaa' }
    expect(noteFieldInit('BOXP-7001', { ticket: 'BOXP-7001', text: '次も' }, failed, false)).toEqual({
      text: '次も',
      locked: false,
    })
    expect(noteFieldInit('BOXP-7001', null, failed, false)).toEqual({ text: '見たよ', locked: false })
    expect(noteFieldInit('BOXP-7001', null, null, false)).toEqual({ text: '', locked: false })
  })
})

describe('段 2a: メモの下書き（失敗の後に開き直しても文を残す）', () => {
  it('失敗の後は欄の文を下書きに残し、開き直した欄に戻す', () => {
    const d = noteDraftAfter('BOXP-7001', '見たよ', '見たよ', false)
    expect(d).toEqual({ ticket: 'BOXP-7001', text: '見たよ' })
    // held の後は操作ID を残さない（noteKeepsOp=false）ので、下書きだけが復元元。
    expect(noteFieldInit('BOXP-7001', d, null, false)).toEqual({ text: '見たよ', locked: false })
  })
  it('成功で欄が送った文のままなら下書きは無く、書き足しがあれば残す', () => {
    expect(noteDraftAfter('BOXP-7001', '見たよ', '見たよ', true)).toBeNull()
    expect(noteDraftAfter('BOXP-7001', '見たよ', '見たよ 次も', true)).toEqual({
      ticket: 'BOXP-7001',
      text: '見たよ 次も',
    })
  })
  it('欄が空なら下書きは無い', () => {
    expect(noteDraftAfter('BOXP-7001', '見たよ', '', false)).toBeNull()
  })
})

describe('段 2a: 保存できない時だけ、下書きが残る時はページを離れる前に確かめる', () => {
  it('保存できない時: 下書きがある・送信中なら確かめ、無ければ確かめない', () => {
    expect(leaveNeedsConfirm(new Map([['BOXP-7001', '見たよ']]), false, false)).toBe(true)
    expect(leaveNeedsConfirm(new Map(), true, false)).toBe(true)
    expect(leaveNeedsConfirm(new Map(), false, false)).toBe(false)
    expect(leaveNeedsConfirm(new Map([['BOXP-7001', '']]), false, false)).toBe(false)
  })
  it('端末に保存できている時は確かめない', () => {
    expect(leaveNeedsConfirm(new Map([['BOXP-7001', '見たよ']]), true, true)).toBe(false)
  })
})
