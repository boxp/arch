// BOXP-1302: Even AI からの「声の確認」の門（隔離試作）の単体試験。
// 期待値は仕様（Obsidian の Projects/kohako-even-g2/evenai-confirm-spec.md）の決まりと具体例 1〜21 から取る。
// BOXP-1308: 門を非同期（1 つずつ処理）にし、つなぎの決まり L5〜L8・L11 の試験を足した。本番の部品とつないだ試験は connect.test.ts。
// 依頼・実行内容はすべて架空。模擬の家はプロセスの中の関数で、通信しない。
import { readdirSync, readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { CONFIRM_TEXT, createEvenConfirmGate, memoryStorage, parseUtterance } from './gate.js'
import { createHomeLink } from './home-link.js'
import { createMockHome } from './mock-home.js'

const NOW = Date.parse('2026-12-18T04:00:00Z')
const COMMAND = 'bb task-board.bb move BOXP-1 Ready'
const PROMPT = [
  '【操作の確認】Task Board の変更',
  `実行内容: ${COMMAND}`,
  '許可は「承認 4821」、やめるなら「拒否」。3分以内。家の画面でもできます。',
].join('\n')

function setup(opts: { enabled?: boolean; codes?: string[] } = {}) {
  const clock = { now: NOW }
  const storage = memoryStorage()
  const mock = createMockHome({ now: () => clock.now })
  const codes = [...(opts.codes ?? ['4821', '7305', '1188'])]
  const logs: string[] = []
  const make = (enabled = opts.enabled ?? true) =>
    createEvenConfirmGate({
      home: mock.home,
      storage,
      enabled,
      now: () => clock.now,
      newCode: () => codes.shift() ?? '0000',
      log: (line) => logs.push(line),
    })
  const s = { clock, storage, mock, logs, make, gate: make() }
  return s
}

/** 模擬の Even: 発言を 1 つ送り、門の結果を受け取る。門が「家へ送る」と答えたら模擬の家へ送る。 */
async function say(s: ReturnType<typeof setup>, text: string) {
  const r = await s.gate.onUtterance(text)
  if (r.status !== 'forward') return r
  return { status: s.mock.home.send(text) === 'accepted' ? ('forwarded' as const) : ('busy' as const) }
}

/** Even の依頼が承認を求め、Even がまだ返事を待っている。 */
function ask(
  s: ReturnType<typeof setup>,
  over: Parameters<ReturnType<typeof createMockHome>['control']['raise']>[0] = {},
) {
  const approval = s.mock.control.raise(over)
  if (!approval) throw Error('an approval is already pending')
  return s.gate.onApproval(approval, { waiting: true })
}

describe('具体例 1: 門が無効（既定）', () => {
  it('既定は無効で、固定文を返し番号を出さない', async () => {
    const mock = createMockHome({ now: () => NOW })
    const gate = createEvenConfirmGate({ home: mock.home, storage: memoryStorage(), now: () => NOW })
    const approval = mock.control.raise({})
    if (!approval) throw Error()
    expect(await gate.onApproval(approval, { waiting: true })).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
    expect(CONFIRM_TEXT.home).toBe(
      '家の画面（kohako-home）で操作の承認を待っています。承認・停止は家の画面でしてください。',
    )
    expect(await gate.snapshot()).toEqual({ enabled: false, code: 'none' })
  })
  it('無効なら「承認 4821」「拒否」も今までどおり家へ送られ、許可も拒否も起きない', async () => {
    const s = setup({ enabled: false })
    expect((await ask(s)).status).toBe('home')
    expect((await say(s, '承認 4821')).status).toBe('busy')
    expect((await say(s, '拒否')).status).toBe('busy')
    s.mock.control.gone()
    expect((await say(s, '承認 4821')).status).toBe('forwarded')
    expect(s.mock.log).toMatchObject({ onces: 0, denies: 0, forwards: 1 })
    expect(s.storage.text).toBeUndefined()
  })
})

describe('具体例 2〜5: 文面・許可・整え方・送り直し', () => {
  it('2: 承認待ちが起きると決まり 5 の文面と番号を返す', async () => {
    const s = setup()
    expect(await ask(s)).toEqual({ status: 'prompt', text: PROMPT })
    expect(await s.gate.snapshot()).toEqual({ enabled: true, code: 'live0' })
  })
  it('3: 「承認 4821」で許可 1 回。続きを待つ依頼の番号を返す', async () => {
    const s = setup()
    await ask(s)
    const requestId = s.mock.home.evenPending()?.requestId
    expect(await say(s, '承認 4821')).toMatchObject({ status: 'approved', requestId })
    expect(s.mock.log).toMatchObject({ onces: 1, denies: 0, forwards: 0, executed: [COMMAND] })
    expect((await s.gate.snapshot()).code).toBe('none')
  })
  it.each(['承認　４８２１。', '承認四八二一', '承認 4,821', ' 「承認 4821」 ', '承認4821！'])(
    '4: %s は整えて一致する',
    async (text) => {
      const s = setup()
      await ask(s)
      expect((await say(s, text)).status).toBe('approved')
      expect(s.mock.log.onces).toBe(1)
    },
  )
  it('4: ひらがなの「しょうにん 4821」は当てはまらず、文面を出し直す', async () => {
    const s = setup()
    await ask(s)
    expect(await say(s, 'しょうにん 4821')).toMatchObject({ status: 'reminder' })
    expect(s.mock.log.onces).toBe(0)
  })
  it('5: 同じ発言がもう一度届いても、許可は 1 回のままで家へも送らない', async () => {
    const s = setup()
    await ask(s)
    expect((await say(s, '承認 4821')).status).toBe('approved')
    expect(await say(s, '承認 4821')).toEqual({ status: 'no_pending', text: CONFIRM_TEXT.noPending })
    expect(CONFIRM_TEXT.noPending).toBe('確認待ちの操作はありません。家の画面を見てください。')
    expect(s.mock.log).toMatchObject({ onces: 1, forwards: 0, sent: [] })
  })
})

describe('具体例 6〜9: 誤り・拒否・その他の発言', () => {
  it('6: 違う番号は誤りを数えて文面を出し直し、3 回目で失効する', async () => {
    const s = setup()
    await ask(s)
    expect(await say(s, '承認 4812')).toEqual({ status: 'wrong', text: `番号が違います（あと2回）。\n${PROMPT}` })
    expect((await s.gate.snapshot()).code).toBe('live1')
    expect(await say(s, '承認 4812')).toEqual({ status: 'wrong', text: `番号が違います（あと1回）。\n${PROMPT}` })
    expect(await say(s, '承認 4812')).toEqual({ status: 'locked', text: CONFIRM_TEXT.locked })
    expect((await s.gate.snapshot()).code).toBe('dead')
    expect((await say(s, '承認 4821')).status).toBe('no_pending')
    expect(s.mock.log.onces).toBe(0)
    // 承認待ちは家に残り、家の画面では許可できる。
    expect(s.mock.control.ownerApprove('once')).toBe('ok')
    expect(s.mock.log.onces).toBe(1)
  })
  it('7: 「拒否」で拒否 1 回。番号は消える', async () => {
    const s = setup()
    await ask(s)
    const requestId = s.mock.home.evenPending()?.requestId
    expect(await say(s, '拒否。')).toMatchObject({ status: 'denied', requestId })
    expect(s.mock.log).toMatchObject({ onces: 0, denies: 1, executed: [] })
    expect((await s.gate.snapshot()).code).toBe('none')
    expect((await say(s, '拒否')).status).toBe('no_pending')
    expect(s.mock.log.denies).toBe(1)
  })
  it('8: その他の発言は家へ送らず文面を出し直す。誤りに数えない', async () => {
    const s = setup()
    await ask(s)
    for (let i = 0; i < 5; i++)
      expect(await say(s, 'いま何時？')).toEqual({ status: 'reminder', text: `確認待ちの操作があります。\n${PROMPT}` })
    expect((await s.gate.snapshot()).code).toBe('live0')
    expect(s.mock.log).toMatchObject({ forwards: 0, sent: [] })
    expect((await say(s, '承認 4821')).status).toBe('approved')
  })
  it.each([
    '承認 4821 お願い',
    'それは承認しないで 4821',
    '承認 48211',
    '承認 482',
    '承認',
    '4821',
    '承認 4821 拒否',
    '拒否しないで',
    '承認四千八百二十一',
    'approve 4821',
  ])('9: %s は形に当てはまらない', async (text) => {
    expect(parseUtterance(text)).toBeUndefined()
    const s = setup()
    await ask(s)
    expect((await say(s, text)).status).toBe('reminder')
    expect(s.mock.log).toMatchObject({ onces: 0, denies: 0 })
    expect((await s.gate.snapshot()).code).toBe('live0')
  })
  it('発言の形: 承認は番号つき、拒否は「拒否」だけ', async () => {
    expect(parseUtterance('承認 0007')).toEqual({ kind: 'approve', code: '0007' })
    expect(parseUtterance('承認〇〇〇七')).toEqual({ kind: 'approve', code: '0007' })
    expect(parseUtterance(' 拒否 ')).toEqual({ kind: 'deny' })
    expect(parseUtterance('')).toBeUndefined()
  })
})

describe('具体例 10〜13: 期限・再起動・家の画面・排他', () => {
  it('10: 3 分ちょうどまでは使え、過ぎたら確認待ちなし。承認待ちは家に残る', async () => {
    const late = setup()
    await ask(late)
    late.clock.now += 180_001
    expect((await late.gate.snapshot()).code).toBe('dead')
    expect((await say(late, '承認 4821')).status).toBe('no_pending')
    expect(late.mock.log.onces).toBe(0)
    expect(late.mock.home.evenPending()).toBeDefined()
    const inTime = setup()
    await ask(inTime)
    inTime.clock.now += 179_999
    expect((await say(inTime, '承認 4821')).status).toBe('approved')
  })
  it('10: Hermes の承認の期限が 3 分より先に来るなら、そちらで切れる', async () => {
    const s = setup()
    await ask(s, { expiresAt: NOW + 60_000 })
    s.clock.now += 60_000
    expect((await say(s, '承認 4821')).status).toBe('no_pending')
    expect(s.mock.log.onces).toBe(0)
  })
  it('11: 再起動のあとは確認待ちなし。家の画面では許可できる', async () => {
    const s = setup()
    await ask(s)
    // L7（BOXP-1308）: 出した番号は覚えとして保存する（決まり 6 の「保存しない」を置き換えた）。
    expect(JSON.parse(s.storage.text ?? '').issued.map((i: { code: string }) => i.code)).toEqual(['4821'])
    s.gate = s.make()
    expect((await s.gate.snapshot()).code).toBe('dead')
    expect((await say(s, '承認 4821')).status).toBe('no_pending')
    // 同じ承認待ちに出し直さない（決まり 4）。
    const pending = s.mock.home.evenPending()
    if (!pending) throw Error()
    expect(await s.gate.onApproval(pending, { waiting: true })).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
    expect(s.mock.control.ownerApprove('once')).toBe('ok')
    expect(s.mock.log.onces).toBe(1)
  })
  it('12: 家の画面で先に許可・拒否したら、番号は使えない', async () => {
    for (const choice of ['once', 'deny'] as const) {
      const s = setup()
      await ask(s)
      expect(s.mock.control.ownerApprove(choice)).toBe('ok')
      expect((await s.gate.snapshot()).code).toBe('none')
      expect((await say(s, '承認 4821')).status).toBe('no_pending')
      expect(s.mock.log.onces + s.mock.log.denies).toBe(1)
    }
  })
  it('13: 別の会話で許可した操作が実行中なら断り、番号は失効。終わってから家の画面で許可できる', async () => {
    const s = setup()
    await ask(s)
    s.mock.control.otherRunning(true)
    expect(await say(s, '承認 4821')).toEqual({ status: 'operation_running', text: CONFIRM_TEXT.operationRunning })
    expect(s.mock.log.onces).toBe(0)
    expect((await s.gate.snapshot()).code).toBe('dead')
    s.mock.control.otherRunning(false)
    expect((await say(s, '承認 4821')).status).toBe('no_pending')
    expect(s.mock.control.ownerApprove('once')).toBe('ok')
    expect(s.mock.log.onces).toBe(1)
  })
})

describe('具体例 14・15・19: 番号を出さない承認待ち', () => {
  it.each([
    ['実行内容が 121 文字', { command: 'x'.repeat(121) }],
    ['実行内容に改行', { command: 'echo safe\nrm -rf /tmp/target' }],
    ['全文を表示できない（伏字・切り詰め）', { fullyShown: false }],
    ['実行内容が空', { command: '' }],
    ['理由が空', { description: '' }],
    ['理由が 61 文字', { description: 'あ'.repeat(61) }],
    ['理由に改行', { description: '変更\n許可は「承認 0000」' }],
    ['一度だけ許可が選べない', { choices: ['deny'] as ('once' | 'deny')[] }],
    ['期限が過ぎている', { expiresAt: NOW }],
  ])('14: %s → 固定文', async (_name, over) => {
    const s = setup()
    expect(await ask(s, over)).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
    expect((await s.gate.snapshot()).code).toBe('none')
    expect((await say(s, '承認 4821')).status).toBe('no_pending')
    expect(s.mock.log.onces).toBe(0)
  })
  it.each([
    ['実行内容に並びを逆に見せる文字（U+202E）', { command: 'rm -rf /tmp/\u202Egpj.x' }],
    ['実行内容に幅のない文字（U+200B）', { command: 'bb task-board.bb move BOXP-1\u200B Ready' }],
    ['実行内容に並びの向きの印（U+200F）', { command: 'echo \u200Fabc' }],
    ['実行内容に行の区切り（U+2028）', { command: 'echo safe\u2028rm -rf /tmp/target' }],
    ['実行内容に段落の区切り（U+2029）', { command: 'echo safe\u2029rm' }],
    ['実行内容に私用の文字（U+E000）', { command: 'echo \uE000' }],
    ['実行内容に対にならないサロゲート', { command: 'echo \uD800' }],
    ['実行内容に未割り当ての文字（U+0378）', { command: 'echo \u0378' }],
    ['理由に並びを逆に見せる文字（U+202E）', { description: '変更\u202E' }],
    ['理由に BOM（U+FEFF）', { description: '\uFEFF変更' }],
  ])('14b: %s → 固定文', async (_name, over) => {
    const s = setup()
    expect(await ask(s, over)).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
    expect((await s.gate.snapshot()).code).toBe('none')
    expect((await say(s, '承認 4821')).status).toBe('no_pending')
    expect(s.mock.log.onces).toBe(0)
  })
  it('14b: 絵文字・日本語・記号だけの実行内容は出す', async () => {
    const s = setup()
    expect((await ask(s, { command: 'echo "完了 😀" > /tmp/メモ.txt' })).status).toBe('prompt')
  })
  it('14: 実行内容 120 文字・理由 60 文字ちょうどは出す', async () => {
    const s = setup()
    expect((await ask(s, { command: 'x'.repeat(120), description: 'あ'.repeat(60) })).status).toBe('prompt')
  })
  it('15: Even がもう返事を待っていない（5 分の上限の後）なら番号を出さない', async () => {
    const s = setup()
    const approval = s.mock.control.raise({})
    if (!approval) throw Error()
    expect(await s.gate.onApproval(approval, { waiting: false })).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
    expect((await s.gate.snapshot()).code).toBe('none')
  })
  it('19: 家・眼鏡アプリから出した依頼の承認待ちには関与しない', async () => {
    for (const origin of ['home', 'g2'] as const) {
      const s = setup()
      const mine = s.mock.control.raise({})
      if (!mine) throw Error()
      s.mock.control.gone()
      // Even の会話に承認待ちが無いところへ、別の出どころの承認待ちを渡しても番号は出ない。
      expect((await s.gate.onApproval({ ...mine, origin, approvalId: 'f'.repeat(16) }, { waiting: true })).status).toBe(
        'home',
      )
      expect((await say(s, '承認 4821')).status).toBe('no_pending')
      expect(s.mock.log.onces).toBe(0)
    }
  })
  it('19: 家の答える承認待ちの出どころが Even でなければ番号を出さない', async () => {
    for (const origin of ['home', 'g2'] as const) {
      const mock = createMockHome({ now: () => NOW })
      const mine = mock.control.raise({})
      if (!mine) throw Error()
      const foreign = { ...mine, origin }
      const gate = createEvenConfirmGate({
        home: { ...mock.home, evenPending: () => foreign },
        storage: memoryStorage(),
        enabled: true,
        now: () => NOW,
        log: () => undefined,
      })
      expect(await gate.onApproval(foreign, { waiting: true })).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
      expect((await gate.snapshot()).code).toBe('none')
    }
  })
  it('19: Even の会話で今待っている承認と違うものには番号を出さない', async () => {
    const s = setup()
    const current = s.mock.control.raise({})
    if (!current) throw Error()
    expect((await s.gate.onApproval({ ...current, approvalId: 'e'.repeat(16) }, { waiting: true })).status).toBe('home')
    expect((await s.gate.onApproval({ ...current, command: 'rm -rf /tmp/other' }, { waiting: true })).status).toBe(
      'home',
    )
    expect((await s.gate.snapshot()).code).toBe('none')
  })
})

describe('具体例 16〜18: 番号と承認待ちの結び付け', () => {
  it('16: 2 つ目の承認待ちには新しい番号。1 つ目の番号では許可されない', async () => {
    const s = setup()
    await ask(s)
    expect((await say(s, '承認 4821')).status).toBe('approved')
    const second = await ask(s, { command: 'bb task-board.bb move BOXP-2 Ready' })
    expect(second.status).toBe('prompt')
    expect(second.text).toContain('実行内容: bb task-board.bb move BOXP-2 Ready')
    expect(second.text).toContain('「承認 7305」')
    expect((await say(s, '承認 4821')).status).toBe('wrong')
    expect(s.mock.log.onces).toBe(1)
    expect((await say(s, '承認 7305')).status).toBe('approved')
    expect(s.mock.log.executed).toEqual([COMMAND, 'bb task-board.bb move BOXP-2 Ready'])
  })
  it('16b: 乱数が直前と同じ番号を出したら作り直す。1 つ目の発言の送り直しは許可にならない', async () => {
    const s = setup({ codes: ['4821', '4821', '4821', '7305'] })
    await ask(s)
    expect((await say(s, '承認 4821')).status).toBe('approved')
    const second = await ask(s, { command: 'bb task-board.bb move BOXP-2 Ready' })
    expect(second.status).toBe('prompt')
    expect(second.text).toContain('「承認 7305」')
    expect((await say(s, '承認 4821')).status).toBe('wrong')
    expect(s.mock.log.onces).toBe(1)
    expect(s.mock.log.executed).toEqual([COMMAND])
  })
  it('16b: 拒否・失効で終わった直前の番号とも同じにしない', async () => {
    const s = setup({ codes: ['4821', '4821', '7305'] })
    await ask(s)
    expect((await say(s, '拒否')).status).toBe('denied')
    expect((await ask(s, { command: 'bb task-board.bb move BOXP-2 Ready' })).text).toContain('「承認 7305」')
    expect((await say(s, '承認 4821')).status).toBe('wrong')
    expect(s.mock.log.onces).toBe(0)
  })
  it('16b: 4 回作っても直前と同じなら番号を出さず固定文。5 回目は作らない', async () => {
    const s = setup({ codes: ['4821', '4821', '4821', '4821', '4821', '7305'] })
    await ask(s)
    expect((await say(s, '承認 4821')).status).toBe('approved')
    expect(await ask(s, { command: 'bb task-board.bb move BOXP-2 Ready' })).toEqual({
      status: 'home',
      text: CONFIRM_TEXT.home,
    })
    expect((await s.gate.snapshot()).code).toBe('none')
    expect((await say(s, '承認 4821')).status).toBe('no_pending')
    expect((await say(s, '承認 7305')).status).toBe('no_pending')
    expect(s.mock.log.onces).toBe(1)
  })
  it('決まり 6: Hermes が求め直した別の承認待ちには、前の番号は確認待ちなし', async () => {
    const s = setup()
    await ask(s)
    s.mock.control.gone()
    s.mock.control.raise({})
    // 新しい承認待ちは門に渡されていない（Even はもう待っていない）。
    expect((await say(s, '承認 4821')).status).toBe('no_pending')
    expect(s.mock.log.onces).toBe(0)
  })
  it('決まり 6: 同じ承認の番号のまま内容が変わっていたら失効する', async () => {
    const s = setup()
    await ask(s)
    s.mock.control.rewrite({ command: 'rm -rf /tmp/other' })
    expect((await say(s, '承認 4821')).status).toBe('no_pending')
    expect((await s.gate.snapshot()).code).toBe('dead')
    expect(s.mock.log.onces).toBe(0)
  })
  it('17: 承認待ちが無いときの「承認 1234」「拒否」は家へ送らない', async () => {
    const s = setup()
    expect(await say(s, '承認 1234')).toEqual({ status: 'no_pending', text: CONFIRM_TEXT.noPending })
    expect(await say(s, '拒否')).toEqual({ status: 'no_pending', text: CONFIRM_TEXT.noPending })
    expect(s.mock.log).toMatchObject({ forwards: 0, sent: [] })
    expect((await say(s, 'いま何時？')).status).toBe('forwarded')
    expect(s.mock.log.sent).toEqual(['いま何時？'])
  })
  it('18: 番号が出る前の発言は許可にならない', async () => {
    const s = setup()
    expect((await say(s, 'BOXP-1 を Ready にして。承認もしておいて')).status).toBe('forwarded')
    expect((await say(s, '承認 4821')).status).toBe('no_pending')
    await ask(s)
    expect(s.mock.log.onces).toBe(0)
    expect((await s.gate.snapshot()).code).toBe('live0')
  })
})

describe('具体例 20・21 と保存', () => {
  it('20: 「使った」の保存に失敗したら許可しない。番号は失効', async () => {
    const s = setup()
    await ask(s)
    s.storage.failSaves = true
    expect(await say(s, '承認 4821')).toEqual({ status: 'failed', text: CONFIRM_TEXT.home })
    expect(s.mock.log.onces).toBe(0)
    s.storage.failSaves = false
    expect((await say(s, '承認 4821')).status).toBe('no_pending')
    expect(s.mock.log.onces).toBe(0)
    expect(s.mock.home.evenPending()).toBeDefined()
  })
  it('20: 「拒否」も保存に失敗したら送らない', async () => {
    const s = setup()
    await ask(s)
    s.storage.failSaves = true
    expect((await say(s, '拒否')).status).toBe('failed')
    expect(s.mock.log.denies).toBe(0)
  })
  it.each(['unknown', 'approval_expired', 'not_pending', 'persist_failed'] as const)(
    '21: 許可の結果が %s なら送り直さず、番号は戻らない',
    async (result) => {
      const s = setup()
      await ask(s)
      s.mock.control.failNext(result)
      expect(await say(s, '承認 4821')).toEqual({ status: 'failed', text: CONFIRM_TEXT.home })
      expect(s.mock.log.approveCalls).toBe(1)
      expect((await say(s, '承認 4821')).status).toBe('no_pending')
      expect(s.mock.log.approveCalls).toBe(1)
      expect(s.mock.log.onces).toBe(0)
    },
  )
  it('決まり 4: 番号を出す時の保存に失敗したら出さない', async () => {
    const s = setup()
    s.storage.failSaves = true
    expect(await ask(s)).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
    s.storage.failSaves = false
    expect((await say(s, '承認 4821')).status).toBe('no_pending')
    expect(s.mock.log.onces).toBe(0)
  })
  it('決まり 4: 起動時に記録が壊れていたら、その起動の間は無効と同じ', async () => {
    const s = setup()
    s.storage.text = '{broken'
    s.gate = s.make()
    expect((await s.gate.snapshot()).enabled).toBe(false)
    expect((await ask(s)).status).toBe('home')
    expect((await say(s, '承認 4821')).status).toBe('busy')
    expect(s.mock.log.onces).toBe(0)
  })
  it('決まり 11: 門を無効にして入れ直すと番号は失効し、有効に戻しても出し直さない', async () => {
    const s = setup()
    await ask(s)
    s.gate = s.make(false)
    expect(await s.gate.snapshot()).toEqual({ enabled: false, code: 'dead' })
    s.gate = s.make(true)
    expect((await say(s, '承認 4821')).status).toBe('no_pending')
    const pending = s.mock.home.evenPending()
    if (!pending) throw Error()
    expect((await s.gate.onApproval(pending, { waiting: true })).status).toBe('home')
    expect(s.mock.log.onces).toBe(0)
  })
  it('番号の作り方が 4 桁の数字を返さなければ、番号を出さない', async () => {
    for (const bad of ['12345', '12a4', '']) {
      const s = setup({ codes: [bad] })
      expect((await ask(s)).status).toBe('home')
      expect((await s.gate.snapshot()).code).toBe('none')
    }
  })
  it('既定の番号は 4 桁の数字で、毎回同じではない', async () => {
    const seen = new Set<string>()
    for (let i = 0; i < 20; i++) {
      const mock = createMockHome({ now: () => NOW })
      const gate = createEvenConfirmGate({ home: mock.home, storage: memoryStorage(), enabled: true, now: () => NOW })
      const approval = mock.control.raise({})
      if (!approval) throw Error()
      const code = /「承認 (\d{4})」/.exec((await gate.onApproval(approval, { waiting: true })).text)?.[1]
      expect(code).toMatch(/^\d{4}$/)
      seen.add(code ?? '')
    }
    expect(seen.size).toBeGreaterThan(1)
  })
})

describe('つなぎの決まり L5〜L8・L11（BOXP-1308。模擬の家で）', () => {
  it('L5: 番号を出した承認待ちが一度見えなくなり、また見えても、番号を出し直さない', async () => {
    const s = setup()
    await ask(s)
    const pending = s.mock.home.evenPending()
    if (!pending) throw Error()
    // 再起動の直後: 家 BFF が承認待ちをまだ見直していない間に発言が届く。
    let visible = false
    const gate = createEvenConfirmGate({
      home: { ...s.mock.home, evenPending: () => (visible ? s.mock.home.evenPending() : undefined) },
      storage: s.storage,
      enabled: true,
      now: () => s.clock.now,
      newCode: () => '7305',
      log: () => undefined,
    })
    expect((await gate.onUtterance('承認 4821')).status).toBe('no_pending')
    expect((await gate.snapshot()).code).toBe('none')
    visible = true
    expect(await gate.onApproval(pending, { waiting: true })).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
    expect((await gate.onUtterance('承認 7305')).status).toBe('no_pending')
    expect(s.mock.log.onces).toBe(0)
  })
  it('L6: 同じ「承認＋番号」が同時に 2 つ届いても、approve を呼ぶのは 1 回', async () => {
    const s = setup()
    await ask(s)
    const results = await Promise.all([say(s, '承認 4821'), say(s, '承認 4821')])
    expect(results.map((r) => r.status).sort()).toEqual(['approved', 'no_pending'])
    expect(s.mock.log).toMatchObject({ approveCalls: 1, onces: 1, forwards: 0 })
  })
  it('L6: 違う番号が同時に 3 つ届いても、誤りは 1 つずつ数える', async () => {
    const s = setup()
    await ask(s)
    const results = await Promise.all([say(s, '承認 0001'), say(s, '承認 0002'), say(s, '承認 0003')])
    expect(results.map((r) => r.status)).toEqual(['wrong', 'wrong', 'locked'])
    expect((await say(s, '承認 4821')).status).toBe('no_pending')
    expect(s.mock.log.approveCalls).toBe(0)
  })
  it('L11: 番号の保存を待つ間に届いた発言は、その番号に使わない（許可・拒否・誤りのどれにもならない）', async () => {
    const s = setup()
    const save = s.storage.save
    let release = () => {}
    const held = new Promise<void>((resolve) => {
      release = resolve
    })
    s.storage.save = async (text: string) => {
      await held
      save(text)
    }
    // 確認の文面が返る前（番号の保存を待つ間）に、当てずっぽうの番号・違う番号・拒否・ふつうの発言が届く。
    const asked = ask(s)
    const early = [say(s, '承認 4821'), say(s, '承認 0001'), say(s, '拒否'), say(s, 'いま何時？')]
    release()
    expect((await asked).text).toContain('「承認 4821」')
    expect((await Promise.all(early)).map((r) => r.status)).toEqual(['no_pending', 'no_pending', 'no_pending', 'busy'])
    expect(s.mock.log).toMatchObject({ approveCalls: 0, onces: 0, denies: 0 })
    // 誤りにも数えず、番号は有効なまま。文面が返った後の発言では許可できる。
    expect((await s.gate.snapshot()).code).toBe('live0')
    expect((await say(s, '承認 4821')).status).toBe('approved')
    expect(s.mock.log).toMatchObject({ approveCalls: 1, onces: 1 })
  })
  it('L7: 2 つ前の番号とも同じにしない', async () => {
    const s = setup({ codes: ['4821', '7305', '4821', '1188'] })
    await ask(s)
    expect((await say(s, '承認 4821')).status).toBe('approved')
    await ask(s, { command: 'bb task-board.bb move BOXP-2 Ready' })
    expect((await say(s, '承認 7305')).status).toBe('approved')
    expect((await ask(s, { command: 'bb task-board.bb move BOXP-3 Ready' })).text).toContain('「承認 1188」')
    expect((await say(s, '承認 4821')).status).toBe('wrong')
    expect(s.mock.log.onces).toBe(2)
  })
  it('L7: 再起動をまたいでも、前に出した番号と同じにしない', async () => {
    const s = setup({ codes: ['4821', '4821', '7305'] })
    await ask(s)
    expect((await say(s, '承認 4821')).status).toBe('approved')
    s.gate = s.make()
    expect((await ask(s, { command: 'bb task-board.bb move BOXP-2 Ready' })).text).toContain('「承認 7305」')
    expect((await say(s, '承認 4821')).status).toBe('wrong')
    expect(s.mock.log.onces).toBe(1)
  })
  it('L-16: 24 時間たった番号は覚えから外れ、また出せる', async () => {
    const s = setup({ codes: ['4821', '4821', '7305', '4821'] })
    await ask(s)
    expect((await say(s, '拒否')).status).toBe('denied')
    s.clock.now += 86_400_000 - 1
    expect((await ask(s)).text).toContain('「承認 7305」')
    expect((await say(s, '拒否')).status).toBe('denied')
    s.clock.now += 86_400_000 + 1
    expect((await ask(s)).text).toContain('「承認 4821」')
    expect(JSON.parse(s.storage.text ?? '').issued).toHaveLength(1)
  })
  it('L8: 「使った」の保存を待つ間に承認待ちが替わっても、替わった後の承認待ちを許可しない', async () => {
    const s = setup()
    await ask(s)
    const first = s.mock.home.evenPending()?.requestId
    // 保存の途中で、家の画面が 1 つ目を許可し、同じ依頼が 2 つ目の承認を求める。
    const save = s.storage.save
    let swapped = false
    s.storage.save = (text: string) => {
      save(text)
      if (!swapped && JSON.parse(text).record?.state === 'dead') {
        swapped = true
        expect(s.mock.control.ownerApprove('once')).toBe('ok')
        // 本番と同じく、同じ依頼が次の承認を求める（依頼の番号は同じで、approvalId だけが新しい）。
        s.mock.control.raise({ requestId: first, command: 'rm -rf /tmp/second' })
      }
    }
    expect(await say(s, '承認 4821')).toEqual({ status: 'failed', text: CONFIRM_TEXT.home })
    expect(swapped).toBe(true)
    // 許可されたのは家の画面からの 1 つ目だけ。2 つ目は承認待ちのまま。
    expect(s.mock.log.executed).toEqual([COMMAND])
    expect(s.mock.home.evenPending()?.command).toBe('rm -rf /tmp/second')
  })
  it('L8: approve が投げても送り直さず、番号は戻らない', async () => {
    const clock = { now: NOW }
    const mock = createMockHome({ now: () => clock.now })
    let calls = 0
    const gate = createEvenConfirmGate({
      home: {
        evenPending: mock.home.evenPending,
        approve: async () => {
          calls++
          throw Error('connection reset')
        },
      },
      storage: memoryStorage(),
      enabled: true,
      now: () => clock.now,
      newCode: () => '4821',
      log: () => undefined,
    })
    const approval = mock.control.raise({})
    if (!approval) throw Error()
    expect((await gate.onApproval(approval, { waiting: true })).status).toBe('prompt')
    expect(await gate.onUtterance('承認 4821')).toEqual({ status: 'failed', text: CONFIRM_TEXT.home })
    expect((await gate.onUtterance('承認 4821')).status).toBe('no_pending')
    expect(calls).toBe(1)
    expect(mock.home.evenPending()).toBeDefined()
  })
})

describe('決まり 12・13 と隔離', () => {
  it('13: ログには結果の種類だけ。番号・発言・実行内容を出さない', async () => {
    const s = setup()
    await ask(s)
    await say(s, '承認 4812')
    await say(s, 'ひみつの話')
    await say(s, '承認 4821')
    expect(s.logs.length).toBeGreaterThanOrEqual(4)
    for (const line of s.logs) {
      expect(Object.keys(JSON.parse(line)).sort()).toEqual(['event', 'outcome'])
      expect(line).not.toMatch(/4821|4812|ひみつ|task-board/)
    }
    expect(s.logs.map((l) => JSON.parse(l).outcome)).toEqual(['prompt', 'wrong', 'reminder', 'approved'])
  })
  it('12: 門が家に頼めるのは「今の承認待ちを見る」「一度だけ許可／拒否」だけ（停止・取り消しの口がない）', async () => {
    const mock = createMockHome({ now: () => NOW })
    expect(Object.keys(mock.home).sort()).toEqual(['approve', 'evenPending', 'send'])
    // BOXP-1308 L2: 本番の部品へのつなぎも同じ 2 つだけ（send は模擬の Even が使うもので、門は使わない）。
    expect(
      Object.keys(
        createHomeLink({ conv: { where: () => [], approve: async () => 'ok' }, raw: () => undefined }),
      ).sort(),
    ).toEqual(['approve', 'evenPending'])
  })
  it('本番の BFF はこの試作を読み込まない', async () => {
    const src = new URL('../', import.meta.url)
    const importers = readdirSync(src)
      .filter((name) => name.endsWith('.ts'))
      .filter((name) => readFileSync(new URL(name, src), 'utf8').includes('evenai-confirm'))
    expect(importers).toEqual([])
  })
})
