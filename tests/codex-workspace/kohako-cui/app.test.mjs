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

// ここから BOXP-1440。期待値は vault Projects/is01/kohako-cui-spec.md「姿・盤・声」から。
const nameOnly = { depth: 256, lines: (name, scale) => Array.from({ length: 36 / scale }, (_, i) => `\x1b[0m${(i ? '' : name).padEnd(72 / scale, '.')}\x1b[0m`) }
// biome-ignore lint/suspicious/noControlCharactersInRegex: 色の指定
const bare = (l) => l.replace(/\x1b\[[0-9;]*m/g, '')
function withParts(over = {}) {
  const spoken = [], speech = { phase: 'off', message: '', toggle: () => { speech.phase = speech.phase === 'off' ? 'ready' : 'off' }, reply: (id, text) => spoken.push(text), stop: () => false }
  let clock = Date.UTC(2026, 11, 26, 3, 0), naps = 0, tell, quits = 0
  const bff = createFakeBff({ now: () => clock }), asked = [], sent = []
  const api = {
    send: async (m) => { sent.push(m.text); return bff.receive(m) },
    request: async (id) => bff.lookup(id),
    transcript: async () => bff.transcript(),
    cancel: async () => ({ status: 202, body: {} }),
    recheck: async () => ({ status: 409, body: {} }),
    get: async (path) => {
      asked.push(path)
      return { status: 200, body: path === 'board' ? { board: { columns: [{ name: 'In Progress', kind: 'lane', count: 1, items: [{ type: 'ticket', id: 'BOXP-1', title: '見本', priority: null, assignee: 'codex' }] }] } } : { ticket: { id: 'BOXP-1', title: '見本の詳細', fields: {}, sections: [] } } }
    },
    ...over,
  }
  const app = createApp({ api, now: () => clock, sleep: () => new Promise((r) => { if (++naps <= 200) setImmediate(r) }), faces: nameOnly, onQuit: () => quits++, makeSpeech: (changed) => { tell = changed; return speech } })
  const keys = createKeys()
  return {
    app, bff, sent, asked, spoken, speech,
    get quits() { return quits },
    fail: (message) => { Object.assign(speech, { phase: 'failed', message }); tell() },
    type: (s) => keys.feed(Buffer.from(s)).forEach(app.input),
    tick: (ms) => { clock += ms },
    lines: (rows = 32, cols = 120) => app.render(rows, cols).lines.map(bare),
    settle: async () => { for (let i = 0; i < 20; i++) await new Promise((r) => setImmediate(r)) },
  }
}

test('絵の大きさ: IS01 の 120 桁は小、広い端末は大、60 桁では顔文字だけで会話の幅も行数も減らない', async () => {
  const t = withParts()
  t.type(`${'あ'.repeat(200)}`)
  t.tick(1000)
  t.type('\r')
  await t.settle()
  const is01 = t.lines(32, 120)
  assert.match(is01[1], /happy\.{31}$/)
  assert.equal(width(is01[1]), 120)
  assert.ok(!is01[0].includes('('))
  assert.match(t.lines(44, 160)[1], /happy\.{67}$/)
  for (const [rows, cols] of [[26, 60], [23, 120], [32, 95]]) {
    const small = t.lines(rows, cols)
    assert.ok(!small.join('').includes('happy'))
    assert.match(small[0], /コハコ {2}\(\^ω\^\) 待機中/)
  }
  assert.ok(t.lines(26, 60).includes('あ'.repeat(30)))
  t.type('\x10')
  assert.ok(!t.lines(32, 120).join('').includes('happy'))
  t.type('\x10')
  assert.match(t.lines(32, 120)[1], /happy/)
  for (const [rows, cols] of [[24, 96], [32, 120], [42, 150], [60, 200]]) {
    const { lines, row, col } = t.app.render(rows, cols)
    assert.equal(lines.length, rows)
    for (const l of lines) assert.ok(width(bare(l)) <= cols)
    assert.ok(row < rows && col < cols)
  }
})

test('入力欄が複数行に伸びて絵が入り切らない時は、切れた絵を出さずに小さい絵か顔文字へ替わる', async () => {
  const t = withParts()
  const height = (rows, cols) => t.lines(rows, cols).filter((l) => /\.{20}$/.test(l)).length
  assert.deepEqual([height(24, 96), height(42, 150), height(32, 120)], [18, 36, 18])
  t.type('一\n二')
  assert.equal(height(24, 96), 0)
  assert.match(t.lines(24, 96)[0], /コハコ {2}\(・o・\)/)
  assert.deepEqual([height(25, 96), height(42, 150), height(43, 150)], [18, 18, 36])
  t.type('\n三\n四\n五\n六')
  assert.deepEqual([height(27, 120), height(28, 120), height(32, 120)], [0, 18, 18])
  t.tick(1000)
  t.type('\r')
  await t.settle()
  assert.equal(height(24, 96), 18)
})

test('表情は応答状態の表のとおりに変わる', async () => {
  let view = { status: 'pending' }
  const t = withParts({ request: async (id) => ({ status: 200, body: { requestId: id, ...view } }) })
  assert.equal(t.app.face(), 'idle')
  t.type('a')
  assert.equal(t.app.face(), 'listening')
  t.type('\r')
  assert.equal(t.app.face(), 'thinking')
  await t.settle()
  assert.equal(t.app.face(), 'thinking')
  view = { status: 'approval', approval: { summary: 'x' } }
  await t.settle()
  assert.equal(t.app.face(), 'alert')
  view = { status: 'done', reply: { text: 'r', at: 0 } }
  await t.settle()
  assert.equal(t.app.face(), 'happy')
  t.speech.phase = 'speaking'
  assert.equal(t.app.face(), 'guiding')
  t.speech.phase = 'ready'
  t.app.tick()
  t.tick(10_000)
  assert.equal(t.app.tick(), true)
  assert.equal(t.app.face(), 'idle')
  for (const [error, status, want] of [['cancelled', 'failed', 'stopped'], ['hermes_unavailable', 'failed', 'failed']]) {
    view = { status, error }
    t.tick(1000)
    t.type('b\r')
    await t.settle()
    assert.equal(t.app.face(), want)
  }
  const cut = withParts({ transcript: async () => ({ status: 0, body: {} }) })
  await cut.app.refresh()
  assert.equal(cut.app.face(), 'offline')
})

test('盤を見て戻っても書きかけは残り、何も送らない。盤の間も返事は進み、1 行目に出る', async () => {
  let release
  const t = withParts({ request: () => new Promise((r) => { release = r }) })
  t.type('one\r')
  await t.settle()
  t.type('明日の')
  t.type('\x0f')
  await t.settle()
  assert.match(t.lines()[0], /考え中/)
  assert.match(t.lines().join('\n'), /> +BOXP-1 見本/)
  t.type('文字を打っても\r')
  await t.settle()
  assert.match(t.lines().join('\n'), /見本の詳細/)
  release({ status: 200, body: { status: 'done', requestId: 'x', reply: { text: 'r', at: 0 } } })
  await t.settle()
  assert.match(t.lines()[0], /待機中/)
  t.type('\x1b[A\x1b[B')
  t.app.input({ key: 'escape' })
  assert.match(t.lines().join('\n'), /> +BOXP-1 見本/)
  t.app.input({ key: 'escape' })
  assert.match(t.lines().join('\n'), /> 明日の/)
  assert.deepEqual(t.sent, ['one'])
  assert.deepEqual(t.asked, ['board', 'board/tickets/BOXP-1'])
  t.type('\x0f\x0f')
  assert.match(t.lines().join('\n'), /> 明日の/)
})

test('盤の ^D は半画面送りで終了しない。文字は書きかけに入らない。会話へ戻れば ^D 2 回で終了', async () => {
  const t = withParts({})
  t.type('明日の')
  t.type('\x04')
  t.type('\x0f')
  await t.settle()
  t.type('\x04\x04jkhlGgg')
  assert.equal(t.quits, 0)
  t.type('\x0f')
  assert.match(t.lines().join('\n'), /> 明日の$/m)
  t.type('\x04')
  assert.equal(t.quits, 0)
  t.type('\x04')
  assert.equal(t.quits, 1)
})

test('声に渡すのは、ここから送った発言の返事だけ。前の会話・ほかの画面の返事・読み直しは渡さない', async () => {
  let active = null
  const t = withParts({ transcript: async () => { const r = t.bff.transcript(); return { ...r, body: { ...r.body, active } } } })
  t.bff.receive({ requestId: 'old-000001', text: '前から', expiresAt: 9e15 })
  await t.app.refresh()
  t.type('ok\r')
  await t.settle()
  assert.deepEqual(t.spoken, ['返事: ok'])
  t.bff.receive({ requestId: 'other-0001', text: 'ほかの画面', expiresAt: 9e15 })
  // ほかの画面で進行中の依頼は、返事まで追うが読まない。
  active = { requestId: 'other-0001' }
  await t.app.refresh()
  active = null
  await t.settle()
  assert.equal(t.app.sender.state.last.requestId, 'other-0001')
  assert.deepEqual(t.spoken, ['返事: ok'])
})

test('声が使えない理由を出しても、書きかけと送信は変わらない', async () => {
  const t = withParts()
  t.type('ab')
  t.fail('この端末では音を出せません。')
  assert.match(t.lines().at(-1), /音を出せません/)
  assert.match(t.lines()[0], /声×$/)
  t.type('c\r')
  await t.settle()
  assert.deepEqual(t.sent, ['abc'])
  t.type('\x14')
  assert.match(t.lines()[0], /待機中/)
})
