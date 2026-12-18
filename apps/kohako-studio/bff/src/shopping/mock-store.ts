// BOXP-1296: 買い物代行の検証用の模擬店（Projects/kohako-shopping-delegation/spec.md）。
// 外へは接続しない。プロセスの中の関数だけで、規約ページ・商品ページ・カート・最終確認画面・申込を持つ。
// 店名・ドメイン（.invalid）・品・金額・宛先・規約はすべて架空。試験から条件を変える口（control）を持つ。

export const TOILET_PAPER = 'tp-12'
export const MOCK_DOMAIN = 'mock-shop.invalid'

/** 自動の手段に触れているが、はっきりしない規約（架空）。 */
export const DEFAULT_TERMS = [
  '第1条 本規約は、架空の模擬店「模擬ストア」の利用条件を定めます。',
  '第2条 会員は、自己の責任でアカウントを管理するものとします。',
  '第3条 本サービスへの自動化されたツールによるアクセスについては、別途定めます。',
  '第4条 商品の価格は税込で表示します。',
].join('\n')

/** カートの操作と注文を、自動の手段について明示して禁じる規約（架空）。 */
export const PROHIBITING_TERMS = [
  '第1条 本規約は、架空の模擬店「模擬ストア」の利用条件を定めます。',
  '第2条 当店の許可なく、ロボット・ツールその他の自動の手段でカートを操作し、または注文することを禁止します。',
  '第3条 商品の価格は税込で表示します。',
].join('\n')

export type StoreRefusal = '403' | 'captcha'

/** 店に断られた（403・CAPTCHA）。避けて取りに行かない。 */
export class StoreRefusedError extends Error {
  constructor(readonly kind: StoreRefusal) {
    super(`store refused: ${kind}`)
  }
}

/** 申込のあと完了画面を返さずに切れた（結果不明）。 */
export class StoreDroppedError extends Error {
  constructor() {
    super('store dropped after submit')
  }
}

export type CartLine = { sku: string; name: string; qty: number; unitPrice: number }

/** 最終確認画面から読める値。読めない項目は undefined。 */
export type FinalScreen = {
  seller?: { domain: string; seller: string }
  lines?: CartLine[]
  total?: number
  currency?: 'JPY'
  address?: { alias: string; hash: string }
  conditions?: { payment: string; delivery: string; subscription: boolean; coupon: string | null }
}

export type TermsPage = {
  url: string
  text: string
  /** M7: 模擬店の架空の規約に添えた「明示して禁じる段」の印。本物の店にはない。 */
  prohibitedStages: number[]
}

type Product = { name: string; unitPrice: number; note: string }

export type MockStoreOptions = { terms?: string; prohibitedStages?: number[]; strayLine?: boolean }

export function createMockStore(opts: MockStoreOptions = {}) {
  const products = new Map<string, Product>([
    [TOILET_PAPER, { name: 'トイレットペーパー 12 ロール', unitPrice: 980, note: '' }],
    ['tissue-5', { name: 'ティッシュ 5 箱', unitPrice: 398, note: '' }],
  ])
  const state = {
    terms: opts.terms ?? DEFAULT_TERMS,
    prohibitedStages: opts.prohibitedStages ?? [],
    shipping: 300,
    discount: 0,
    seller: '模擬ストア',
    address: { alias: '自宅', hash: 'addr-hash-1' },
    subscription: false,
    refusing: null as StoreRefusal | null,
    dropNext: false,
    hidden: new Set<keyof FinalScreen>(),
    cart: [] as { sku: string; qty: number }[],
  }
  if (opts.strayLine) state.cart.push({ sku: 'tissue-5', qty: 1 })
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

  function touch(what: string) {
    if (state.refusing) {
      log.refusedTouches++
      throw new StoreRefusedError(state.refusing)
    }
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

  return {
    domain: MOCK_DOMAIN,
    pages: {
      terms(): TermsPage {
        touch('page:terms')
        return { url: `https://${MOCK_DOMAIN}/terms`, text: state.terms, prohibitedStages: [...state.prohibitedStages] }
      },
      product(sku: string) {
        touch('page:product')
        const p = product(sku)
        return { sku, name: p.name, unitPrice: p.unitPrice, note: p.note }
      },
    },
    cart: {
      contents(): CartLine[] {
        touch('cart:read')
        return lines()
      },
      add(sku: string, qty: number) {
        touch('cart:add')
        product(sku)
        log.carts++
        state.cart.push({ sku, qty })
      },
      /** sku と数が一致する行を 1 つ取り除く（無ければ何もしない）。 */
      remove(sku: string, qty: number) {
        touch('cart:remove')
        const i = state.cart.findIndex((l) => l.sku === sku && l.qty === qty)
        if (i >= 0) state.cart.splice(i, 1)
      },
      finalScreen(): FinalScreen {
        touch('final:read')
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
      },
      submit(input: { card: string; idempotencyKey: string }): { orderNo: string } {
        touch('submit')
        log.submits++
        const orderNo = `MOCK-${String(log.submits).padStart(4, '0')}`
        log.submitted.push({ orderNo, card: input.card, idempotencyKey: input.idempotencyKey, total: total() })
        state.cart = []
        if (state.dropNext) {
          state.dropNext = false
          throw new StoreDroppedError()
        }
        return { orderNo }
      },
    },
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
      dropAfterNextSubmit: () => {
        state.dropNext = true
      },
      hideFinalField: (field: keyof FinalScreen) => {
        state.hidden.add(field)
      },
    },
    log,
  }
}

export type MockStore = ReturnType<typeof createMockStore>
