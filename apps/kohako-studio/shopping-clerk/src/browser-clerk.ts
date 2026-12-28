// BOXP-1303: ブラウザ（Firefox）を動かす注文係。台帳（bff/src/shopping/ledger.ts）から見ると店の受け口（ShopPort）の実装。
// 仕様: vault の Projects/kohako-shopping-delegation/spec.md（部品「注文係」・決まり 8・9a・21・22・M9）。
// - 店の決まった道（規約・商品・カート・最終確認・申込）だけを開く。ページの中のリンクはたどらない。ログインの入力はしない。
// - 申込は、開き直した最終確認画面の中身を台帳に確かめてもらい、続けて押す（決まり 15・20a、BOXP-1306）。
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
  StoreNotPressedError,
  type StoreRefusal,
  StoreRefusedError,
  type SubmitInput,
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

  /** 断り（403・429・503・CAPTCHA）なら覚えて返す。覚えたあとは店に触れない（決まり 8・21a）。 */
  async function detectRefusal(res: HTTPResponse | null): Promise<StoreRefusal | null> {
    const status = res?.status() ?? 0
    if (status === 403 || status === 429 || status === 503) refused = String(status) as StoreRefusal
    else if (await page.$('#captcha')) refused = 'captcha'
    return refused
  }

  /** 決まり 8・9a・22: 断られた・CAPTCHA・ログイン画面を確かめ、そうならその場でやめる。 */
  async function inspect(res: HTTPResponse | null, where: string) {
    const kind = await detectRefusal(res)
    if (kind) throw new StoreRefusedError(kind)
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

  /** 開いている最終確認画面の 6 項目と、その部分の HTML（押す直前に同じ画面かを比べるため）を 1 度に読む。 */
  async function finalScreen(): Promise<{ screen: FinalScreen; html: string }> {
    const raw = await page.evaluate(() => {
      const text = (selector: string) => document.querySelector(selector)?.textContent ?? undefined
      const data = (selector: string, key: string) => document.querySelector<HTMLElement>(selector)?.dataset[key]
      return {
        html: document.querySelector('#final')?.outerHTML ?? '',
        seller: text('#seller'),
        total: data('#total', 'yen'),
        alias: data('#address', 'alias'),
        hash: data('#address', 'hash'),
        payment: text('#payment'),
        delivery: text('#delivery'),
        subscription: data('#subscription', 'on'),
        coupon: text('#coupon'),
        lines: [...document.querySelectorAll<HTMLElement>('#lines .line')].map(({ dataset: d }) => ({
          sku: d.sku ?? '',
          name: d.name ?? '',
          qty: Number(d.qty),
          unitPrice: Number(d.price),
        })),
      }
    })
    const { html, seller, total, alias, hash, payment, delivery, subscription, coupon, lines } = raw
    return {
      html,
      screen: {
        seller: seller ? { domain: opts.domain, seller } : undefined,
        lines: lines.length ? lines : undefined,
        total: total === undefined ? undefined : Number(total),
        currency: 'JPY',
        address: alias && hash ? { alias, hash } : undefined,
        conditions:
          payment && delivery && subscription !== undefined
            ? { payment, delivery, subscription: subscription === 'true', coupon: coupon ?? null }
            : undefined,
      },
    }
  }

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
      return (await finalScreen()).screen
    },
    async submitOnce({ card, idempotencyKey, beforePress }: SubmitInput): Promise<{ orderNo: string }> {
      // 決まり 22: 申込の前にログイン画面・CAPTCHA・断りを確かめる（最終確認画面を開き直すのは GET で、申込ではない）。
      await open(PATHS.checkout)
      await page.$eval(
        '#place',
        (form, v) => {
          ;(form.querySelector('input[name=card]') as HTMLInputElement).value = v.card
          ;(form.querySelector('input[name=idempotencyKey]') as HTMLInputElement).value = v.idempotencyKey
        },
        { card, idempotencyKey },
      )
      const { screen, html } = await finalScreen()
      // 決まり 15・20・20a: 台帳の確かめから押す命令を出すまでに待ちを入れない（await を挟まない）。
      if (!beforePress(screen)) throw new StoreNotPressedError()
      // ここから先は 1 度だけ。失敗しても押し直さない（決まり 21）。
      visits.push('submit')
      const giveUp = new AbortController()
      const navigation = page.waitForNavigation({ waitUntil: 'load', signal: giveUp.signal })
      // 押す命令の失敗を先に投げたとき、こちらの失敗を拾い手なしにしない。
      navigation.catch(() => {})
      let pressed: boolean
      let res: HTTPResponse | null = null
      let refusal: StoreRefusal | null
      try {
        // 読んだ画面と同じであることの確かめと押下を、ページの中の 1 続きの処理で行う。
        pressed = await page.evaluate((seen) => {
          const button = document.querySelector<HTMLElement>('#place-order')
          if (!button || document.querySelector('#final')?.outerHTML !== seen) return false
          button.click()
          return true
        }, html)
        if (pressed) res = await navigation
        else giveUp.abort()
        refusal = pressed ? await detectRefusal(res) : null
      } catch (e) {
        giveUp.abort()
        throw new StoreDroppedError(`navigation failed: ${(e as Error).message}`)
      }
      if (!pressed) throw new StoreNotPressedError()
      if (refusal) throw new StoreDroppedError(`refused after submit: ${refusal}`, refusal)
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
