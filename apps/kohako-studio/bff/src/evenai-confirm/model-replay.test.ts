// BOXP-1302: Even AI からの「声の確認」の門の実装を、Lean のモデル
// （contract/evenai-confirm-model/EvenaiConfirmModel.lean）が出した操作の並び（cases.txt.gz）と照合する。
// 期待値はモデルの出力から取る。実装を読んで写さない。依頼・実行内容はすべて架空。
import { readFileSync } from 'node:fs'
import { gunzipSync } from 'node:zlib'
import { expect, it } from 'vitest'
import { createEvenConfirmGate, type EvenConfirmGate, memoryStorage } from './gate.js'
import { createMockHome } from './mock-home.js'

const NOW = Date.parse('2026-12-18T04:00:00Z')

/**
 * 並びの記号（モデルの events と同じ）: N=門を有効にして入れ直す、F=無効にして入れ直す、Q=再起動、
 * A1=Even の依頼が承認を求める（眼鏡に出せる）、A0=同（出せない: 実行内容に改行）、G=承認待ちが消える、
 * K=「承認＋最後に出た番号」、B=「承認＋違う番号」、D=「拒否」、T=その他の発言、H/J=家の画面で許可/拒否、
 * E=3 分 1 秒たつ、R/U=別の会話の許可済み操作が始まる/終わる。
 * 1 行: `並び 各操作の結果 スイッチ 番号 承認待ち 排他 許可数 拒否数 家へ送った発言数`。
 */
async function replay(seq: string) {
  const clock = { now: NOW }
  const storage = memoryStorage()
  const mock = createMockHome({ now: () => clock.now })
  let issued = 0
  let enabled = false
  const make = (): EvenConfirmGate =>
    createEvenConfirmGate({
      home: mock.home,
      storage,
      enabled,
      now: () => clock.now,
      newCode: () => String(++issued).padStart(4, '0'),
      log: () => undefined,
    })
  let gate = make()
  const say = async (text: string) => {
    const r = await gate.onUtterance(text)
    return r.status === 'forward' ? (mock.home.send(text) === 'accepted' ? 'forwarded' : 'busy') : r.status
  }
  const got: string[] = []
  for (const ev of seq.split('.')) {
    let r = 'ok'
    if (ev === 'N' || ev === 'F') {
      enabled = ev === 'N'
      gate = make()
    } else if (ev === 'Q') gate = make()
    else if (ev === 'A1' || ev === 'A0') {
      const approval = mock.control.raise(ev === 'A0' ? { command: 'echo a\nrm -rf /tmp/x' } : {})
      r = approval ? (await gate.onApproval(approval, { waiting: true })).status : 'ignored'
    } else if (ev === 'G') mock.control.gone()
    else if (ev === 'K') r = await say(`承認 ${issued ? String(issued).padStart(4, '0') : '0000'}`)
    else if (ev === 'B') r = await say('承認 9999')
    else if (ev === 'D') r = await say('拒否')
    else if (ev === 'T') r = await say('いま何時？')
    else if (ev === 'H') r = mock.control.ownerApprove('once')
    else if (ev === 'J') r = mock.control.ownerApprove('deny')
    else if (ev === 'E') clock.now += 181_000
    else if (ev === 'R') mock.control.otherRunning(true)
    else if (ev === 'U') mock.control.otherRunning(false)
    else throw Error(`unknown event ${ev}`)
    got.push(r)
  }
  const snap = await gate.snapshot()
  return [
    got.join('.'),
    snap.enabled ? '1' : '0',
    snap.code,
    mock.home.evenPending() ? '1' : '0',
    mock.control.isOtherRunning() ? '1' : '0',
    String(mock.log.onces),
    String(mock.log.denies),
    String(mock.log.forwards),
  ].join(' ')
}

it('モデルの並び（contract/evenai-confirm-model/cases.txt.gz）と結果・状態が一致する', async () => {
  const lines = gunzipSync(readFileSync(new URL('../../contract/evenai-confirm-model/cases.txt.gz', import.meta.url)))
    .toString('utf8')
    .trim()
    .split('\n')
  expect(lines).toHaveLength(108480)
  const mismatches: string[] = []
  for (const line of lines) {
    const [seq, ...expected] = line.split(' ')
    const actual = await replay(seq)
    if (actual !== expected.join(' ')) mismatches.push(`${seq}\n  model: ${expected.join(' ')}\n  impl:  ${actual}`)
    if (mismatches.length >= 5) break
  }
  expect(mismatches).toEqual([])
}, 300_000)
