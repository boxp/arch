// kohako: 端末でコハコと話す。使い方と決まりは README.md。
// 会話の本文・下書き・証明はこのプロセスのメモリだけに置く。ログもファイルも書かない。
import { createApi, VERIFY_BASE, verifierHeaders } from './api.mjs'
import { createApp } from './app.mjs'
import { createKeys } from './keys.mjs'

const usage = `使い方: kohako --verify
  --verify      検証用の会話で動かす（本人の会話とは別で、混ざらない）
  --then-shell  終わったら普通の shell に戻る（IS01 から直接開く時）

本人の会話につなぐログインは、まだありません（BOXP-1406）。`

if (!process.argv.includes('--verify')) {
  console.error(usage)
  process.exit(process.argv.includes('--help') ? 0 : 64)
}
if (!process.stdin.isTTY || !process.stdout.isTTY) {
  console.error('端末の中で動かしてください。')
  process.exit(64)
}

const out = process.stdout
const api = createApi({
  base: process.env.KOHAKO_CUI_BASE ?? VERIFY_BASE,
  headers: verifierHeaders(process.env.KOHAKO_CUI_TOKEN_FILE),
})
const keys = createKeys()
let painted = [], queued = false, lastKey = Date.now(), lastRead = 0, escape

const app = createApp({ api, limit: 500, label: '（検証用）', onChange: paint, onQuit: () => leave(0) })

function paint() {
  if (queued) return
  queued = true
  setImmediate(() => {
    queued = false
    const cols = out.columns || 60, rows = out.rows || 26
    const { lines, row, col } = app.render(rows, cols)
    let s = '\x1b[?25l'
    lines.slice(0, rows).forEach((line, i) => {
      if (painted[i] !== line) s += `\x1b[${i + 1};1H\x1b[2K${line}`
    })
    painted = lines
    out.write(`${s}\x1b[${row + 1};${col + 1}H\x1b[?25h`)
  })
}

function leave(code) {
  // 別画面から戻るので、会話は端末の履歴に残らない。
  out.write('\x1b[?2004l\x1b[?1049l')
  process.stdin.setRawMode(false)
  process.exit(code)
}

process.title = 'kohako'
out.write('\x1b[?1049h\x1b[2J\x1b[?2004h')
process.stdin.setRawMode(true)
process.stdin.on('data', (bytes) => {
  clearTimeout(escape)
  const idle = Date.now() - lastKey > 600_000
  lastKey = Date.now()
  for (const event of keys.feed(bytes)) app.input(event)
  if (keys.waiting) escape = setTimeout(() => keys.flush().forEach(app.input), 60)
  if (idle) read()
})
process.stdin.on('end', () => leave(0))
out.on('resize', () => {
  painted = []
  out.write('\x1b[2J')
  paint()
})
for (const sig of ['SIGTERM', 'SIGHUP', 'SIGINT']) process.on(sig, () => leave(0))
for (const e of ['uncaughtException', 'unhandledRejection'])
  process.on(e, (error) => {
    // 本文を含みうる message は出さず、種類と場所だけを出す。
    out.write('\x1b[?2004l\x1b[?1049l')
    console.error(`kohako が止まりました: ${error?.name} ${String(error?.stack).split('\n').find((l) => l.startsWith('    at ')) ?? ''}`)
    process.exit(1)
  })

function read() {
  lastRead = Date.now()
  void app.refresh()
}
read()
// 触っている間は 15 秒ごと、10 分触らなければ 60 秒ごとに、ほかの画面での発言を読む。
setInterval(() => {
  const every = Date.now() - lastKey > 600_000 ? 60_000 : 15_000
  if (!app.sender.busy && Date.now() - lastRead >= every) read()
  if (app.sender.busy) paint()
}, 1000)
