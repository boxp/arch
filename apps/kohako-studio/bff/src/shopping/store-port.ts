// BOXP-1303: 台帳が店に触れる口（店の受け口）。仕様: vault の Projects/kohako-shopping-delegation/spec.md の「部品」と決まり C。
// どの操作も店の返事を待つ（待ち時間がある）。実装は 2 つ: プロセスの中の模擬店（mock-store.ts）と、
// ブラウザを動かす注文係（apps/kohako-studio/shopping-clerk/）。注文係はこのファイルをそのまま import する（エラーの型を共有するため）。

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

export type TermsPage = { url: string; text: string }

export type ProductPage = { sku: string; name: string; unitPrice: number; note: string }

export type SubmitInput = {
  card: string
  idempotencyKey: string
  /** 台帳の確かめ。これから押す画面を受け取り、押してよければ「確定中」を保存して true を返す。 */
  beforePress: (screen: FinalScreen) => boolean
}

export type ShopPort = {
  readonly domain: string
  readTerms(): Promise<TermsPage>
  readProduct(sku: string): Promise<ProductPage>
  cartContents(): Promise<CartLine[]>
  /** sku と数が一致する行を 1 つ取り除く（無ければ何もしない）。 */
  removeLine(sku: string, qty: number): Promise<void>
  addToCart(sku: string, qty: number): Promise<void>
  readFinalScreen(): Promise<FinalScreen>
  /**
   * 最終確認画面を開き直し、その画面の中身を beforePress に渡し、true のときだけ申込を 1 度押す（決まり 15・20・20a）。
   * beforePress が true を返してから押す命令を出すまでに、待ちを入れない。false なら押さずに StoreNotPressedError。
   * 押したあと完了画面（注文番号）が見えなければ StoreDroppedError。押し直さない。
   */
  submitOnce(input: SubmitInput): Promise<{ orderNo: string }>
}

export type StoreRefusal = '403' | '429' | '503' | 'captcha'

/** 店に断られた（403・429・503・CAPTCHA）。避けて取りに行かない（決まり 8）。 */
export class StoreRefusedError extends Error {
  constructor(readonly kind: StoreRefusal) {
    super(`store refused: ${kind}`)
  }
}

/** 申込を押さなかった（beforePress が断った、または確かめた画面が押すまでに変わった）。 */
export class StoreNotPressedError extends Error {
  constructor() {
    super('submit was not pressed')
  }
}

/** 申込のあと完了画面が見えない（切断・待ち時間切れ・別の画面・店の断り）。結果不明（決まり 21）。断られたなら refusal（決まり 21a）。 */
export class StoreDroppedError extends Error {
  constructor(
    readonly detail = 'no completion page after submit',
    readonly refusal?: StoreRefusal,
  ) {
    super(`store dropped after submit: ${detail}`)
  }
}

/** ログイン画面になった。入力せずに本人へ渡す（決まり 9a）。 */
export class StoreNeedsOwnerError extends Error {
  constructor(readonly where: string) {
    super(`login required at ${where}`)
  }
}
