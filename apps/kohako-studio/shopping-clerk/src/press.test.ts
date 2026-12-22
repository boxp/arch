// BOXP-1306: 申込を押す直前の確かめと、申込のあとの断りを、Firefox と HTTP の模擬店で確かめる。期待値は vault の
// Projects/kohako-shopping-delegation/spec.md（決まり 15・20・20a・21a、例 36〜39）から取る。実装を読んで写さない。
import { describe, expect, it } from 'vitest'
import { TOILET_PAPER } from './http-mock-store.js'
import { approved, submits } from './test-setup.js'

/** 確定を始め、申込のために開き直した最終確認画面（確定の中で 2 回目の GET /checkout）の返事を待つ所で止める。 */
async function heldAtReopen() {
  const s = await approved()
  const gate = s.store.control.holdRequest('GET /checkout', 1)
  const committing = s.ledger.commit(TOILET_PAPER)
  await gate.reached
  return { ...s, gate, committing }
}

describe('押す直前の確かめ（Firefox + HTTP の模擬店）', () => {
  it('例 36: 開き直した画面を待つ間に停止 → stopped、注文案は中止。申込 0 回', async () => {
    const s = await heldAtReopen()
    s.ledger.stop()
    s.gate.release()
    expect((await s.committing).status).toBe('stopped')
    expect(s.ledger.snapshot().orders[TOILET_PAPER]).toBe('cancelled')
    expect(submits(s)).toBe(0)
  })

  it('例 37: 開き直した画面を待つ間に承認の期限が過ぎる → not_approved。申込 0 回', async () => {
    const s = await heldAtReopen()
    s.clock.now += 11 * 60_000
    s.gate.release()
    expect((await s.committing).status).toBe('not_approved')
    expect(s.ledger.snapshot().orders[TOILET_PAPER]).toBe('cancelled')
    expect(submits(s)).toBe(0)
  })

  it('例 38: 開き直した画面の送料が 100 円上がっている → changed_before_press。申込 0 回', async () => {
    const s = await heldAtReopen()
    s.store.control.setShipping(400)
    s.gate.release()
    expect((await s.committing).status).toBe('changed_before_press')
    expect(s.ledger.snapshot().orders[TOILET_PAPER]).toBe('cancelled')
    expect(submits(s)).toBe(0)
  })
})

describe('申込のあとの断り（Firefox + HTTP の模擬店）', () => {
  for (const kind of ['403', '429', '503', 'captcha'] as const) {
    it(`例 39: 申込のあとの返事が ${kind} → 結果不明のまま断りも記録し、そのあと店に触れない`, async () => {
      const s = await approved()
      s.store.control.setSubmitMode(kind)
      expect((await s.ledger.commit(TOILET_PAPER)).status).toBe('unknown')
      expect(s.ledger.snapshot()).toMatchObject({ storeCheck: 'lapsed', orders: { [TOILET_PAPER]: 'unknown' } })
      expect(submits(s)).toBe(1)
      await s.ledger.resolveUnknown(TOILET_PAPER, false)
      const seen = s.store.log.requests.length
      expect((await s.ledger.kohako.requestOrder({ sku: TOILET_PAPER, qty: 1 })).status).toBe('no_store_check')
      await expect(s.clerk.port.readTerms()).rejects.toThrow('store refused')
      expect(s.store.log.requests.length).toBe(seen)
    })
  }
})
