// BOXP-1296（BOXP-1303 で台帳を非同期にした後も同じ並びで照合する）: 模擬店の「店の確認」と「注文の承認」の実装を、Lean のモデル
// （contract/shopping-model/ShoppingModel.lean）が出した操作の並び（cases.txt.gz）と照合する。
// 期待値はモデルの出力から取る。実装を読んで写さない。店・品・金額・宛先はすべて架空。
import { readFileSync } from 'node:fs'
import { gunzipSync } from 'node:zlib'
import { expect, it } from 'vitest'
import { createFakeLink, createShoppingLedger, memoryStorage, type ShoppingLedger } from './ledger.js'
import { createMockStore, TOILET_PAPER } from './mock-store.js'

const NOW = Date.parse('2026-12-18T04:00:00Z')

function setup() {
  const clock = { now: NOW }
  const storage = memoryStorage()
  const store = createMockStore()
  const link = createFakeLink()
  const make = () => createShoppingLedger({ store, link, storage, now: () => clock.now })
  return { clock, store, link, make }
}

/**
 * 並びの記号（モデルの events と同じ）: Ck=本人が段 1〜k の店の確認を承認、W=取り消し、D=コハコが品を頼む、
 * A=本人が今の内容を承認、R=断る、X=注文係の確定の手順、P=模擬店の送料が変わる、T=規約が変わる、B=模擬店が 403 を返す、
 * K=次の申込のあと切れる、E=11 分たつ、S=停止、O=停止を解く、Q=台帳の再起動、Y/Z=結果不明に「成立」/「不成立」。
 * 1 行: `並び 各操作の結果 店の確認 注文案 カート数 申込数 停止`。
 */
async function replay(seq: string) {
  const s = setup()
  let ledger: ShoppingLedger = s.make()
  let terms = 0
  let shipping = 300
  const got: string[] = []
  for (const ev of seq.split('.')) {
    let r = 'ok'
    if (ev.startsWith('C')) r = (await ledger.confirmStore({ stages: Number(ev.slice(1)) })).status
    else if (ev === 'W') r = (await ledger.withdrawStore()).status
    else if (ev === 'D') r = (await ledger.kohako.requestOrder({ sku: TOILET_PAPER, qty: 1 })).status
    else if (ev === 'A')
      r = (await ledger.approve(TOILET_PAPER, ledger.approvalScreen(TOILET_PAPER)?.fingerprint ?? 'none')).status
    else if (ev === 'R') r = (await ledger.reject(TOILET_PAPER)).status
    else if (ev === 'X') r = (await ledger.commit(TOILET_PAPER)).status
    else if (ev === 'P') {
      shipping += 100
      s.store.control.setShipping(shipping)
    } else if (ev === 'T') {
      terms++
      s.store.control.setTerms(`${s.store.control.termsText()}\n第${terms}版で改定`)
    } else if (ev === 'B') s.store.control.refuse('403')
    else if (ev === 'K') s.store.control.dropAfterNextSubmit()
    else if (ev === 'E') s.clock.now += 11 * 60_000
    else if (ev === 'S') ledger.stop()
    else if (ev === 'O') ledger.resume()
    else if (ev === 'Q') ledger = s.make()
    else if (ev === 'Y' || ev === 'Z') r = (await ledger.resolveUnknown(TOILET_PAPER, ev === 'Y')).status
    else throw Error(`unknown event ${ev}`)
    got.push(r)
  }
  const snap = ledger.snapshot()
  return [
    got.join('.'),
    snap.storeCheck,
    snap.orders[TOILET_PAPER] ?? '-',
    String(s.store.log.carts),
    String(s.store.log.submits),
    snap.stopped ? '1' : '0',
  ].join(' ')
}

it('モデルの並び（contract/shopping-model/cases.txt.gz）と結果・状態が一致する', async () => {
  const lines = gunzipSync(readFileSync(new URL('../../contract/shopping-model/cases.txt.gz', import.meta.url)))
    .toString('utf8')
    .trim()
    .split('\n')
  expect(lines).toHaveLength(117324)
  const mismatches: string[] = []
  for (const line of lines) {
    const [seq, ...expected] = line.split(' ')
    const actual = await replay(seq)
    if (actual !== expected.join(' ')) mismatches.push(`${seq}\n  model: ${expected.join(' ')}\n  impl:  ${actual}`)
    if (mismatches.length >= 5) break
  }
  expect(mismatches).toEqual([])
}, 300_000)
