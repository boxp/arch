// BOXP-1306: ブラウザの注文係の試験（clerk.test.ts・press.test.ts）で共有する準備。店・品・金額・宛先・規約はすべて架空。
// FIREFOX_BIN に Firefox 153.8.0esr（M9）の実行ファイルを渡す。
import { afterEach, expect } from 'vitest'
import { createFakeLink, createShoppingLedger, memoryStorage } from '../../bff/src/shopping/ledger.js'
import { type BrowserClerk, launchBrowserClerk } from './browser-clerk.js'
import { type HttpMockStore, startHttpMockStore, TOILET_PAPER } from './http-mock-store.js'

const firefoxPath = process.env.FIREFOX_BIN
if (!firefoxPath) throw Error('set FIREFOX_BIN to the Firefox 153.8.0esr executable (spec M9)')
export const DOMAIN = 'mock-shop.invalid'
const NOW = Date.parse('2026-12-18T04:00:00Z')

let opened: { store: HttpMockStore; clerk: BrowserClerk }[] = []
afterEach(async () => {
  for (const { store, clerk } of opened) {
    await clerk.close()
    await store.close()
  }
  opened = []
})

export async function setup(opts: { withoutM9?: boolean; pageTimeoutMs?: number } = {}) {
  const store = await startHttpMockStore()
  const clerk = await launchBrowserClerk({
    origin: store.origin,
    domain: DOMAIN,
    firefoxPath: firefoxPath as string,
    ...opts,
  })
  opened.push({ store, clerk })
  const clock = { now: NOW }
  const link = createFakeLink()
  const ledger = createShoppingLedger({ store: clerk.port, link, storage: memoryStorage(), now: () => clock.now })
  return { store, clerk, clock, link, ledger }
}

export async function approved(opts: Parameters<typeof setup>[0] = {}) {
  const s = await setup(opts)
  expect((await s.ledger.confirmStore({ stages: 3 })).status).toBe('confirmed')
  expect((await s.ledger.kohako.requestOrder({ sku: TOILET_PAPER, qty: 1 })).status).toBe('awaiting')
  const screen = s.ledger.approvalScreen(TOILET_PAPER)
  if (!screen) throw Error('no approval screen')
  expect((await s.ledger.approve(TOILET_PAPER, screen.fingerprint)).status).toBe('approved')
  return { ...s, screen }
}

export const submits = (s: { store: HttpMockStore }) =>
  s.store.log.requests.filter((r) => r === 'POST /checkout/submit').length
