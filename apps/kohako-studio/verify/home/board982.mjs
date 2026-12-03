// BOXP-982 段 1: 家の盤（閲覧のみ）を合成の盤で表示する検証用サーバー。実在の票・本番の盤は使わない。
// 使い方: node board982.mjs <web dist> <port>（BFF は事前に npm run build しておく）
import { createServer } from 'node:http'
import { readFile } from 'node:fs/promises'
import { extname, join, normalize } from 'node:path'
import { parseKanbanBoard, parseKanbanTicket } from '../../bff/dist/kanban.js'

const [dist, port = '8982'] = process.argv.slice(2)
const pick = (a, i) => a[i % a.length]
const who = ['boxp', 'claude-opus', 'codex', 'claude-fable', '']
const prio = ['medium', 'high', 'low', 'medium', 'critical']
const titles = [
  '家の盤で票を開いて全文を読めるようにする',
  'ごみ箱フォルダの場所を決める',
  'スマホで長い題名・ID・URL が折り返されることを確かめる（とても長い題名の例として 3 行を超える文を置いておきます）',
  'Crystal701 の時計の文字を大きくする',
  '受信箱の通知から票へ飛べるようにする',
]
const card = (n, lane, i) => {
  const a = pick(who, i)
  return `- [${lane === 'Done' ? 'x' : ' '}] [[Tickets/BOXP-9${String(n).padStart(4, '0')}|BOXP-9${String(n).padStart(4, '0')}: ${pick(titles, i)}]] #ticket status::x priority::${pick(prio, i)}${a ? ` assignee::${a}` : ''}${i % 2 ? ' repo::boxp/arch' : ''}${lane === 'Waiting' ? (i % 2 ? ' wait::until=2026-12-05T00:00:00Z' : ' wait::for=BOXP-91032,BOXP-91033') : ''} rev::r${i}`
}
let n = 1
const lanes = { Draft: 2, Backlog: 6, Ready: 4, 'In Progress': 3, Waiting: 4, Blocked: 3, Done: 70 }
const lines = ['---', '', 'kanban-plugin: board', '', '---', '', '## Task Board', '', '- [ ] これは検証用の合成の盤です。', '']
for (const [lane, count] of Object.entries(lanes)) {
  lines.push(`## ${lane}`, '')
  if (lane === 'Draft') lines.push('- [ ] 題名だけのメモ（合成）', 'インデントの無い続きの行（読めない行の例）')
  else for (let i = 0; i < count; i++) lines.push(card(n++, lane, i))
  if (lane === 'Blocked') lines.push(card(3, lane, 0).replace('assignee::claude-opus', 'assignee::boxp'))
  lines.push('', '')
}
lines.push('***', '', '## Archive', '', card(900, 'Done', 1), '', '%% kanban:settings', '```', '{}', '```', '%%')
let text = lines.join('\n')
const writable = process.env.WRITABLE === '1'
const ops = new Map(), notes = []
let nextConflict = false
const ticketText = (id) => `---\nid: ${id}\nstatus: blocked\npriority: high\nassignee: boxp\nrepo: boxp/arch\nboard_rev: x\n---\n\n# ${id}: 家の盤で票を開いて全文を読めるようにする\n\n## Summary\n\n合成の票です。**太字** と \`code\` と [[Projects/kohako-home/kanban-board-spec]]。\n\n## Acceptance Criteria\n\n- [ ] PC とスマホで読める\n\n## Conditions\n\n- CD-01 【制約】本番の票を試験に使わない\n\n## Notes\n\n- 2026-12-03: 合成のメモ\n${notes.map((x) => `${x}\n`).join('')}`
const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.png': 'image/png', '.svg': 'image/svg+xml', '.json': 'application/json' }
createServer(async (req, res) => {
  const url = new URL(req.url, 'http://x')
  const json = (s, d) => {
    res.writeHead(s, { 'content-type': 'application/json' })
    res.end(JSON.stringify(d))
  }
  if (url.pathname === '/kohako/api/v1/board') {
    if (url.searchParams.has('fail')) return json(503, { error: 'board_unavailable' })
    return json(200, { state: 'ok', fetchedAt: new Date().toISOString(), board: parseKanbanBoard(text), writable })
  }
  // 段 2a（WRITABLE=1 の時だけ）: runner の適用口の代わり。並べ替えは同じ列の行の位置だけを変え、メモは合成の票に足す。
  // POST /__conflict で次の並べ替えを conflict にする（先に Obsidian 側で動いた想定）。
  if (url.pathname === '/__conflict') {
    nextConflict = true
    return json(200, { ok: true })
  }
  if (url.pathname === '/kohako/api/v1/board/apply' && req.method === 'POST') {
    if (!writable) return json(503, { error: 'board_read_only' })
    let raw = ''
    for await (const c of req) raw += c
    const b = JSON.parse(raw)
    if (ops.has(b.op_id)) return json(200, { ...ops.get(b.op_id), replayed: true })
    const done = (result, reason) => {
      const r = { op_id: b.op_id, result, replayed: false, ...(reason ? { reason } : {}) }
      ops.set(b.op_id, r)
      return json(result === 'rejected' ? 400 : 200, r)
    }
    if (b.op === 'note') {
      notes.push(`- 2026-12-03: kohako-home op:${b.op_id} メモ: ${b.text.split('\n').filter(Boolean).join('\n  ')}`)
      return done('applied')
    }
    if (nextConflict) {
      nextConflict = false
      return done('conflict', 'line_not_found')
    }
    const ls = text.split('\n'), start = ls.indexOf(`## ${b.lane}`)
    let end = ls.findIndex((l, i) => i > start && (l.startsWith('## ') || l === '***'))
    if (end < 0) end = ls.length
    const from = ls.findIndex((l, i) => i > start && i < end && l === b.line)
    if (start < 0 || from < 0) return done('conflict', 'line_not_found')
    const [c] = ls.splice(from, 1)
    end--
    let at
    if (b.before === null) {
      at = start
      for (let i = start + 1; i < end; i++) if (ls[i].startsWith('- [')) at = i
      at++
    } else at = ls.findIndex((l, i) => i > start && i < end && l === b.before)
    if (at < 0) return done('conflict', 'before_not_found')
    ls.splice(at, 0, c)
    text = ls.join('\n')
    return done('applied')
  }
  if (url.pathname === '/__move') {
    // Obsidian 側でカードを動かした想定: Ready の先頭を Blocked の先頭へ。
    const ls = text.split('\n'), from = ls.findIndex((l, i) => i > ls.indexOf('## Ready') && l.startsWith('- ['))
    const [c] = ls.splice(from, 1)
    ls.splice(ls.indexOf('## Blocked') + 2, 0, c)
    text = ls.join('\n')
    return json(200, { ok: true })
  }
  const t = /^\/kohako\/api\/v1\/board\/tickets\/(BOXP-\d+)$/.exec(url.pathname)
  if (t) return json(200, { state: 'ok', fetchedAt: new Date().toISOString(), ticket: parseKanbanTicket(t[1], ticketText(t[1])) })
  if (url.pathname.startsWith('/kohako/api/')) return json(404, { error: 'not_found' })
  const rel = normalize(url.pathname.replace(/^\/kohako\/?/, '') || 'home.html').replace(/^(\.\.[/\\])+/, '')
  try {
    const body = await readFile(join(dist, rel))
    res.writeHead(200, { 'content-type': types[extname(rel)] ?? 'application/octet-stream' })
    res.end(body)
  } catch {
    res.writeHead(404)
    res.end()
  }
}).listen(Number(port), '127.0.0.1')
