// kohako: 端末でコハコと話す。使い方と決まりは README.md。
// 会話の本文・下書き・証明はこのプロセスのメモリだけに置く。ログもファイルも書かない。
// 例外は、本人が ^G で登録した時の鍵のファイル 1 つ（device.mjs）。
import { spawn } from 'node:child_process'
import { existsSync, realpathSync } from 'node:fs'
import { hostname } from 'node:os'
import { dirname, join } from 'node:path'
import alert from '../../../../apps/kohako-studio/web/public/kohako/studio/c48v6-alert-color.png'
import failed from '../../../../apps/kohako-studio/web/public/kohako/studio/c48v6-failed-color.png'
import guiding from '../../../../apps/kohako-studio/web/public/kohako/studio/c48v6-guiding-color.png'
import happy from '../../../../apps/kohako-studio/web/public/kohako/studio/c48v6-happy-color.png'
import idle from '../../../../apps/kohako-studio/web/public/kohako/studio/c48v6-idle-color.png'
import listening from '../../../../apps/kohako-studio/web/public/kohako/studio/c48v6-listening-color.png'
import offline from '../../../../apps/kohako-studio/web/public/kohako/studio/c48v6-offline-color.png'
import stopped from '../../../../apps/kohako-studio/web/public/kohako/studio/c48v6-stopped-color.png'
import thinking from '../../../../apps/kohako-studio/web/public/kohako/studio/c48v6-thinking-color.png'
import { createApi, VERIFY_BASE, verifierHeaders } from './api.mjs'
import { createApp } from './app.mjs'
import { createDevice } from './device.mjs'
import { fetchModels, startEngine, startNative } from './engine.mjs'
import { colorDepth, createFaces } from './face.mjs'
import { createKeys } from './keys.mjs'
import { createLogin, ORIGIN, STORE } from './login.mjs'
import { findPlayer } from './player.mjs'
import { createSpeech } from './speech.mjs'
import { useWideFont } from './text.mjs'
import { nameReadings, VOICE_FILES } from './voice-files.mjs'

const usage = `使い方: kohako
  （なし）      本人の会話につなぐ。初めにブラウザでの本人ログインが要る（^G で登録した端末では、次から要らない）
  --verify      検証用の会話で動かす（codex-workspace の中だけ。本人の会話とは混ざらない）
  --voice       ログインしたら読み上げを始める（中では ^T で入れる・切る）
  --no-face     コハコの絵を出さない
  --font=basic  絵文字などを 〓 に置き換える（IS01 では自動）
  --font=wide   置き換えない（PC では自動）`

const args = process.argv.slice(2)
const verify = args.includes('--verify')
const unknown = args.find((a) => !['--verify', '--voice', '--no-face', '--font=basic', '--font=wide', '--help'].includes(a))
if (unknown || args.includes('--help')) {
  console.error(usage)
  process.exit(unknown ? 64 : 0)
}
if (!process.stdin.isTTY || !process.stdout.isTTY) {
  console.error('端末の中で動かしてください。')
  process.exit(64)
}

const out = process.stdout
// 端末の時計がずれていても送れるように、期限は家の応答の時刻で決める。
let skew = 0
const serverNow = () => Date.now() + skew
const timed = async (url, init) => {
  const res = await fetch(url, init)
  const at = Date.parse(res.headers.get('date') ?? '')
  if (at) skew = Math.abs(at - Date.now()) > 5000 ? at - Date.now() : 0
  return res
}
// 試験用に、同じ端末の中の模擬の家へ向ける。証明を外へ送らないよう、行き先は 127.0.0.1 だけ。
const local = /^http:\/\/127\.0\.0\.1:\d+$/.exec(process.env.KOHAKO_CUI_TEST_ORIGIN ?? '')?.[0]
const origin = local ?? ORIGIN
const login = verify
  ? undefined
  : createLogin({ origin, store: local ? `${local}/store/` : STORE, fetch: timed, now: serverNow, open: openBrowser, onChange: () => paint() })
const device = verify ? undefined : createDevice({ origin, onGone: (erased) => app.deviceGone(erased) })
const api = createApi(
  verify
    ? { base: process.env.KOHAKO_CUI_BASE ?? VERIFY_BASE, headers: verifierHeaders(process.env.KOHAKO_CUI_TOKEN_FILE), fetch: timed }
    : { base: `${origin}/kohako/api/v1/`, headers: login.headers, device, fetch: timed },
)
// IS01 の字体は CP932 の範囲だけ。検証用は IS01 の画面に映す使い方がある。
useWideFont(args.includes('--font=wide') || (!args.includes('--font=basic') && !verify && process.arch !== 'arm'))

/** PC では既定のブラウザを開く。開けなくても画面の QR と URL で進める。 */
function openBrowser(url) {
  const { DISPLAY, WAYLAND_DISPLAY } = process.env
  const [cmd, ...rest] =
    process.platform === 'darwin' ? ['open'] : process.platform === 'win32' ? ['rundll32', 'url.dll,FileProtocolHandler'] : DISPLAY || WAYLAND_DISPLAY ? ['xdg-open'] : []
  if (cmd) spawn(cmd, [...rest, url], { stdio: 'ignore', detached: true }).on('error', () => {}).unref()
}
const faces = createFaces({ alert, failed, guiding, happy, idle, listening, offline, stopped, thinking }, args.includes('--no-face') ? 0 : colorDepth(process.env))
// IS01 では、隣に置いた NEON 版の合成（voice-arm/）を使う。無ければほかの端末と同じ合成。
const native = join(dirname(realpathSync(process.argv[1])), 'kohako-voice')
async function loadEngine() {
  const models = await fetchModels(api.download, VOICE_FILES)
  if (process.arch === 'arm' && existsSync(native)) return startNative(models, { file: native, names: nameReadings })
  return startEngine(models, { file: process.argv[1] })
}
const makeSpeech = (onChange) => createSpeech({ findPlayer, loadEngine, onChange })
const keys = createKeys()
let painted = [], queued = false, lastKey = Date.now(), lastRead = 0, escape

const app = createApp({ api, login, device, deviceName: hostname().slice(0, 32), serverNow, limit: verify ? 500 : 100_000, label: verify ? '（検証用）' : '', faces, makeSpeech, onChange: paint, onQuit: () => leave(0) })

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
  app.speech.close()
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
    app.speech.close()
    process.exit(1)
  })

function read() {
  lastRead = Date.now()
  void app.refresh()
}
app.start()
let wantVoice = args.includes('--voice')
// 触っている間は 15 秒ごと、10 分触らなければ 60 秒ごとに、ほかの画面での発言を読む。
setInterval(() => {
  const every = Date.now() - lastKey > 600_000 ? 60_000 : 15_000
  if (!app.sender.busy && Date.now() - lastRead >= every) read()
  if (wantVoice && (verify || device.ready || login.state.phase === 'in')) {
    wantVoice = false
    if (app.speech.phase === 'off') app.speech.toggle()
  }
  if (app.tick() || app.sender.busy) paint()
}, 1000)
