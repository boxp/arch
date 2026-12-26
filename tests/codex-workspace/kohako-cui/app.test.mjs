import assert from 'node:assert/strict'
import { test } from 'node:test'
import { createApp } from '../../../docker/codex-workspace/kohako-cui/src/app.mjs'
import { createKeys } from '../../../docker/codex-workspace/kohako-cui/src/keys.mjs'
import { charWidth, sanitize, width, wrap } from '../../../docker/codex-workspace/kohako-cui/src/text.mjs'
import { createFakeBff } from './fake-bff.mjs'

function setup(over = {}) {
  let clock = Date.UTC(2026, 11, 26, 3, 0), quits = 0, naps = 0
  // 返事待ちのまま終わる試験でも、追跡の繰り返しを残さない。
  const sleep = () => new Promise((r) => { if (++naps <= 200) setImmediate(r) })
  const bff = createFakeBff({ now: () => clock })
  const sent = []
  const api = {
    send: async (m) => { sent.push(m.text); return bff.receive(m) },
    request: async (id) => bff.lookup(id),
    transcript: async () => bff.transcript(),
    cancel: async () => ({ status: 202, body: {} }),
    recheck: async () => ({ status: 409, body: {} }),
    ...over,
  }
  const app = createApp({ api, now: () => clock, sleep, onQuit: () => quits++ })
  const keys = createKeys()
  return {
    app, bff, sent,
    type: (s) => keys.feed(Buffer.from(s)).forEach(app.input),
    tick: (ms) => { clock += ms },
    screen: () => app.render(26, 60).lines.join('\n'),
    settle: async () => { for (let i = 0; i < 20; i++) await new Promise((r) => setImmediate(r)) },
    get quits() { return quits },
  }
}

test('日本語を確定して Enter で送り、返事が出る', async () => {
  const t = setup()
  t.type('今日の予定は？')
  t.tick(1000)
  t.type('\r')
  await t.settle()
  assert.deepEqual(t.sent, ['今日の予定は？'])
  assert.match(t.screen(), /■ あなた[^\n]*\n今日の予定は？\n\n■ コハコ[^\n]*\n返事: 今日の予定は？/)
  assert.match(t.screen(), /待機中/)
})

test('確定直後の Enter と、押し続けた Enter の連打では送らない', () => {
  const t = setup()
  t.type('変換')
  for (let i = 0; i < 100; i++) { t.type('\r'); t.tick(33) }
  assert.deepEqual(t.sent, [])
  assert.match(t.screen(), /> 変換/)
  assert.match(t.screen(), /送っていません/)
  t.tick(400)
  t.type('\r')
  assert.deepEqual(t.sent, ['変換'])
})

test('英字だけなら Enter ですぐ送る。空と空白だけは送らない', () => {
  const t = setup()
  t.type('\r')
  t.type('  \r')
  assert.deepEqual(t.sent, [])
  t.type('ok\r')
  assert.deepEqual(t.sent, ['  ok'])
})

test('^J と貼り付けの改行は改行になり、送信にならない', () => {
  const t = setup()
  t.type('a\nb')
  t.type('\x1b[200~c\r\nd\x1b[20')
  t.type('1~')
  assert.deepEqual(t.sent, [])
  assert.equal(t.app.editor.text, 'a\nbc\nd')
})

test('返事を待つ間は書けるが送らない', async () => {
  let release
  const t = setup({ request: () => new Promise((r) => { release = r }) })
  t.type('one\r')
  await t.settle()
  t.type('two\r')
  assert.deepEqual(t.sent, ['one'])
  assert.equal(t.app.editor.text, 'two')
  assert.match(t.screen(), /考え中 0秒/)
  release({ status: 200, body: { status: 'done', requestId: 'x', reply: { text: 'r', at: 0 } } })
  await t.settle()
  assert.equal(t.app.editor.text, 'two')
})

test('届いていない発言は下書きへ戻り、待つ間に書いた続きも残る', async () => {
  let answer
  const t = setup({ send: () => new Promise((r) => { answer = r }) })
  t.type('first\r')
  t.type('next')
  answer({ status: 429, body: { error: 'busy' } })
  await t.settle()
  assert.equal(t.app.editor.text, 'first\nnext')
  assert.match(t.screen(), /送っていません/)
})

test('長すぎる発言は送らず、本文を残す', () => {
  const t = setup()
  t.type(`${'あ'.repeat(501)}`)
  t.tick(1000)
  t.type('\r')
  assert.deepEqual(t.sent, [])
  assert.equal(t.app.editor.text.length, 501)
})

test('許可はここでは出さず、家の画面へ案内する', async () => {
  const t = setup({ request: async () => ({ status: 200, body: { status: 'approval', approval: { approvalId: 'a', summary: '実行内容: ls', fullyShown: true } } }) })
  t.type('do\r')
  await t.settle()
  assert.match(t.screen(), /許可待ち/)
  assert.match(t.screen(), /実行内容: ls\n家の画面/)
})

test('^C は 2 度押しで返事を止める。待機中は 2 度押しで終わる', async () => {
  let cancels = 0
  const t = setup({ request: async () => ({ status: 200, body: { status: 'pending' } }), cancel: async () => { cancels++; return { status: 202, body: {} } } })
  t.type('x\r')
  await t.settle()
  t.type('\x03')
  t.tick(4000)
  t.type('\x03')
  assert.equal(cancels, 0)
  t.type('\x03')
  assert.equal(cancels, 1)

  const idle = setup()
  idle.type('\x04')
  idle.type('a')
  idle.type('\x04')
  assert.equal(idle.quits, 0)
  assert.match(idle.screen(), /下書きは消えます/)
  idle.type('\x04')
  assert.equal(idle.quits, 1)
})

test('読み返している間に返事が増えても、見ている行が動かない', async () => {
  const t = setup()
  for (let i = 0; i < 12; i++) { t.type(`m${i}\r`); await t.settle(); t.tick(1000) }
  t.screen()
  for (let i = 0; i < 5; i++) t.type('\x1b[A')
  const before = t.screen().split('\n').slice(1, 20)
  t.bff.receive({ requestId: 'other-00001', text: '別の画面から', expiresAt: 9e15 })
  await t.app.refresh()
  assert.deepEqual(t.screen().split('\n').slice(1, 20), before)
  assert.match(t.screen(), /下に\d+行/)
})

test('どの行も画面の幅に収まり、行数も合う。全角は境目で割れない', async () => {
  const t = setup()
  t.type(`a${'漢字かな'.repeat(60)}😀が`)
  t.tick(1000)
  t.type('\r')
  await t.settle()
  t.type('い'.repeat(200))
  for (const [rows, cols] of [[26, 60], [26, 61], [10, 40], [28, 120]]) {
    const { lines, row, col } = t.app.render(rows, cols)
    assert.equal(lines.length, rows)
    for (const l of lines) assert.ok(width(l) <= cols, `${width(l)} > ${cols}: ${l}`)
    assert.ok(row < rows && col < cols)
  }
  assert.deepEqual(wrap('aあい', 4), ['aあ', 'い'])
})

test('返事に含まれる端末の制御文字を通さず、字体に無い文字を置き換える', () => {
  assert.equal(sanitize('a\x1b[2J\x07b\r\nc'), 'a[2Jb\nc')
  assert.equal(sanitize('〜✅😀👨‍👩‍👧é か\u3099'), '～○〓〓〓〓e が')
  assert.equal(charWidth('…'), 1)
})

test('全角と ESC の列が途中で切れて届いても壊れない', () => {
  const keys = createKeys()
  const bytes = Buffer.from('あ\x1b[A')
  const got = []
  for (const b of bytes) got.push(...keys.feed(Buffer.of(b)))
  assert.deepEqual(got, [{ text: 'あ' }, { key: 'up' }])
  keys.feed(Buffer.from('\x1b'))
  assert.deepEqual(keys.flush(), [{ key: 'escape' }])
})
