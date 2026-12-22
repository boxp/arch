// BOXP-1296: 買い物代行の「店の確認」と「注文の承認」の台帳・注文係・偽の決済（模擬店の範囲）。
// 仕様: Obsidian の Projects/kohako-shopping-delegation/spec.md（決まり A・B・C、模擬条件 M1〜M9）。
// Lean モデル: contract/shopping-model/。本番の BFF（server.ts・app.ts）には配線しない。外へは接続しない。
// BOXP-1303: 店に触れる口を店の受け口（store-port.ts、待ち時間あり）にした。台帳の操作は 1 つずつ行い（決まり 19）、
// 停止だけは待たずに効く。店の返事を待ったあとは、停止・期限・注文案の状態を確かめ直す（決まり 20）。
// BOXP-1306: 確定の最後の確かめと「確定中」の保存は、注文係が開き直した画面を受け取ってから、押す直前に行う（決まり 15・20・20a）。
// 「禁止の段」を選択肢から外す扱い（旧 M3・M7）はやめた。TLA+ モデル: apps/kohako-studio/shopping-clerk/tla/。
import { createHash } from 'node:crypto'
import {
  type CartLine,
  type FinalScreen,
  type ShopPort,
  StoreDroppedError,
  StoreNeedsOwnerError,
  StoreNotPressedError,
  StoreRefusedError,
  type TermsPage,
} from './store-port.js'

/** 未決事項を仮に置いた値（spec の M1・M2・M6）。本人が決めた値ではない。 */
export const MOCK_CONDITIONS = {
  approvalMinutes: 10,
  storeCheckDays: 90,
  maxOrderTotal: 5000,
  maxOrdersPerDay: 3,
} as const

/** 決まり 2: 規約から条文を抜く決まった語。要約はしない。 */
export const EXCERPT_WORDS = [
  '自動',
  'ロボット',
  'ツール',
  'bot',
  'AI',
  'エージェント',
  '代行',
  '第三者',
  'スクレイピング',
]
export const MEMO_LABEL = 'コハコのメモ（承認の対象ではありません）'
const STAGES = [1, 2, 3, 4] as const
const DAY = 86_400_000
const JST = 9 * 3_600_000

export type Storage = { load(): string | undefined; save(text: string): void }

export function memoryStorage(): Storage & { text: string | undefined } {
  const s = {
    text: undefined as string | undefined,
    load: () => s.text,
    save: (text: string) => {
      s.text = text
    },
  }
  return s
}

export type PaymentRequest = {
  amount: number
  currency: 'JPY'
  merchant: string
  idempotencyKey: string
  lines: CartLine[]
}

/** 偽の Link（M8）。承認した総額そのままで頼まれ、1 回限りのカード番号を返す。重複防止の鍵が同じなら同じ答え。 */
export function createFakeLink() {
  const state = { decline: false }
  const answers = new Map<string, { status: 'approved'; card: string } | { status: 'declined' }>()
  const requests: PaymentRequest[] = []
  return {
    requests,
    requestPayment(req: PaymentRequest) {
      const known = answers.get(req.idempotencyKey)
      if (known) return known
      requests.push({ ...req, lines: req.lines.map((l) => ({ ...l })) })
      const answer = state.decline
        ? ({ status: 'declined' } as const)
        : ({ status: 'approved', card: `4000-0000-0000-${String(requests.length).padStart(4, '0')}` } as const)
      answers.set(req.idempotencyKey, answer)
      return answer
    },
    control: {
      decline: (on: boolean) => {
        state.decline = on
      },
    },
  }
}
export type FakeLink = ReturnType<typeof createFakeLink>

export type ApprovalItems = {
  seller: { domain: string; seller: string }
  lines: CartLine[]
  total: number
  currency: 'JPY'
  address: { alias: string; hash: string }
  conditions: { payment: string; delivery: string; subscription: boolean; coupon: string | null }
}

type OrderState = 'awaiting' | 'approved' | 'committing' | 'placed' | 'unknown' | 'cancelled'

type Order = {
  id: string
  sku: string
  qty: number
  state: OrderState
  memo: string
  deadline: number
  items?: ApprovalItems
  fingerprint?: string
  changedFrom?: string
  reason?: string
  /** 偽 Link に頼んだ。このあと承認待ち・承認済みには戻さない（決まり 20a）。 */
  paymentRequested?: boolean
}

type StoreRecord = {
  status: 'ok' | 'lapsed'
  stages: number
  termsUrl: string
  termsFingerprint: string | null
  confirmedAt: number
  permission?: { text: string; date: string }
  ownerReadOriginal?: boolean
  lapsedReason?: string
}

type Persisted = {
  v: 1
  seq: number
  stopped: boolean
  store?: StoreRecord
  lastRefusal?: number
  lastShownTermsFingerprint?: string
  orders: Record<string, Order>
  clerkLines: { sku: string; qty: number }[]
  submitsByDay: Record<string, number>
}

export type StoreCheckScreen =
  | { status: 'stopped' }
  | {
      status: 'shown'
      domain: string
      termsUrl: string
      readAt: string
      termsFingerprint: string | null
      offeredStages: number[]
      excerpts: string[]
      excerptNote: string
      /** 決まり 3: 事実だけ。決まった語を含む条文があった／なかった／規約が読めなかった。禁止かどうかの読みは出さない。 */
      known: 'matched' | 'no_match' | 'unreadable'
      previousRefusal: string | null
      termsChanged: boolean
      risk: string
      memo: { label: string; text: string }
    }

const RISK =
  '店が違反と判断すれば、止められるのはご本人のアカウントです（ポイント・購入履歴も含む）。ご本人の承認は店の決まりを変えません。'

function sha(text: string) {
  return createHash('sha256').update(text).digest('hex')
}

function day(now: number) {
  return new Date(now + JST).toISOString().slice(0, 10)
}

/** 決まり 2: 決まった語を含む条文（行）を、そのまま抜く。 */
export function excerpt(text: string): string[] {
  return text
    .split('\n')
    .map((l) => l.trim())
    .filter((l) => EXCERPT_WORDS.some((w) => l.includes(w)))
}

/** 決まり 11: 最終確認画面から 6 項目を読む。1 つでも読めなければ null。 */
function readItems(screen: FinalScreen): ApprovalItems | null {
  const { seller, lines, total, currency, address, conditions } = screen
  if (!seller || !lines?.length || typeof total !== 'number' || !currency || !address || !conditions) return null
  return {
    seller: { domain: seller.domain, seller: seller.seller },
    lines: lines.map((l) => ({ sku: l.sku, name: l.name, qty: l.qty, unitPrice: l.unitPrice })),
    total,
    currency,
    address: { alias: address.alias, hash: address.hash },
    conditions: {
      payment: conditions.payment,
      delivery: conditions.delivery,
      subscription: conditions.subscription,
      coupon: conditions.coupon,
    },
  }
}

type Result<S extends string> = { status: S }

export function createShoppingLedger(opts: {
  store: ShopPort
  link: FakeLink
  storage: Storage
  now: () => number
  hooks?: { afterCommittingSaved?: () => void }
}) {
  const { store, link, storage, now } = opts
  const s: Persisted = load()
  let queue: Promise<unknown> = Promise.resolve()

  /** 決まり 19: 台帳の操作は 1 つずつ。前の操作（店の返事待ちを含む）が終わってから始める。 */
  function exclusive<A extends unknown[], T>(fn: (...args: A) => Promise<T>) {
    return (...args: A): Promise<T> => {
      const run = queue.then(() => fn(...args))
      queue = run.catch(() => undefined)
      return run
    }
  }

  function load(): Persisted {
    const text = storage.load()
    const fresh: Persisted = { v: 1, seq: 0, stopped: false, orders: {}, clerkLines: [], submitsByDay: {} }
    if (!text) return fresh
    const p = JSON.parse(text) as Persisted
    // 決まり 16: 再起動のとき確定中だったものは結果不明にする（申込を押したか分からない）。
    for (const o of Object.values(p.orders)) {
      if (o.state === 'committing') o.state = 'unknown'
      // 決まり 20a: 偽 Link に頼んだが「確定中」を保存していない。申込は押していないので中止にする。
      else if (o.state === 'approved' && o.paymentRequested) {
        o.state = 'cancelled'
        o.reason = 'restarted_before_press'
      }
    }
    return p
  }

  function save() {
    storage.save(JSON.stringify(s))
  }

  /** 決まり 12: 期限を過ぎた承認待ち・承認済みを中止にする（店には触れない）。 */
  function sweep() {
    let changed = false
    for (const o of Object.values(s.orders)) {
      if ((o.state === 'awaiting' || o.state === 'approved') && now() >= o.deadline) {
        o.state = 'cancelled'
        o.reason = 'expired'
        changed = true
      }
    }
    if (changed) save()
  }

  function cancelPending(reason: string) {
    for (const o of Object.values(s.orders))
      if (o.state === 'awaiting' || o.state === 'approved') {
        o.state = 'cancelled'
        o.reason = reason
      }
  }

  function lapse(reason: string) {
    if (s.store?.status === 'ok') {
      s.store.status = 'lapsed'
      s.store.lapsedReason = reason
    }
  }

  /** 決まり 8: 断られたら、やめて、店の確認を失効させ、進行中の注文案を中止する。やり直さない。 */
  function refused(): Result<'store_refused'> {
    s.lastRefusal = now()
    lapse('store_refused')
    cancelPending('store_refused')
    save()
    return { status: 'store_refused' }
  }

  function aged(r: StoreRecord) {
    return now() - r.confirmedAt > MOCK_CONDITIONS.storeCheckDays * DAY
  }

  async function readTerms(): Promise<TermsPage | 'refused'> {
    try {
      return await store.readTerms()
    } catch (e) {
      if (e instanceof StoreRefusedError) return 'refused'
      throw e
    }
  }

  function newOrder(sku: string, qty: number, memo: string): Order {
    const o: Order = {
      id: `order-${++s.seq}`,
      sku,
      qty,
      state: 'cancelled',
      memo,
      deadline: now() + MOCK_CONDITIONS.approvalMinutes * 60_000,
    }
    s.orders[sku] = o
    return o
  }

  function cancel<S extends string>(o: Order, status: S): Result<S> {
    o.state = 'cancelled'
    o.reason = status
    save()
    return { status }
  }

  /**
   * 決まり 20: 店の返事を待ったあとで、承認済みの注文案がまだ確定してよい状態かを確かめ直す。
   * 停止（停止がすでに中止にしている）・期限・別の操作による変化のどれかがあれば、その結果を返す。
   */
  function recheckApproved(o: Order): Result<'stopped' | 'not_approved'> | undefined {
    if (s.stopped) {
      if (o.state === 'approved') cancel(o, 'stopped')
      return { status: 'stopped' }
    }
    if (o.state !== 'approved') return { status: 'not_approved' }
    if (now() >= o.deadline) {
      cancel(o, 'expired')
      return { status: 'not_approved' }
    }
    return undefined
  }

  async function requestStoreCheck(input: { memo?: string } = {}): Promise<StoreCheckScreen> {
    if (s.stopped) return { status: 'stopped' }
    const terms = await readTerms()
    if (s.stopped) return { status: 'stopped' }
    const base = {
      status: 'shown' as const,
      domain: store.domain,
      termsUrl: `https://${store.domain}/terms`,
      readAt: new Date(now()).toISOString(),
      excerptNote: '抜粋は全部ではありません',
      risk: RISK,
      memo: { label: MEMO_LABEL, text: input.memo ?? '' },
      // 決まり 3: 段は規約の中身にかかわらず 1〜4 をすべて出す。
      offeredStages: [...STAGES],
    }
    if (terms === 'refused') {
      // 決まり 8: 店の確認の画面を出すときに断られても、失効させ、進行中の注文案を中止する。
      refused()
      return {
        ...base,
        termsFingerprint: null,
        excerpts: [],
        known: 'unreadable',
        previousRefusal: day(now()),
        termsChanged: false,
      }
    }
    const fp = sha(terms.text)
    const before = s.store?.termsFingerprint ?? s.lastShownTermsFingerprint
    s.lastShownTermsFingerprint = fp
    save()
    const excerpts = excerpt(terms.text)
    return {
      ...base,
      termsUrl: terms.url,
      termsFingerprint: fp,
      excerpts,
      known: excerpts.length ? 'matched' : 'no_match',
      previousRefusal: s.lastRefusal === undefined ? null : day(s.lastRefusal),
      termsChanged: before !== undefined && before !== null && before !== fp,
    }
  }

  async function readProduct(sku: string) {
    if (s.stopped) return { status: 'stopped' as const }
    if (s.store?.status !== 'ok') return { status: 'no_store_check' as const }
    if (aged(s.store)) {
      lapse('expired')
      save()
      return { status: 'store_check_required' as const }
    }
    try {
      const page = await store.readProduct(sku)
      if (s.stopped) return { status: 'stopped' as const }
      return { status: 'ok' as const, ...page }
    } catch (e) {
      if (e instanceof StoreRefusedError) return refused()
      if (e instanceof StoreNeedsOwnerError) return { status: 'needs_owner' as const }
      throw e
    }
  }

  async function requestOrder(input: { sku: string; qty: number; memo?: string }) {
    sweep()
    const { sku, qty } = input
    if (s.stopped) return { status: 'stopped' as const }
    // 決まり 10: 未完了の注文案が品を問わず 1 つでもあれば作らない（カートは店に 1 つ。1 度に 1 件）。
    const orders = Object.values(s.orders)
    if (orders.some((o) => o.state === 'unknown')) return { status: 'unknown_pending' as const }
    if (orders.some((o) => o.state === 'awaiting' || o.state === 'approved' || o.state === 'committing'))
      return { status: 'busy' as const }
    const rec = s.store
    if (rec?.status !== 'ok') return { status: 'no_store_check' as const }
    if (rec.stages < 2) return { status: 'stage_not_confirmed' as const }
    if (aged(rec)) {
      lapse('expired')
      save()
      return { status: 'store_check_required' as const }
    }
    if ((s.submitsByDay[day(now())] ?? 0) >= MOCK_CONDITIONS.maxOrdersPerDay) return { status: 'over_limit' as const }
    let order: Order | undefined
    try {
      // 決まり 7: 注文案を作り始めるときに規約を読み直す。
      const terms = await store.readTerms()
      if (s.stopped) return { status: 'stopped' as const }
      if (sha(terms.text) !== rec.termsFingerprint) {
        lapse('terms_changed')
        save()
        return { status: 'store_check_required' as const }
      }
      // 決まり 11: 注文係の固定の手順。自分で入れた行を片付け、空でなければ中止、品を入れ、最終確認画面を読む。
      const o = newOrder(sku, qty, input.memo ?? '')
      order = o
      // 決まり 20: 返事を待つたびに停止を確かめ、停止していればそれ以上店に触れない。
      const halted = () => (s.stopped ? cancel(o, 'stopped') : undefined)
      // 注文係の行は品で特定する（最終確認画面で店が数量を変えていても片付けられるように）。
      if (s.clerkLines.length) {
        const mine = new Set(s.clerkLines.map((l) => l.sku))
        const left = await store.cartContents()
        if (halted()) return { status: 'stopped' as const }
        for (const l of left) {
          if (mine.has(l.sku)) await store.removeLine(l.sku, l.qty)
          if (halted()) return { status: 'stopped' as const }
        }
      }
      s.clerkLines = []
      const rest = await store.cartContents()
      if (halted()) return { status: 'stopped' as const }
      if (rest.length) return cancel(o, 'cart_not_empty')
      await store.addToCart(sku, qty)
      s.clerkLines.push({ sku, qty })
      if (halted()) return { status: 'stopped' as const }
      const screen = await store.readFinalScreen()
      if (halted()) return { status: 'stopped' as const }
      const items = readItems(screen)
      if (!items) return cancel(o, 'unreadable')
      if (items.lines.length !== 1 || items.lines[0].sku !== sku || items.lines[0].qty !== qty)
        return cancel(o, 'cart_not_empty')
      if (items.total > MOCK_CONDITIONS.maxOrderTotal) return cancel(o, 'over_limit')
      o.items = items
      o.fingerprint = sha(JSON.stringify(items))
      o.state = 'awaiting'
      save()
      return { status: 'awaiting' as const }
    } catch (e) {
      if (e instanceof StoreRefusedError) return refused()
      // 決まり 9a: ログイン画面。入力せずに本人へ渡す。店の確認は失効させない。
      if (e instanceof StoreNeedsOwnerError) {
        if (order) return cancel(order, 'needs_owner')
        return { status: 'needs_owner' as const }
      }
      throw e
    }
  }

  async function confirmStore(input: {
    stages: number
    termsFingerprint?: string
    permission?: { text: string; date: string }
    ownerReadOriginal?: boolean
  }) {
    if (s.stopped) return { status: 'stopped' as const }
    if (!Number.isInteger(input.stages) || input.stages < 1 || input.stages > 4) return { status: 'invalid' as const }
    const terms = await readTerms()
    if (s.stopped) return { status: 'stopped' as const }
    if (terms === 'refused') {
      s.lastRefusal = now()
      // 決まり 4: 読めない規約は、本人が原文を自分で読んだ印がなければ承認できない。
      if (!input.ownerReadOriginal) {
        save()
        return { status: 'terms_unreadable' as const }
      }
      s.store = {
        status: 'ok',
        stages: input.stages,
        termsUrl: `https://${store.domain}/terms`,
        termsFingerprint: null,
        confirmedAt: now(),
        ownerReadOriginal: true,
        ...(input.permission ? { permission: input.permission } : {}),
      }
      save()
      return { status: 'confirmed' as const }
    }
    const fp = sha(terms.text)
    if (input.termsFingerprint !== undefined && input.termsFingerprint !== fp) return { status: 'stale' as const }
    // 決まり 3: 規約の読みは本人がする。段を外さず、店の許可の申し出は任意で記録する。
    s.store = {
      status: 'ok',
      stages: input.stages,
      termsUrl: terms.url,
      termsFingerprint: fp,
      confirmedAt: now(),
      ...(input.permission ? { permission: input.permission } : {}),
      ...(input.ownerReadOriginal ? { ownerReadOriginal: true } : {}),
    }
    s.lastShownTermsFingerprint = fp
    save()
    return { status: 'confirmed' as const }
  }

  async function withdrawStore() {
    if (s.store?.status !== 'ok') return { status: 'no_store_check' as const }
    lapse('withdrawn')
    save()
    return { status: 'withdrawn' as const }
  }

  async function approve(sku: string, fingerprint: string) {
    sweep()
    const o = s.orders[sku]
    if (o?.state !== 'awaiting') return { status: 'not_awaiting' as const }
    if (fingerprint !== o.fingerprint) return { status: 'stale' as const }
    o.state = 'approved'
    save()
    return { status: 'approved' as const }
  }

  async function reject(sku: string) {
    sweep()
    const o = s.orders[sku]
    if (o?.state !== 'awaiting' && o?.state !== 'approved') return { status: 'not_pending' as const }
    return cancel(o, 'rejected')
  }

  async function commit(sku: string) {
    sweep()
    const o = s.orders[sku]
    if (o?.state !== 'approved' || !o.items || !o.fingerprint) return { status: 'not_approved' as const }
    if (s.stopped) return { status: 'stopped' as const }
    const rec = s.store
    // 決まり 13: 店の確認が段 3 を含み有効でなければ、店に触れずに中止。
    if (rec?.status !== 'ok' || rec.stages < 3) return cancel(o, 'store_check_lapsed')
    if (aged(rec)) {
      lapse('expired')
      return cancel(o, 'store_check_lapsed')
    }
    // 決まり 13・M6: 確定の直前にも、その日の申込数を確かめる（店に触れずに中止）。
    if ((s.submitsByDay[day(now())] ?? 0) >= MOCK_CONDITIONS.maxOrdersPerDay) return cancel(o, 'over_limit')
    let card: string
    const approvedItems = o.items
    try {
      const terms = await store.readTerms()
      const afterTerms = recheckApproved(o)
      if (afterTerms) return afterTerms
      if (sha(terms.text) !== rec.termsFingerprint) {
        lapse('terms_changed')
        return cancel(o, 'store_check_lapsed')
      }
      const screen = await store.readFinalScreen()
      const afterFinal = recheckApproved(o)
      if (afterFinal) return afterFinal
      const items = readItems(screen)
      if (!items) return cancel(o, 'unreadable')
      const fp = sha(JSON.stringify(items))
      if (fp !== o.fingerprint) {
        // 6 項目のどれかが違う（総額が下がっても、M5）: 承認は無効。新しい内容で承認待ちへ。
        if (items.total > MOCK_CONDITIONS.maxOrderTotal) return cancel(o, 'over_limit')
        o.changedFrom = o.fingerprint
        o.items = items
        o.fingerprint = fp
        o.state = 'awaiting'
        o.deadline = now() + MOCK_CONDITIONS.approvalMinutes * 60_000
        save()
        return { status: 'changed' as const }
      }
      // 決まり 14: 偽 Link へ、承認した総額そのまま・販売者・注文案の番号を重複防止の鍵として頼む。
      o.paymentRequested = true
      save()
      const pay = link.requestPayment({
        amount: approvedItems.total,
        currency: approvedItems.currency,
        merchant: approvedItems.seller.domain,
        idempotencyKey: o.id,
        lines: approvedItems.lines,
      })
      if (pay.status !== 'approved') return cancel(o, 'payment_declined')
      card = pay.card
    } catch (e) {
      if (e instanceof StoreRefusedError) return refused()
      if (e instanceof StoreNeedsOwnerError) return cancel(o, 'needs_owner')
      throw e
    }
    let notPressed: Result<'stopped' | 'not_approved' | 'unreadable' | 'changed_before_press'> | undefined
    let today = day(now())
    /**
     * 決まり 15・20・20a: 注文係が開き直した画面を受け取り、押す直前に確かめて「確定中」を保存する。
     * 待ちを入れない（同期の関数のまま）。true を返したら、注文係は続けて 1 度だけ押す。
     */
    const beforePress = (screen: FinalScreen): boolean => {
      notPressed = recheckApproved(o)
      if (notPressed) return false
      const items = readItems(screen)
      if (!items) notPressed = cancel(o, 'unreadable')
      else if (sha(JSON.stringify(items)) !== o.fingerprint) notPressed = cancel(o, 'changed_before_press')
      if (notPressed) return false
      o.state = 'committing'
      today = day(now())
      save()
      opts.hooks?.afterCommittingSaved?.()
      return true
    }
    try {
      // カード番号は保存しない。
      await store.submitOnce({ card, idempotencyKey: o.id, beforePress })
      o.state = 'placed'
      s.clerkLines = []
      s.submitsByDay[today] = (s.submitsByDay[today] ?? 0) + 1
      save()
      return { status: 'placed' as const }
    } catch (e) {
      // 決まり 21: 完了画面が見えなければ結果不明。押し直さない。
      if (e instanceof StoreDroppedError) {
        o.state = 'unknown'
        s.submitsByDay[today] = (s.submitsByDay[today] ?? 0) + 1
        // 決まり 21a: 断られたことも記録する（店の確認は失効）。結果不明の注文案はそのまま。
        if (e.refusal) refused()
        else save()
        return { status: 'unknown' as const }
      }
      // 押していない。理由が無いのは、確かめたあと押すまでに画面が変わったとき。
      if (e instanceof StoreNotPressedError) return notPressed ?? cancel(o, 'changed_before_press')
      if (e instanceof StoreRefusedError) {
        // 申込の前に断られた（店は受け付けていない）。
        o.state = 'cancelled'
        return refused()
      }
      if (e instanceof StoreNeedsOwnerError) return cancel(o, 'needs_owner')
      // 押す前の失敗（待ち時間切れなど）。偽 Link に頼んだあとなので承認済みに残さない（決まり 20a）。
      if (o.state === 'approved') cancel(o, 'failed_before_press')
      throw e
    }
  }

  async function resolveUnknown(sku: string, placed: boolean) {
    const o = s.orders[sku]
    if (o?.state !== 'unknown') return { status: 'not_unknown' as const }
    o.state = placed ? 'placed' : 'cancelled'
    o.reason = placed ? 'owner_confirmed_placed' : 'owner_confirmed_not_placed'
    save()
    return { status: 'resolved' as const }
  }

  function approvalScreen(sku: string) {
    sweep()
    const o = s.orders[sku]
    if (!o?.items || !o.fingerprint) return undefined
    const rec = s.store
    return {
      orderId: o.id,
      state: o.state,
      items: o.items,
      fingerprint: o.fingerprint,
      changedFrom: o.changedFrom,
      deadline: new Date(o.deadline).toISOString(),
      storeCheckLine: rec
        ? `この店の決まり: ${day(rec.confirmedAt)} に確認（段 1〜${rec.stages}）。原文: ${rec.termsUrl}`
        : 'この店の決まり: 未確認',
      memo: { label: MEMO_LABEL, text: o.memo },
    }
  }

  return {
    /** コハコ（モデル）に渡す口。承認・確定・取り消し・停止の口は無い。 */
    kohako: {
      requestStoreCheck: exclusive(requestStoreCheck),
      requestOrder: exclusive(requestOrder),
      readProduct: exclusive(readProduct),
    },
    confirmStore: exclusive(confirmStore),
    withdrawStore: exclusive(withdrawStore),
    approve: exclusive(approve),
    reject: exclusive(reject),
    commit: exclusive(commit),
    resolveUnknown: exclusive(resolveUnknown),
    approvalScreen,
    /** 決まり 20: 停止は待たずにすぐ効く（台帳の操作の列に並ばない）。 */
    stop() {
      s.stopped = true
      cancelPending('stopped')
      save()
    },
    resume() {
      s.stopped = false
      save()
    },
    storeRecord: () => (s.store ? { ...s.store } : undefined),
    snapshot() {
      sweep()
      const orders: Record<string, OrderState> = {}
      for (const [k, o] of Object.entries(s.orders)) orders[k] = o.state
      return {
        storeCheck: !s.store ? 'none' : s.store.status === 'ok' ? `ok${s.store.stages}` : 'lapsed',
        orders,
        stopped: s.stopped,
      }
    },
  }
}

export type ShoppingLedger = ReturnType<typeof createShoppingLedger>
