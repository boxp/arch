// 期待値は vault Projects/is01/kohako-cui-spec.md「盤（読むだけ）」の表と例から。
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { createBoard } from '../../../docker/codex-workspace/kohako-cui/src/board.mjs'
import { width } from '../../../docker/codex-workspace/kohako-cui/src/text.mjs'

const ticket = (id, over = {}) => ({ type: 'ticket', id, title: `題名${id}`, priority: 'medium', assignee: 'codex', wait: null, duplicate: false, ...over })
const column = (name, items, kind = 'lane') => ({ name, kind, count: items.length, items })
const BOARD = {
  board: {
    columns: [
      column('Task Board', [{ type: 'text', text: '決まりの文' }], 'rules'),
      column('Ready', [ticket('BOXP-1', { priority: 'high' }), ticket('BOXP-2', { priority: 'critical', assignee: null })]),
      column('In Progress', [ticket('BOXP-3')]),
      column('Waiting', [ticket('BOXP-4', { wait: { until: '2026-12-27T03:00:00Z' } }), ticket('BOXP-5', { wait: { tickets: ['BOXP-1', 'BOXP-2'] } })]),
      column('Blocked', [ticket('BOXP-6', { assignee: 'boxp' })]),
      column('Done', [ticket('BOXP-7')]),
      column('Archive', [ticket('BOXP-8')], 'archive'),
    ],
  },
}
const TICKET = {
  ticket: {
    id: 'BOXP-3', title: '詳細の題名', fields: { status: 'in-progress', priority: 'medium', assignee: 'codex' },
    sections: [{ name: 'Summary', body: '**太字**と[[Tickets/BOXP-1|前の票]]' }, { name: 'Notes', body: Array.from({ length: 50 }, (_, i) => `- 記録${i}`).join('\n') }, { name: 'Context', body: '' }],
  },
}
const INCIDENTS = {
  items: [
    { id: 'INC-3', title: '見本の遅延', lane: 'Mitigating', group: 'active', severity: 'sev2', started: '2026-12-26T23:12:00Z', readError: null },
    { id: 'INC-1', title: '見本の失敗', lane: 'Resolved', group: 'resolved', severity: 'sev4', resolved: '2026-12-01', readError: null },
  ],
  unreadable: ['- [ ] 読めない行'],
}
const INCIDENT = { incident: { id: 'INC-3', title: '見本の遅延', fields: { status: 'mitigating', severity: 'sev2', started: '2026-12-26T23:12:00Z' }, currentStatus: '対応中です', body: '## Timeline\n12:00 開始\n```\n## コード\n```\n## Actions\n- [ ] 直す' } }

function setup() {
  let clock = 1_000_000
  const asked = [], over = {}
  const get = async (path) => {
    asked.push(path)
    if (over[path]) return over[path]
    const body = { board: BOARD, 'board/tickets/BOXP-3': TICKET, incidents: INCIDENTS, 'incidents/INC-3': INCIDENT }[path]
    return body ? { status: 200, body } : { status: 404, body: { error: 'not_found' } }
  }
  const board = createBoard({ get, now: () => clock })
  const t = {
    board, asked, over,
    tick: (ms) => { clock += ms; board.tick() },
    keys: async (...names) => { for (const k of names) { board.input(k); await t.settle() } },
    settle: () => new Promise((r) => setImmediate(r)),
    screen: (rows = 30, cols = 100) => board.render(rows, cols).lines,
    chosen: (rows, cols) => { const { lines, cursor } = board.render(rows ?? 30, cols ?? 100); return lines[cursor] },
    open: async () => { board.toggle(); await t.settle() },
  }
  return t
}

test('一覧は家と同じ並び。決まり・Done・Archive はたたみ、In Progress の先頭を選ぶ', async () => {
  const t = setup()
  await t.open()
  const names = t.screen().flatMap((l) => /[＋－](.+)$/.exec(l)?.[1] ?? [])
  assert.deepEqual(names, ['Task Board 1', 'Ready 2', 'In Progress 1', 'Waiting 2', 'Blocked 1', 'Done 1', 'Archive 1'])
  const text = t.screen().join('\n')
  assert.doesNotMatch(text, /決まりの文|BOXP-7|BOXP-8/)
  assert.match(t.chosen(), /^> +BOXP-3 題名BOXP-3 +codex$/)
  assert.match(text, /閲覧のみ/)
})

test('1 行の札: 優先度は高・最優先だけ、待ちの理由、本人の返事待ち', async () => {
  const t = setup()
  await t.open()
  const text = t.screen().join('\n')
  assert.match(text, /BOXP-1 \[高\] 題名BOXP-1 +codex/)
  assert.match(text, /BOXP-2 \[最優先\] 題名BOXP-2 +担当なし/)
  assert.match(text, /BOXP-4 題名BOXP-4 +12\/27 12:00 に再開/)
  assert.match(text, /BOXP-5 題名BOXP-5 +BOXP-1 ほか 1 件の完了待ち/)
  assert.match(text, /BOXP-6 題名BOXP-6 +あなたの返事待ち/)
})

test('In Progress が空なら、開いている列の先頭のカードを選ぶ', async () => {
  const t = setup()
  t.over.board = { status: 200, body: { board: { columns: [column('Draft', []), column('Ready', [ticket('BOXP-9')]), column('In Progress', []), column('Done', [ticket('BOXP-7')])] } } }
  await t.open()
  assert.match(t.chosen(), /BOXP-9/)
})

test('Enter で詳細、Esc で同じ行、Esc で会話。頼むのは GET の口だけ', async () => {
  const t = setup()
  await t.open()
  await t.keys('enter')
  const text = t.screen().join('\n')
  assert.match(text, /BOXP-3 詳細の題名\n列: in-progress {2}優先度: medium {2}担当: codex/)
  assert.match(text, /■ Summary *\n太字と前の票/)
  await t.keys('escape')
  assert.match(t.chosen(), /BOXP-3/)
  assert.equal(t.board.open, true)
  await t.keys('escape')
  assert.equal(t.board.open, false)
  assert.deepEqual(t.asked, ['board', 'board/tickets/BOXP-3'])
})

test('←→ は一覧で列の見出し、詳細で節。見出しの Enter で開け閉めする', async () => {
  const t = setup()
  await t.open()
  await t.keys('right')
  assert.match(t.chosen(), /Waiting/)
  await t.keys('right', 'right', 'enter')
  assert.match(t.screen().join('\n'), /BOXP-7/)
  await t.keys('enter')
  assert.doesNotMatch(t.screen().join('\n'), /BOXP-7/)
  await t.keys('left', 'left', 'left', 'down', 'enter')
  t.screen(12)
  await t.keys('right')
  assert.match(t.screen(12)[1], /■ Summary/)
  await t.keys('right')
  assert.match(t.screen(12)[1], /■ Notes/)
  await t.keys('left')
  assert.match(t.screen(12)[1], /■ Summary/)
  await t.keys('end')
  assert.match(t.screen(12).at(-1), /（空）/)
})

test('Tab で障害盤。Resolved はたたみ、時刻は日本時間、読めない行も出す', async () => {
  const t = setup()
  await t.open()
  await t.keys('tab')
  const text = t.screen().join('\n')
  assert.match(text, /【障害盤】/)
  assert.match(t.chosen(), /^> +SEV2 INC-3 Mitigating 見本の遅延 +開始 12\/27 08:12$/)
  assert.match(text, /＋Resolved 1/)
  assert.doesNotMatch(text, /INC-1/)
  assert.match(text, /- \[ \] 読めない行/)
  await t.keys('enter')
  const detail = t.screen().join('\n')
  assert.match(detail, /■ Current Status *\n対応中です/)
  assert.match(detail, /■ Timeline/)
  assert.doesNotMatch(detail, /■ コード/)
  await t.keys('escape', 'tab')
  assert.match(t.chosen(), /BOXP-3/)
})

test('60 秒ごとに読み直し、選んでいる番号が別の列へ動いても追う', async () => {
  const t = setup()
  await t.open()
  t.tick(59_000)
  assert.equal(t.asked.length, 1)
  t.over.board = { status: 200, body: { board: { columns: [column('Ready', [ticket('BOXP-1')]), column('In Progress', [ticket('BOXP-10')]), column('Waiting', [ticket('BOXP-3')])] } } }
  t.tick(1000)
  await t.settle()
  assert.equal(t.asked.length, 2)
  assert.match(t.chosen(), /BOXP-3/)
  t.board.toggle()
  t.tick(120_000)
  assert.equal(t.asked.length, 2, '閉じている間は読まない')
})

test('読めない時は前の一覧を残し、一度も読めなければその旨を出す', async () => {
  const t = setup()
  await t.open()
  t.over.board = { status: 0, body: {} }
  await t.keys('ctrl-r')
  assert.match(t.screen()[0], /読み直せません/)
  assert.match(t.screen().join('\n'), /BOXP-3/)

  const cold = setup()
  cold.over.board = { status: 503, body: { error: 'board_unavailable' } }
  await cold.open()
  assert.match(cold.screen().join('\n'), /タスク盤を取得できませんでした。読めませんでした。\^R/)
  cold.over.board = { status: 401, body: {} }
  await cold.keys('ctrl-r')
  assert.match(cold.screen().join('\n'), /\^L で入り直せます/)
  cold.over.board = { status: 200, body: {} }
  await cold.keys('ctrl-r', 'up', 'down', 'enter', 'left', 'right')
  assert.match(cold.screen().join('\n'), /取得できませんでした/)
})

test('詳細を読む前に閉じても、遅れて届いた詳細が開かない', async () => {
  let answer
  const board = createBoard({ get: (path) => (path === 'board' ? Promise.resolve({ status: 200, body: BOARD }) : new Promise((r) => { answer = r })) })
  board.toggle()
  await new Promise((r) => setImmediate(r))
  board.input('enter')
  board.input('escape')
  answer({ status: 200, body: TICKET })
  await new Promise((r) => setImmediate(r))
  assert.doesNotMatch(board.render(30, 100).lines.join('\n'), /詳細の題名/)
})

test('どの大きさでも行数と幅が合い、選んでいる行が見える。制御文字は通さない', async () => {
  const t = setup()
  t.over.board = { status: 200, body: { board: { columns: [column('Ready', Array.from({ length: 80 }, (_, i) => ticket(`BOXP-${i + 1}`, { title: `とても長い題名${'漢字'.repeat(60)}\x1b[2J` })))] } } }
  await t.open()
  for (const [rows, cols] of [[24, 60], [28, 120], [8, 40], [2, 20]])
    for (const key of ['end', 'pageup', 'up', 'home', 'pagedown']) {
      await t.keys(key)
      const { lines, cursor } = t.board.render(rows, cols)
      assert.equal(lines.length, rows)
      for (const l of lines) assert.ok(width(l) <= cols, `${width(l)} > ${cols}`)
      assert.match(lines[cursor], /^>/)
      assert.ok(!lines.join('').includes('\x1b'))
    }
})

test('一覧の h j k l・G・gg・^D ^U は、矢印・端・半画面と同じ所を選ぶ', async () => {
  const t = setup()
  await t.open()
  const same = async (typed, ...keys) => {
    await t.keys('home', 'down', 'down')
    t.board.type(typed)
    const got = t.chosen()
    await t.keys('home', 'down', 'down', ...keys)
    assert.equal(got, t.chosen(), typed)
  }
  await same('j', 'down')
  await same('jjk', 'down')
  await same('k', 'up')
  await same('l', 'right')
  await same('h', 'left')
  await same('G', 'end')
  await same('Ggg', 'home')
  // g 1 つ、間に別の字が入った g、割り当ての無い字では動かない。
  await same('g')
  await same('gxg')
  await same('あいう 123 J K H L')
  // g の後に別のキーを押したら、次の g は 1 つ目として数える。
  await t.keys('home')
  t.board.type('g')
  await t.keys('down')
  const here = t.chosen()
  t.board.type('g')
  assert.equal(t.chosen(), here)
  // 高さ 9 の一覧は 8 行なので、半画面は 4 行。
  await t.keys('home')
  t.screen(9)
  await t.keys('ctrl-d')
  const down = t.chosen(9)
  await t.keys('home', 'down', 'down', 'down', 'down')
  assert.equal(t.chosen(9), down)
  await t.keys('ctrl-u')
  const top = t.chosen(9)
  await t.keys('home')
  assert.equal(t.chosen(9), top)
})

test('詳細の j k・G・gg・^D ^U で本文を送る', async () => {
  const t = setup()
  await t.open()
  await t.keys('enter')
  const first = () => t.screen(11)[1]
  const all = t.screen(200).slice(1)
  t.screen(11)
  t.board.type('jjk')
  assert.equal(first(), all[1])
  await t.keys('ctrl-d')
  assert.equal(first(), all[6])
  await t.keys('ctrl-u')
  assert.equal(first(), all[1])
  t.board.type('G')
  assert.match(t.screen(11).join('\n'), /（空）/)
  t.board.type('gg')
  assert.equal(first(), all[0])
})
