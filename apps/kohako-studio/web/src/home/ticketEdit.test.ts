import { describe, expect, it } from 'vitest'
import type { Board, BoardColumn, BoardItem, BoardTicket } from './board'
import { editBody, editMessage, editTarget, PRIORITY_CHOICES, titleCheck } from './ticketEdit'

// 期待値は vault Projects/kohako-home/kanban-board-spec.md の「段 2b-1 の家の画面」と 974 の文言（W 番号）から作る。
const LINE = '- [ ] [[Tickets/BOXP-7001|BOXP-7001: 合成の票]] #ticket status::ready priority::medium rev::r1'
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
const board = (...columns: BoardColumn[]): Board => ({ version: 'v', blocked: 0, columns })

describe('段 2b-1: 編集の項目を出す条件と見た値', () => {
  it('Ready に 1 枚 → 列・行・題名・優先度', () => {
    expect(editTarget(board(col('Ready', [card()])), 'BOXP-7001')).toEqual({
      lane: 'Ready',
      line: LINE,
      title: '合成の票',
      priority: 'medium',
    })
  })
  it('Done・Draft・Backlog・Blocked は出す', () => {
    for (const lane of ['Done', 'Draft', 'Backlog', 'Blocked'])
      expect(editTarget(board(col(lane, [card()])), 'BOXP-7001')?.lane).toBe(lane)
  })
  it('作業中・Waiting は出さない', () => {
    expect(editTarget(board(col('In Progress', [card()])), 'BOXP-7001')).toBeNull()
    expect(editTarget(board(col('Waiting', [card()])), 'BOXP-7001')).toBeNull()
  })
  it('カードが 2 枚・重複の札は出さない', () => {
    expect(editTarget(board(col('Ready', [card()]), col('Backlog', [card()])), 'BOXP-7001')).toBeNull()
    expect(editTarget(board(col('Ready', [card({ duplicate: true })])), 'BOXP-7001')).toBeNull()
  })
  it('Archive のカードは数えない', () => {
    const b = board(col('Ready', [card()]), col('Archive', [card({ line: '- [x] old' })], 'archive'))
    expect(editTarget(b, 'BOXP-7001')?.lane).toBe('Ready')
    expect(editTarget(board(col('Archive', [card()], 'archive')), 'BOXP-7001')).toBeNull()
  })
  it('カードが無い・盤が無い → 出さない', () => {
    expect(editTarget(board(col('Ready', [card({ id: 'BOXP-7002' })])), 'BOXP-7001')).toBeNull()
    expect(editTarget(null, 'BOXP-7001')).toBeNull()
  })
  it('カードの行に rev:: が無い → 出さない（runner が held revision で書かない）', () => {
    const legacy = LINE.replace(' rev::r1', '')
    expect(editTarget(board(col('Ready', [card({ line: legacy })])), 'BOXP-7001')).toBeNull()
  })
  it('priority:: が無い → 優先度は null（表示だけ）', () => {
    expect(editTarget(board(col('Ready', [card({ priority: null })])), 'BOXP-7001')?.priority).toBeNull()
  })
})

describe('段 2b-1: 優先度の選択肢（W-18）', () => {
  it('最優先・高・中・低', () => {
    expect(PRIORITY_CHOICES).toEqual([
      { value: 'critical', label: '最優先' },
      { value: 'high', label: '高' },
      { value: 'medium', label: '中' },
      { value: 'low', label: '低' },
    ])
  })
})

describe('段 2b-1: 題名の確かめ', () => {
  it('前後の空白を除いて送る', () => {
    expect(titleCheck('  合成の票 [改]  ', '合成の票')).toEqual({ kind: 'send', to: '合成の票 [改]' })
  })
  it('空白だけ → 題名を入力してください', () => {
    expect(titleCheck('   ', '合成の票')).toEqual({ kind: 'error', text: '題名を入力してください' })
  })
  it('120 文字までは送り、121 文字は送らない', () => {
    expect(titleCheck('あ'.repeat(120), '合成の票')).toEqual({ kind: 'send', to: 'あ'.repeat(120) })
    expect(titleCheck('あ'.repeat(121), '合成の票')).toEqual({ kind: 'error', text: '題名は 120 文字までです' })
  })
  it('絵文字は 1 文字と数える', () => {
    expect(titleCheck('😀'.repeat(120), '合成の票').kind).toBe('send')
  })
  it('改行・制御文字 → 使えない文字', () => {
    expect(titleCheck('a\nb', '合成の票')).toEqual({ kind: 'error', text: '題名に使えない文字があります' })
    expect(titleCheck('a\u0007b', '合成の票')).toEqual({ kind: 'error', text: '題名に使えない文字があります' })
  })
  it('札の形 :: とリンクを崩す [[ ]] | → 使えない文字（一つの [ ] や : は使える）', () => {
    for (const bad of ['合成 rev::r9', 'a::b', 'a [[b', 'a ]] b', 'a | b'])
      expect(titleCheck(bad, '合成の票'), bad).toEqual({ kind: 'error', text: '題名に使えない文字があります' })
    for (const good of ['合成の票 [改]', 'a : b', 'PR #1']) expect(titleCheck(good, '合成の票').kind, good).toBe('send')
  })
  it('今と同じ → 送らない', () => {
    expect(titleCheck(' 合成の票 ', '合成の票')).toEqual({ kind: 'same' })
  })
})

describe('段 2b-1: 送る本文', () => {
  const target = { lane: 'Ready', line: LINE, title: '合成の票', priority: 'medium' }
  it('優先度で高を選ぶ', () => {
    expect(editBody('BOXP-7001', target, 'priority', 'high', 'op-0000003')).toEqual({
      op: 'edit',
      op_id: 'op-0000003',
      ticket: 'BOXP-7001',
      lane: 'Ready',
      line: LINE,
      field: 'priority',
      from: 'medium',
      to: 'high',
    })
  })
  it('優先度で今と同じ中を選ぶ → 送らない', () => {
    expect(editBody('BOXP-7001', target, 'priority', 'medium', 'op-0000003')).toBeNull()
  })
  it('優先度が無いカード → 送らない', () => {
    expect(editBody('BOXP-7001', { ...target, priority: null }, 'priority', 'high', 'op-0000003')).toBeNull()
  })
  it('題名', () => {
    expect(editBody('BOXP-7001', target, 'title', '合成の票 [改]', 'op-0000004')).toMatchObject({
      field: 'title',
      from: '合成の票',
      to: '合成の票 [改]',
    })
  })
})

describe('段 2b-1: 結果の帯（W-84・W-74・W-87・W-89）', () => {
  it('applied', () => {
    expect(editMessage('BOXP-7001', 'priority', { status: 200, result: 'applied' })).toEqual({
      text: '優先度を変更しました',
      alert: false,
      applied: true,
    })
    expect(editMessage('BOXP-7001', 'title', { status: 200, result: 'applied' }).text).toBe('題名を変更しました')
  })
  it('conflict', () => {
    expect(editMessage('BOXP-7001', 'title', { status: 200, result: 'conflict', reason: 'changed' })).toEqual({
      text: 'BOXP-7001 は先に更新されていました。最新の盤を表示しています',
      alert: true,
      applied: false,
    })
  })
  it('held の競合の写しとほか', () => {
    expect(editMessage('BOXP-7001', 'title', { status: 200, result: 'held', reason: 'conflict_copy' }).text).toBe(
      'この票か盤に競合の写しがあります。Obsidian でどちらを残すか決めるまで、書き込みを止めています。',
    )
    expect(editMessage('BOXP-7001', 'title', { status: 200, result: 'held', reason: 'duplicate_cards' }).text).toBe(
      'BOXP-7001 は保留中のため変更していません',
    )
  })
  it('rejected・BFF の 400', () => {
    expect(editMessage('BOXP-7001', 'priority', { status: 400, result: 'rejected', reason: 'bad_value' }).text).toBe(
      '優先度を変更できませんでした',
    )
    expect(editMessage('BOXP-7001', 'title', { status: 400, result: 'rejected', reason: 'bad_request' }).text).toBe(
      '題名を変更できませんでした',
    )
  })
  it('503・通信の失敗', () => {
    for (const r of [{ status: 503, result: 'rejected' }, { status: 0 }])
      expect(editMessage('BOXP-7001', 'title', r)).toEqual({
        text: '通信が切れているため、今は変更できません',
        alert: true,
        applied: false,
      })
  })
})
