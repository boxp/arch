// BOXP-1303: ブラウザ（Firefox）を動かす注文係。台帳（bff/src/shopping/ledger.ts）から見ると店の受け口（ShopPort）の実装。
// 仕様: vault の Projects/kohako-shopping-delegation/spec.md（部品「注文係」・決まり 8・9a・21・22・M9）。
// - 店の決まった道（規約・商品・カート・最終確認・申込）だけを開く。ページの中のリンクはたどらない。ログインの入力はしない。
// - 申込は 1 度だけ押す。完了画面（注文番号）が見えなければ結果不明（StoreDroppedError）。押し直さない。
// - ブラウザが切れた接続の要求を自分で送り直さないよう、専用プロファイルに network.http.request.max-attempts=1 を置く（M9）。
// - 店に断られたら、そのあとは店へ 1 度も触れない（決まり 8・22）。
import { mkdtemp, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import puppeteer, { type Browser, type HTTPResponse, type Page } from 'puppeteer-core'
import {
  type CartLine,
  type FinalScreen,
  type ProductPage,
  type ShopPort,
  StoreDroppedError,
  StoreNeedsOwnerError,
  type StoreRefusal,
  StoreRefusedError,
  type TermsPage,
} from '../../bff/src/shopping/store-port.js'

/** M9: 注文用の専用プロファイルに置く設定。 */
export const CLERK_PREFS: Record<string, unknown> = {
  // 切れた接続の上の要求を Firefox が自分で送り直さない（BOXP-1300 で、申込が 2 回届くのを見つけた）。
  'network.http.request.max-attempts': 1,
  // 注文係が使わない通信を止める（更新・テレメトリ・先読み）。
  'app.update.enabled': false,
  'datareporting.policy.dataSubmissionEnabled': false,
  'toolkit.telemetry.enabled': false,
  'network.prefetch-next': false,
  'network.dns.disablePrefetch': true,
  'network.predictor.enabled': false,
  'browser.shell.checkDefaultBrowser': false,
}

/** M9: 1 ページの待ち時間の上限。 */
export const PAGE_TIMEOUT_MS = 30_000

export type ClerkOptions = {
  /** 店の起点（例: http://127.0.0.1:1234）。この起点の決まった道だけを開く。 */
  origin: string
  /** 台帳に見せる店のドメイン。 */
  domain: string
  firefoxPath: string
  /** 試験だけで使う: M9 の設定を外す（例 29 で設定が効いていることを確かめるため）。 */
  withoutM9?: boolean
  pageTimeoutMs?: number
}

const PATHS = {
  terms: '/terms',
  product: (sku: string) => `/product/${encodeURIComponent(sku)}`,
  cart: '/cart',
  checkout: '/checkout',
} as const

export async function launchBrowserClerk(opts: ClerkOptions) {
  const profile = await mkdtemp(join(tmpdir(), 'kohako-clerk-'))
  const prefs = { ...CLERK_PREFS }
  if (opts.withoutM9) delete prefs['network.http.request.max-attempts']
  const browser: Browser = await puppeteer.launch({
    browser: 'firefox',
    executablePath: opts.firefoxPath,
    headless: true,
    userDataDir: profile,
    extraPrefsFirefox: prefs,
  })
  const page: Page = await browser.newPage()
  const timeout = opts.pageTimeoutMs ?? PAGE_TIMEOUT_MS
  page.setDefaultTimeout(timeout)
  page.setDefaultNavigationTimeout(timeout)
  let refused: StoreRefusal | null = null
  const visits: string[] = []

  function stopIfRefused() {
    if (refused) throw new StoreRefusedError(refused)
  }

  /** 決まり 8・9a・22: 断られた・CAPTCHA・ログイン画面を確かめ、そうならその場でやめる。 */
  async function inspect(res: HTTPResponse | null, where: string) {
    const status = res?.status() ?? 0
    if (status === 403 || status === 429 || status === 503) {
      refused = String(status) as StoreRefusal
      throw new StoreRefusedError(refused)
    }
    if (await page.$('#captcha')) {
      refused = 'captcha'
      throw new StoreRefusedError(refused)
    }
    const url = new URL(page.url())
    if (url.origin !== opts.origin) throw Error(`left the store: ${url.origin}`)
    if (url.pathname === '/login' || (await page.$('#login'))) throw new StoreNeedsOwnerError(where)
  }

  async function open(path: string) {
    stopIfRefused()
    visits.push(path)
    const res = await page.goto(`${opts.origin}${path}`, { waitUntil: 'load' })
    await inspect(res, path)
  }

  /** フォームのボタンを押し、次の画面を待つ（店の決まった道の中だけ）。 */
  async function press(selector: string, where: string) {
    const [res] = await Promise.all([page.waitForNavigation({ waitUntil: 'load' }), page.click(selector)])
    await inspect(res, where)
  }

  async function readLines(selector: string): Promise<CartLine[]> {
    return page.$$eval(selector, (els) =>
      els.map((el) => {
        const d = (el as HTMLElement).dataset
        return { sku: d.sku ?? '', name: d.name ?? '', qty: Number(d.qty), unitPrice: Number(d.price) }
      }),
    )
  }

  const text = (selector: string) => page.$eval(selector, (el) => el.textContent ?? '').catch(() => undefined)
  const data = (selector: string, key: string) =>
    page.$eval(selector, (el, k) => (el as HTMLElement).dataset[k], key).catch(() => undefined)

  const port: ShopPort = {
    domain: opts.domain,
    async readTerms(): Promise<TermsPage> {
      await open(PATHS.terms)
      return { url: `https://${opts.domain}${PATHS.terms}`, text: (await text('#terms')) ?? '' }
    },
    async readProduct(sku: string): Promise<ProductPage> {
      await open(PATHS.product(sku))
      return {
        sku,
        name: (await text('#name')) ?? '',
        unitPrice: Number(await data('#price', 'yen')),
        note: (await text('#note')) ?? '',
      }
    },
    async cartContents(): Promise<CartLine[]> {
      await open(PATHS.cart)
      return readLines('#cart .line')
    },
    async removeLine(sku: string, qty: number) {
      await open(PATHS.cart)
      const lines = await readLines('#cart .line')
      const i = lines.findIndex((l) => l.sku === sku && l.qty === qty)
      if (i < 0) return
      await press(`#cart .line:nth-child(${i + 1}) button.remove`, PATHS.cart)
    },
    async addToCart(sku: string, qty: number) {
      await open(PATHS.product(sku))
      await page.$eval(
        '#add input[name=qty]',
        (el, q) => {
          ;(el as HTMLInputElement).value = String(q)
        },
        qty,
      )
      await press('#add-to-cart', PATHS.cart)
    },
    async readFinalScreen(): Promise<FinalScreen> {
      await open(PATHS.checkout)
      const seller = await text('#seller')
      const total = await data('#total', 'yen')
      const alias = await data('#address', 'alias')
      const hash = await data('#address', 'hash')
      const payment = await text('#payment')
      const delivery = await text('#delivery')
      const subscription = await data('#subscription', 'on')
      const coupon = await text('#coupon')
      const lines = await readLines('#lines .line')
      return {
        seller: seller ? { domain: opts.domain, seller } : undefined,
        lines: lines.length ? lines : undefined,
        total: total === undefined ? undefined : Number(total),
        currency: 'JPY',
        address: alias && hash ? { alias, hash } : undefined,
        conditions:
          payment && delivery && subscription !== undefined
            ? { payment, delivery, subscription: subscription === 'true', coupon: coupon ?? null }
            : undefined,
      }
    },
    async submitOnce(input: { card: string; idempotencyKey: string }): Promise<{ orderNo: string }> {
      // 決まり 22: 申込の前にログイン画面・CAPTCHA・断りを確かめる（最終確認画面を開き直すのは GET で、申込ではない）。
      await open(PATHS.checkout)
      await page.$eval(
        '#place',
        (form, v) => {
          ;(form.querySelector('input[name=card]') as HTMLInputElement).value = v.card
          ;(form.querySelector('input[name=idempotencyKey]') as HTMLInputElement).value = v.idempotencyKey
        },
        input,
      )
      // ここから先は 1 度だけ。失敗しても押し直さない（決まり 21）。
      visits.push('submit')
      try {
        await Promise.all([page.waitForNavigation({ waitUntil: 'load' }), page.click('#place-order')])
      } catch (e) {
        throw new StoreDroppedError(`navigation failed: ${(e as Error).message}`)
      }
      const url = new URL(page.url())
      const orderNo = await text('#order-no')
      if (url.origin !== opts.origin || url.pathname !== '/complete' || !orderNo)
        throw new StoreDroppedError(`not a completion page: ${url.pathname}`)
      return { orderNo }
    },
  }

  return {
    port,
    /** 注文係が開いた道（試験で、決まった道しか開いていないことを確かめる）。 */
    visits,
    async close() {
      await browser.close().catch(() => {})
      await rm(profile, { recursive: true, force: true })
    },
  }
}

export type BrowserClerk = Awaited<ReturnType<typeof launchBrowserClerk>>
