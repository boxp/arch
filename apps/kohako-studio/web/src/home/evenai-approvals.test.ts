// BOXP-1074: 家の画面の「Even AI の確認待ち」欄（通常の会話欄とは別）。
// 期待値は vault Projects/kohako-even-g2/custom-agent-spec.md「家の通常会話と分ける（BOXP-1074）」決まり 4・5 と例から書く。
import { expect, test } from 'vitest'
import { actionsFor, decisionText, validateEvenaiApprovals } from './evenai-approvals'

const item = {
  requestId: 'evenai-0001',
  origin: 'evenai',
  status: 'approval',
  approval: { approvalId: '0123456789abcdef', summary: '実行\ntouch /tmp/x', expiresAt: 1000, fullyShown: true },
}

test('validates the Even AI approvals list and keeps only Even requests waiting for approval', () => {
  expect(validateEvenaiApprovals({ items: [item] })).toEqual([
    { requestId: 'evenai-0001', approvalId: '0123456789abcdef', summary: '実行\ntouch /tmp/x', expiresAt: 1000 },
  ])
  expect(validateEvenaiApprovals({ items: [] })).toEqual([])
  // 承認待ちでないもの・Even 発でないもの・形の違うものは出さない（家の依頼をこの欄で扱わない）。
  expect(validateEvenaiApprovals({ items: [{ ...item, status: 'pending' }] })).toEqual([])
  expect(validateEvenaiApprovals({ items: [{ ...item, origin: 'home' }] })).toEqual([])
  expect(validateEvenaiApprovals({ items: [{ ...item, approval: { ...item.approval, approvalId: 'xyz' } }] })).toEqual(
    [],
  )
  // 全文を出せない操作は許可させない（BFF が自動で拒否するので来ないはずだが、来ても出さない）。
  expect(validateEvenaiApprovals({ items: [{ ...item, approval: { ...item.approval, fullyShown: false } }] })).toEqual(
    [],
  )
  expect(validateEvenaiApprovals(null)).toBeNull()
  expect(validateEvenaiApprovals({ items: 'x' })).toBeNull()
  expect(validateEvenaiApprovals({ items: new Array(21).fill(item) })).toBeNull()
})

test('tells the result of allow, deny and stop (example 2, 3)', () => {
  expect(decisionText('once', 200, null)).toBe('Even AI の依頼を一度だけ許可しました。')
  expect(decisionText('deny', 200, null)).toBe('Even AI の依頼を拒否しました。')
  expect(decisionText('stop', 202, { status: 'cancelling' })).toBe('Even AI の依頼を停止しました。')
  expect(decisionText('stop', 202, { status: 'cancel-unknown' })).toBe(
    'Even AI の依頼の停止を依頼しましたが、止まったか確認できませんでした。',
  )
  // 家の会話で許可した操作が実行中の間は許可できない（拒否・停止はできる）。
  expect(decisionText('once', 409, { error: 'operation_running' })).toBe(
    '家の会話で許可した操作がまだ実行中です。終わってから許可してください（拒否・停止はできます）。',
  )
  expect(decisionText('once', 410, { error: 'approval_expired' })).toBe('確認の期限が切れました。')
  expect(decisionText('deny', 409, { error: 'approval_stale' })).toBe(
    'この確認はすでに処理済みか、受け付けられませんでした。',
  )
  expect(decisionText('stop', 409, { error: 'not_pending' })).toBe('この依頼はもう終わっています。')
  expect(decisionText('once', 202, { status: 'approval-unknown' })).toBe(
    '許可を送りましたが、届いたか確認できませんでした。',
  )
  expect(decisionText('once', 500, null)).toBe('送信できませんでした（HTTP 500）。')
})

test('keeps a once-approved Even operation with only a stop while it runs (example 27)', () => {
  const running = {
    requestId: 'evenai-0002',
    origin: 'evenai',
    status: 'running',
    approved: { summary: '実行\ntouch /tmp/y' },
  }
  const list = validateEvenaiApprovals({ items: [item, running] })
  expect(list).toEqual([
    { requestId: 'evenai-0001', approvalId: '0123456789abcdef', summary: '実行\ntouch /tmp/x', expiresAt: 1000 },
    { requestId: 'evenai-0002', summary: '実行\ntouch /tmp/y', running: true },
  ])
  expect(list && actionsFor(list[0])).toEqual(['once', 'deny', 'stop'])
  expect(list && actionsFor(list[1])).toEqual(['stop'])
  // 形の違う実行中・Even 発でない実行中は出さない。
  expect(validateEvenaiApprovals({ items: [{ ...running, origin: 'home' }] })).toEqual([])
  expect(validateEvenaiApprovals({ items: [{ ...running, approved: { summary: 1 } }] })).toEqual([])
  expect(validateEvenaiApprovals({ items: [{ ...running, requestId: 'x' }] })).toEqual([])
})
