// BOXP-811: 期待値は vault Projects/kohako-home/delivery-recovery-spec.md の「状態」の表と例から。
import { expect, it } from 'vitest'
import { canRedeliver, deliveryEndText, deliveryLabel, parseDelivery, redeliverOffered } from './delivery'

it('待ち中の段階を表の言い方で出す', () => {
  const r = parseDelivery({ status: 'pending', delivery: { phase: 'reconnecting', since: 1, attempts: 2 } })
  expect(r && deliveryLabel(r)).toBe('再接続待ち（まだ届いていません。つながり次第送ります）')
  const c = parseDelivery({ status: 'pending', delivery: { phase: 'confirming', since: 1, attempts: 1 } })
  expect(c && deliveryLabel(c)).toBe('受付確認中（同じ発言として照合しています。二重には実行しません）')
})
it('形の違う delivery は使わない', () => {
  expect(parseDelivery({ status: 'pending' })).toBeNull()
  expect(parseDelivery({ delivery: { phase: 'other', since: 1, attempts: 1 } })).toBeNull()
  expect(parseDelivery({ delivery: { phase: 'confirming', since: '1', attempts: 1 } })).toBeNull()
  expect(parseDelivery({ delivery: [] })).toBeNull()
  expect(parseDelivery(null)).toBeNull()
})
it('確認できずに終わった時は「送っていない」と「届いたか確認できない」を分けて言い、発言が残っていると伝える', () => {
  expect(deliveryEndText({ status: 'failed', error: 'hermes_unavailable' })).toContain('送っていません')
  expect(deliveryEndText({ status: 'unknown', error: 'delivery_unconfirmed' })).toContain(
    '届いたか確認できませんでした',
  )
  expect(deliveryEndText({ status: 'unknown', error: 'delivery_unconfirmed' })).toContain('発言は残っています')
  expect(deliveryEndText({ status: 'unknown', error: 'delivery_conflict' })).toContain('確認できませんでした')
  expect(deliveryEndText({ status: 'failed', error: 'failed' })).toBeNull()
})
it('再確認ボタンは BFF が retryable と言った時だけ', () => {
  expect(canRedeliver({ retryable: true })).toBe(true)
  expect(canRedeliver({ retryable: 'true' })).toBe(false)
  expect(canRedeliver({ status: 'unknown', error: 'delivery_unconfirmed' })).toBe(false)
  expect(canRedeliver(null)).toBe(false)
})

it('仕様7・10: 「同じ発言で再確認」は retryable の時だけ、待ち中（delivery あり）・確認できずに終わった・未送信の取消で出す', () => {
  const waiting = { status: 'pending', delivery: { phase: 'reconnecting', since: 1, attempts: 2 }, retryable: true }
  expect(redeliverOffered('thinking', waiting)).toBe(true)
  expect(redeliverOffered('thinking', { ...waiting, retryable: false })).toBe(false)
  expect(redeliverOffered('thinking', { status: 'pending', retryable: true })).toBe(false)
  expect(redeliverOffered('failed', { status: 'unknown', error: 'delivery_unconfirmed', retryable: true })).toBe(true)
  expect(redeliverOffered('stopped', { status: 'failed', error: 'cancelled', retryable: true })).toBe(true)
  expect(redeliverOffered('stopped', { status: 'failed', error: 'cancelled' })).toBe(false)
  expect(redeliverOffered('done', { status: 'done', retryable: true })).toBe(false)
})
