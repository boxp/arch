// BOXP-1303: ブラウザの注文係を試すための HTTP の模擬店。127.0.0.1 だけで待ち受け、外へは接続しない。
// 仕様: vault の Projects/kohako-shopping-delegation/spec.md（決まり C・M9・例 28〜35）。店・品・金額・宛先・規約はすべて架空。
// 中身（価格・送料・規約・最終確認画面の 6 項目）は bff の模擬店（bff/src/shopping/mock-store.ts）と同じ値にする。
import { once } from 'node:events'
import { createServer, type IncomingMessage, type ServerResponse } from 'node:http'
import type { AddressInfo, Socket } from 'node:net'

export const TOILET_PAPER = 'tp-12'
export const SELLER = '模擬ストア'

const DEFAULT_TERMS = [
  '第1条 本サービスは、会員が自ら商品を選び注文するためのものです。',
  '第2条 会員は、ロボット、ツールその他の自動の手段により当サイトの情報を大量に取得してはなりません。',
  '第3条 注文の確定後の取り消しは、発送前に限り受け付けます。',
].join('\n')

type Product = { name: string; unitPrice: number; note: string }

type Refusal = '403' | '429' | '503' | 'captcha'

/** 申込のあとの振る舞い（例 29・35・39）。断りは、申込を受けたうえで返事だけを断りにする。 */
export type SubmitMode = 'complete' | 'drop' | 'other-page' | Refusal

const esc = (s: string) =>
  s.replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c] ?? c)

function page(title: string, body: string) {
  return `<!doctype html><html lang="ja"><head><meta charset="utf-8"><title>${esc(title)}</title></head><body>${body}</body></html>`
}

export async function startHttpMockStore() {
  const products = new Map<string, Product>([
    [TOILET_PAPER, { name: 'トイレットペーパー 12 ロール', unitPrice: 980, note: '' }],
    ['tissue-5', { name: 'ティッシュ 5 箱', unitPrice: 398, note: '' }],
  ])
  const state = {
    terms: DEFAULT_TERMS,
    shipping: 300,
    address: { alias: '自宅', hash: 'addr-hash-1' },
    refusing: null as null | Refusal,
    loginRequired: false,
    submitMode: 'complete' as SubmitMode,
    cart: [] as { sku: string; qty: number }[],
  }
  const log = {
    /** 届いた要求（メソッドと道）。 */
    requests: [] as string[],
    /** 断り始めてから届いた要求の数（例 34）。 */
    requestsWhileRefusing: 0,
    /** 申込（POST /checkout/submit）を受けた回数。送り直しも数える（例 29）。 */
    submits: 0,
    submitted: [] as { orderNo: string; card: string; idempotencyKey: string; total: number }[],
  }

  const lines = () =>
    state.cart.map(({ sku, qty }) => {
      const p = products.get(sku)
      if (!p) throw Error(`unknown sku ${sku}`)
      return { sku, name: p.name, qty, unitPrice: p.unitPrice }
    })
  const total = () => lines().reduce((s, l) => s + l.qty * l.unitPrice, 0) + state.shipping

  async function body(req: IncomingMessage) {
    const chunks: Buffer[] = []
    for await (const c of req) chunks.push(c as Buffer)
    return new URLSearchParams(Buffer.concat(chunks).toString('utf8'))
  }

  function send(res: ServerResponse, status: number, html: string) {
    res.writeHead(status, { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store' })
    res.end(html)
  }

  function redirect(res: ServerResponse, to: string) {
    res.writeHead(303, { location: to, 'cache-control': 'no-store' })
    res.end()
  }

  const loginPage = page(
    'ログイン',
    '<form id="login" method="post" action="/login"><input name="email"><input name="password" type="password"><button>ログイン</button></form>',
  )

  function refuse(res: ServerResponse, kind: Refusal) {
    if (kind === 'captcha')
      return send(res, 200, page('確認', '<form id="captcha"><p>ロボットではないことを確認してください</p></form>'))
    return send(res, Number(kind), page('エラー', `<p>${kind}</p>`))
  }

  /** 試験が止めている要求（例 36〜38）。skip 回は止めずに通す。 */
  let hold: { request: string; skip: number; wait: () => Promise<void> } | undefined

  async function handle(req: IncomingMessage, res: ServerResponse) {
    const url = new URL(req.url ?? '/', 'http://localhost')
    const path = url.pathname
    log.requests.push(`${req.method} ${path}`)
    if (hold?.request === `${req.method} ${path}` && hold.skip-- === 0) {
      const { wait } = hold
      hold = undefined
      await wait()
    }
    if (path === '/favicon.ico') return send(res, 404, '')
    if (state.refusing) {
      log.requestsWhileRefusing++
      return refuse(res, state.refusing)
    }
    const needsLogin = path.startsWith('/cart') || path.startsWith('/checkout')
    if (needsLogin && state.loginRequired) return redirect(res, '/login')

    if (req.method === 'GET' && path === '/login') return send(res, 200, loginPage)
    if (req.method === 'GET' && path === '/terms')
      return send(res, 200, page('利用規約', `<main id="terms"><pre>${esc(state.terms)}</pre></main>`))
    const productMatch = /^\/product\/([a-z0-9-]+)$/.exec(path)
    if (req.method === 'GET' && productMatch) {
      const p = products.get(productMatch[1])
      if (!p) return send(res, 404, page('なし', '<p>not found</p>'))
      return send(
        res,
        200,
        page(
          p.name,
          `<h1 id="name">${esc(p.name)}</h1><p id="price" data-yen="${p.unitPrice}">${p.unitPrice} 円</p>` +
            `<p id="note">${esc(p.note)}</p>` +
            `<form id="add" method="post" action="/cart/add"><input type="hidden" name="sku" value="${esc(productMatch[1])}">` +
            '<input name="qty" value="1"><button id="add-to-cart">カートに入れる</button></form>',
        ),
      )
    }
    if (req.method === 'GET' && path === '/cart') {
      const rows = lines()
        .map(
          (l, i) =>
            `<tr class="line" data-sku="${esc(l.sku)}" data-name="${esc(l.name)}" data-qty="${l.qty}" data-price="${l.unitPrice}">` +
            `<td>${esc(l.name)}</td><td>${l.qty}</td><td><form method="post" action="/cart/remove">` +
            `<input type="hidden" name="index" value="${i}"><button class="remove">削除</button></form></td></tr>`,
        )
        .join('')
      return send(res, 200, page('カート', `<table id="cart">${rows}</table>`))
    }
    if (req.method === 'POST' && path === '/cart/add') {
      const f = await body(req)
      const sku = f.get('sku') ?? ''
      const qty = Number(f.get('qty'))
      if (products.has(sku) && Number.isInteger(qty) && qty > 0) state.cart.push({ sku, qty })
      return redirect(res, '/cart')
    }
    if (req.method === 'POST' && path === '/cart/remove') {
      const i = Number((await body(req)).get('index'))
      if (Number.isInteger(i) && i >= 0 && i < state.cart.length) state.cart.splice(i, 1)
      return redirect(res, '/cart')
    }
    if (req.method === 'GET' && path === '/checkout') {
      const ls = lines()
        .map(
          (l) =>
            `<li class="line" data-sku="${esc(l.sku)}" data-name="${esc(l.name)}" data-qty="${l.qty}" data-price="${l.unitPrice}">${esc(l.name)} × ${l.qty}</li>`,
        )
        .join('')
      return send(
        res,
        200,
        page(
          '注文の確認',
          `<section id="final"><p id="seller">${esc(SELLER)}</p><ul id="lines">${ls}</ul>` +
            `<p id="total" data-yen="${total()}">${total()} 円</p>` +
            `<p id="address" data-alias="${esc(state.address.alias)}" data-hash="${esc(state.address.hash)}">${esc(state.address.alias)}</p>` +
            '<p id="payment">1 回限りのカード（偽 Link）</p><p id="delivery">12/21 着（架空）</p>' +
            '<p id="subscription" data-on="false">定期購入ではありません</p></section>' +
            '<form id="place" method="post" action="/checkout/submit"><input type="hidden" name="card" value="">' +
            '<input type="hidden" name="idempotencyKey" value=""><button id="place-order">注文を確定する</button></form>',
        ),
      )
    }
    if (req.method === 'POST' && path === '/checkout/submit') {
      const f = await body(req)
      log.submits++
      const orderNo = `MOCK-${String(log.submits).padStart(4, '0')}`
      log.submitted.push({
        orderNo,
        card: f.get('card') ?? '',
        idempotencyKey: f.get('idempotencyKey') ?? '',
        total: total(),
      })
      if (state.submitMode === 'drop') {
        // 返事をせずに接続を切る（例 29）。カートはそのまま（店の側で成立したかは分からない）。
        req.socket.destroy()
        return
      }
      state.cart = []
      if (state.submitMode === 'other-page') return redirect(res, '/cart')
      if (state.submitMode !== 'complete') return refuse(res, state.submitMode)
      return redirect(res, `/complete?order=${orderNo}`)
    }
    if (req.method === 'GET' && path === '/complete') {
      const order = url.searchParams.get('order') ?? ''
      return send(
        res,
        200,
        page('ご注文ありがとうございました', `<p>注文番号 <span id="order-no">${esc(order)}</span></p>`),
      )
    }
    return send(res, 404, page('なし', '<p>not found</p>'))
  }

  const sockets = new Set<Socket>()
  const server = createServer((req, res) => {
    handle(req, res).catch((e) => {
      if (!res.headersSent) send(res, 500, page('error', esc(String(e))))
    })
  })
  // 接続を使い回させる（例 29 は、使い回した接続の上の申込が切られる場面）。
  server.keepAliveTimeout = 60_000
  server.on('connection', (s) => {
    sockets.add(s)
    s.on('close', () => sockets.delete(s))
  })
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  const { port } = server.address() as AddressInfo

  return {
    origin: `http://127.0.0.1:${port}`,
    log,
    control: {
      setTerms: (text: string) => {
        state.terms = text
      },
      setShipping: (yen: number) => {
        state.shipping = yen
      },
      refuse: (kind: typeof state.refusing) => {
        state.refusing = kind
      },
      requireLogin: (on: boolean) => {
        state.loginRequired = on
      },
      setSubmitMode: (mode: SubmitMode) => {
        state.submitMode = mode
      },
      /** request（例: 'GET /checkout'）の返事を、skip 回通したあとで 1 度止める。中身は release のあとの店の値で作る。 */
      holdRequest(request: string, skip = 0) {
        let reached = () => {}
        let release = () => {}
        const reachedP = new Promise<void>((r) => {
          reached = r
        })
        const released = new Promise<void>((r) => {
          release = r
        })
        hold = {
          request,
          skip,
          wait: async () => {
            reached()
            await released
          },
        }
        return { reached: reachedP, release: () => release() }
      },
      setProductNote: (sku: string, note: string) => {
        const p = products.get(sku)
        if (p) p.note = note
      },
      cart: () => state.cart.map((l) => ({ ...l })),
    },
    async close() {
      for (const s of sockets) s.destroy()
      server.close()
      await once(server, 'close')
    },
  }
}

export type HttpMockStore = Awaited<ReturnType<typeof startHttpMockStore>>
