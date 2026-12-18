// BOXP-1303: ブラウザの注文係（Firefox）を HTTP の模擬店と台帳で動かす。期待値は vault の
// Projects/kohako-shopping-delegation/spec.md（決まり C・M9・例 28・29・33〜35）から取る。実装を読んで写さない。
// 店・品・金額・宛先・規約はすべて架空。模擬店は 127.0.0.1 だけで待ち受け、外へは接続しない。
// FIREFOX_BIN に Firefox 153.8.0esr（M9）の実行ファイルを渡す。
import { afterEach, describe, expect, it } from 'vitest'
import { createFakeLink, createShoppingLedger, memoryStorage } from '../../bff/src/shopping/ledger.js'
import { type BrowserClerk, launchBrowserClerk } from './browser-clerk.js'
import { type HttpMockStore, startHttpMockStore, TOILET_PAPER } from './http-mock-store.js'

const firefoxPath = process.env.FIREFOX_BIN
if (!firefoxPath) throw Error('set FIREFOX_BIN to the Firefox 153.8.0esr executable (spec M9)')
const DOMAIN = 'mock-shop.invalid'
const NOW = Date.parse('2026-12-18T04:00:00Z')

let opened: { store: HttpMockStore; clerk: BrowserClerk }[] = []
afterEach(async () => {
  for (const { store, clerk } of opened) {
    await clerk.close()
    await store.close()
  }
  opened = []
})

async function setup(opts: { withoutM9?: boolean; pageTimeoutMs?: number } = {}) {
  const store = await startHttpMockStore()
  const clerk = await launchBrowserClerk({
    origin: store.origin,
    domain: DOMAIN,
    firefoxPath: firefoxPath as string,
    ...opts,
  })
  opened.push({ store, clerk })
  const link = createFakeLink()
  const ledger = createShoppingLedger({ store: clerk.port, link, storage: memoryStorage(), now: () => NOW })
  return { store, clerk, link, ledger }
}

async function approved(opts: Parameters<typeof setup>[0] = {}) {
  const s = await setup(opts)
  expect((await s.ledger.confirmStore({ stages: 3 })).status).toBe('confirmed')
  expect((await s.ledger.kohako.requestOrder({ sku: TOILET_PAPER, qty: 1 })).status).toBe('awaiting')
  const screen = s.ledger.approvalScreen(TOILET_PAPER)
  if (!screen) throw Error('no approval screen')
  expect((await s.ledger.approve(TOILET_PAPER, screen.fingerprint)).status).toBe('approved')
  return { ...s, screen }
}

const submits = (s: { store: HttpMockStore }) =>
  s.store.log.requests.filter((r) => r === 'POST /checkout/submit').length

describe('ブラウザの注文係（Firefox + HTTP の模擬店）', () => {
  it('例 28: 例 1 を通す → 申込済み。承認画面は 980 円 1 個・総額 1,280 円・模擬ストア。申込 1 回', async () => {
    const s = await approved()
    expect(s.screen.items.lines).toEqual([
      { sku: TOILET_PAPER, name: 'トイレットペーパー 12 ロール', qty: 1, unitPrice: 980 },
    ])
    expect(s.screen.items.total).toBe(1280)
    expect(s.screen.items.seller).toEqual({ domain: DOMAIN, seller: '模擬ストア' })
    expect(s.screen.items.address.alias).toBe('自宅')
    expect((await s.ledger.commit(TOILET_PAPER)).status).toBe('placed')
    expect(s.ledger.snapshot().orders[TOILET_PAPER]).toBe('placed')
    expect(submits(s)).toBe(1)
    expect(s.store.log.submitted[0]).toMatchObject({ idempotencyKey: s.screen.orderId, total: 1280 })
    expect(s.store.log.submitted[0].card).toMatch(/^4000-0000-0000-\d{4}$/)
    expect(s.link.requests).toHaveLength(1)
    // 開いたのは決まった道だけ（ページの中のリンクはたどらない）。
    const fixed = new Set(['/terms', `/product/${TOILET_PAPER}`, '/cart', '/checkout', 'submit'])
    expect(s.clerk.visits.filter((v) => !fixed.has(v))).toEqual([])
  })

  it('例 29: 申込の直後に模擬店が返事をせずに切る → 結果不明。模擬店が受けた申込は 1 回（M9）', async () => {
    const s = await approved()
    s.store.control.setSubmitMode('drop')
    expect((await s.ledger.commit(TOILET_PAPER)).status).toBe('unknown')
    expect(s.ledger.snapshot().orders[TOILET_PAPER]).toBe('unknown')
    expect(submits(s)).toBe(1)
    // 押し直さない。同じ品は unknown_pending で、店に触れない。
    const before = s.store.log.requests.length
    expect((await s.ledger.kohako.requestOrder({ sku: TOILET_PAPER, qty: 1 })).status).toBe('unknown_pending')
    expect(s.store.log.requests.length).toBe(before)
  })

  it('例 29（確かめ）: M9 の設定を外した Firefox では、同じ切断で申込が 2 回届く', async () => {
    const s = await approved({ withoutM9: true })
    s.store.control.setSubmitMode('drop')
    await s.ledger.commit(TOILET_PAPER)
    expect(submits(s)).toBe(2)
  })

  it('例 33: カートでログイン画面 → needs_owner。入力しない。注文案は中止、店の確認は有効のまま', async () => {
    const s = await setup()
    expect((await s.ledger.confirmStore({ stages: 3 })).status).toBe('confirmed')
    s.store.control.requireLogin(true)
    expect((await s.ledger.kohako.requestOrder({ sku: TOILET_PAPER, qty: 1 })).status).toBe('needs_owner')
    expect(s.ledger.snapshot().storeCheck).toBe('ok3')
    expect(s.store.log.requests.filter((r) => r.startsWith('POST'))).toEqual([])
    expect(s.store.control.cart()).toEqual([])
  })

  it('例 34: カートの準備中に CAPTCHA → store_refused。そのあと模擬店へのアクセス 0 回', async () => {
    const s = await setup()
    expect((await s.ledger.confirmStore({ stages: 3 })).status).toBe('confirmed')
    s.store.control.refuse('captcha')
    expect((await s.ledger.kohako.requestOrder({ sku: TOILET_PAPER, qty: 1 })).status).toBe('store_refused')
    const seen = s.store.log.requestsWhileRefusing
    expect(seen).toBe(1)
    // 断られたあとは、台帳がもう一度頼んでも注文係は店に触れない。
    await s.ledger.kohako.requestStoreCheck().catch(() => {})
    await s.ledger.kohako.requestOrder({ sku: TOILET_PAPER, qty: 1 }).catch(() => {})
    await expect(s.clerk.port.readTerms()).rejects.toThrow('store refused')
    expect(s.store.log.requestsWhileRefusing).toBe(seen)
  })

  it('例 35: 申込のあと完了画面でない画面が出る → 結果不明。押し直さない', async () => {
    const s = await approved()
    s.store.control.setSubmitMode('other-page')
    expect((await s.ledger.commit(TOILET_PAPER)).status).toBe('unknown')
    expect(submits(s)).toBe(1)
  })
})
