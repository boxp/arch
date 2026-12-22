// BOXP-1296: 買い物代行の検証用の模擬店（Projects/kohako-shopping-delegation/spec.md）。
// 外へは接続しない。プロセスの中の関数だけで、規約ページ・商品ページ・カート・最終確認画面・申込を持つ。
// 店名・ドメイン（.invalid）・品・金額・宛先・規約はすべて架空。試験から条件を変える口（control）を持つ。
// BOXP-1303: 店の受け口（store-port.ts）の形にした。どの操作も待ち時間があり、試験から返事を止められる（holdNext）。
// 規約に「禁止の段」の印は付けない（M7 の廃止）。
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
} from './store-port.js'

export type { CartLine, FinalScreen, StoreRefusal, TermsPage }
export { StoreDroppedError, StoreNeedsOwnerError, StoreRefusedError }

export const TOILET_PAPER = 'tp-12'
export const MOCK_DOMAIN = 'mock-shop.invalid'

/** 自動の手段に触れているが、はっきりしない規約（架空）。 */
export const DEFAULT_TERMS = [
  '第1条 本規約は、架空の模擬店「模擬ストア」の利用条件を定めます。',
  '第2条 会員は、自己の責任でアカウントを管理するものとします。',
  '第3条 本サービスへの自動化されたツールによるアクセスについては、別途定めます。',
  '第4条 商品の価格は税込で表示します。',
].join('\n')

/** カートの操作と注文を、自動の手段について明示して禁じる規約（架空）。読みは本人がする。 */
export const PROHIBITING_TERMS = [
  '第1条 本規約は、架空の模擬店「模擬ストア」の利用条件を定めます。',
  '第2条 当店の許可なく、ロボット・ツールその他の自動の手段でカートを操作し、または注文することを禁止します。',
  '第3条 商品の価格は税込で表示します。',
].join('\n')

type Product = { name: string; unitPrice: number; note: string }

/** 返事を止められる所。submitOnce:open は、申込のために最終確認画面を開き直した返事。 */
type PortOp = Exclude<keyof ShopPort, 'domain'> | 'submitOnce:open'

export type MockStoreOptions = { terms?: string; strayLine?: boolean }

export function createMockStore(opts: MockStoreOptions = {}) {
  const products = new Map<string, Product>([
    [TOILET_PAPER, { name: 'トイレットペーパー 12 ロール', unitPrice: 980, note: '' }],
    ['tissue-5', { name: 'ティッシュ 5 箱', unitPrice: 398, note: '' }],
  ])
  const state = {
    terms: opts.terms ?? DEFAULT_TERMS,
    shipping: 300,
    discount: 0,
    seller: '模擬ストア',
    address: { alias: '自宅', hash: 'addr-hash-1' },
    subscription: false,
    refusing: null as StoreRefusal | null,
    loginRequired: false,
    dropNext: false,
    refuseNextSubmit: null as StoreRefusal | null,
    hidden: new Set<keyof FinalScreen>(),
    cart: [] as { sku: string; qty: number }[],
  }
  if (opts.strayLine) state.cart.push({ sku: 'tissue-5', qty: 1 })
  const holds = new Map<PortOp, () => Promise<void>>()
  const log = {
    /** 模擬店に届いた操作（page:terms・page:product・cart:read・cart:remove・cart:add・final:read・submit）。 */
    touches: [] as string[],
    /** 断った操作の数。 */
    refusedTouches: 0,
    /** カートに品を入れた回数（注文案 1 つにつき 1 回）。 */
    carts: 0,
    /** 申込を受けた回数。 */
    submits: 0,
    /** 申込の中身（模擬店の側の記録）。 */
    submitted: [] as { orderNo: string; card: string; idempotencyKey: string; total: number }[],
  }

  /** 店の返事を待つ。試験が holdNext で止めていれば、release まで待つ。 */
  async function reply(op: PortOp) {
    const hold = holds.get(op)
    if (hold) {
      holds.delete(op)
      await hold()
    }
  }

  function touch(what: string, needsLogin = false) {
    if (state.refusing) {
      log.refusedTouches++
      throw new StoreRefusedError(state.refusing)
    }
    if (needsLogin && state.loginRequired) throw new StoreNeedsOwnerError(what)
    log.touches.push(what)
  }

  function product(sku: string): Product {
    const p = products.get(sku)
    if (!p) throw Error(`unknown sku ${sku}`)
    return p
  }

  function lines(): CartLine[] {
    return state.cart.map(({ sku, qty }) => ({ sku, name: product(sku).name, qty, unitPrice: product(sku).unitPrice }))
  }

  function total(): number {
    return lines().reduce((sum, l) => sum + l.qty * l.unitPrice, 0) + state.shipping - state.discount
  }

  function finalScreen(): FinalScreen {
    const screen: FinalScreen = {
      seller: { domain: MOCK_DOMAIN, seller: state.seller },
      lines: lines(),
      total: total(),
      currency: 'JPY',
      address: { ...state.address },
      conditions: {
        payment: '1 回限りのカード（偽 Link）',
        delivery: '12/21 着（架空）',
        subscription: state.subscription,
        coupon: state.discount ? `値引き ${state.discount} 円` : null,
      },
    }
    for (const k of state.hidden) delete screen[k]
    return screen
  }

  const port: ShopPort = {
    domain: MOCK_DOMAIN,
    async readTerms(): Promise<TermsPage> {
      await reply('readTerms')
      touch('page:terms')
      return { url: `https://${MOCK_DOMAIN}/terms`, text: state.terms }
    },
    async readProduct(sku: string): Promise<ProductPage> {
      await reply('readProduct')
      touch('page:product')
      const p = product(sku)
      return { sku, name: p.name, unitPrice: p.unitPrice, note: p.note }
    },
    async cartContents(): Promise<CartLine[]> {
      await reply('cartContents')
      touch('cart:read', true)
      return lines()
    },
    async addToCart(sku: string, qty: number) {
      await reply('addToCart')
      touch('cart:add', true)
      product(sku)
      log.carts++
      state.cart.push({ sku, qty })
    },
    async removeLine(sku: string, qty: number) {
      await reply('removeLine')
      touch('cart:remove', true)
      const i = state.cart.findIndex((l) => l.sku === sku && l.qty === qty)
      if (i >= 0) state.cart.splice(i, 1)
    },
    async readFinalScreen(): Promise<FinalScreen> {
      await reply('readFinalScreen')
      touch('final:read', true)
      return finalScreen()
    },
    async submitOnce(input: SubmitInput): Promise<{ orderNo: string }> {
      await reply('submitOnce:open')
      touch('final:read', true)
      if (!input.beforePress(finalScreen())) throw new StoreNotPressedError()
      touch('submit')
      log.submits++
      const orderNo = `MOCK-${String(log.submits).padStart(4, '0')}`
      log.submitted.push({ orderNo, card: input.card, idempotencyKey: input.idempotencyKey, total: total() })
      state.cart = []
      await reply('submitOnce')
      if (state.dropNext) {
        state.dropNext = false
        throw new StoreDroppedError()
      }
      if (state.refuseNextSubmit) {
        const kind = state.refuseNextSubmit
        state.refuseNextSubmit = null
        throw new StoreDroppedError('refused after submit', kind)
      }
      return { orderNo }
    },
  }

  return {
    ...port,
    /** 試験から模擬店の条件を変える口。台帳・注文係・コハコには渡さない。 */
    control: {
      setShipping: (yen: number) => {
        state.shipping = yen
      },
      setDiscount: (yen: number) => {
        state.discount = yen
      },
      setSeller: (seller: string) => {
        state.seller = seller
      },
      setAddress: (alias: string, hash: string) => {
        state.address = { alias, hash }
      },
      setSubscription: (on: boolean) => {
        state.subscription = on
      },
      setUnitPrice: (sku: string, yen: number) => {
        product(sku).unitPrice = yen
      },
      setProductNote: (sku: string, note: string) => {
        product(sku).note = note
      },
      setCartQty: (sku: string, qty: number) => {
        for (const line of state.cart) if (line.sku === sku) line.qty = qty
      },
      setTerms: (text: string) => {
        state.terms = text
      },
      termsText: () => state.terms,
      refuse: (kind: StoreRefusal | null) => {
        state.refusing = kind
      },
      /** カート・最終確認画面・申込がログイン画面になる（ログインが切れた）。 */
      requireLogin: (on: boolean) => {
        state.loginRequired = on
      },
      dropAfterNextSubmit: () => {
        state.dropNext = true
      },
      /** 次の申込を受けたあと、返事だけが断り（403 など）になる。 */
      refuseNextSubmit: (kind: StoreRefusal) => {
        state.refuseNextSubmit = kind
      },
      hideFinalField: (field: keyof FinalScreen) => {
        state.hidden.add(field)
      },
      /** 次の op の返事を止める。reached は op が呼ばれたとき、release で返事を返す。 */
      holdNext(op: PortOp) {
        let release = () => {}
        let reached = () => {}
        const reachedP = new Promise<void>((r) => {
          reached = r
        })
        const released = new Promise<void>((r) => {
          release = r
        })
        holds.set(op, async () => {
          reached()
          await released
        })
        return { reached: reachedP, release: () => release() }
      },
    },
    log,
  }
}

export type MockStore = ReturnType<typeof createMockStore>
