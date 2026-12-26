// 合成のプロセスを 1 つ持つ。声の重みは親が取って照合し、メモリのまま渡す。
// ふつうは同じファイルを --voice-worker で起動したもの。IS01 では隣に置いた kohako-voice（voice-arm/）。
import { fork, spawn } from 'node:child_process'
import { createHash } from 'node:crypto'
import { constants, setPriority } from 'node:os'

const fail = (code) => Object.assign(new Error(code), { code })

/** files は [{path, size, sha256}]。download(path) は {status, bytes}。 */
export async function fetchModels(download, files) {
  const out = []
  for (const { path, size, sha256 } of files) {
    const { status, bytes } = await download(path)
    if (status === 401 || status === 403) throw fail('login')
    if (status !== 200 || bytes.length !== size || createHash('sha256').update(bytes).digest('hex') !== sha256) throw fail('fetch')
    out.push(bytes)
  }
  return out
}

/** 起動した合成のプロセスへの頼みごと。send(id, message, 失敗を知らせる口) で渡し、answer(id, 結果) で返す。 */
async function connect(child, models, loadMs, send) {
  const waiting = new Map()
  let next = 1, alive = true
  const closed = new Promise((resolve) => {
    child.on('error', resolve)
    child.on('exit', resolve)
  }).then(() => {
    alive = false
    for (const { no } of waiting.values()) no(fail('engine'))
    waiting.clear()
  })
  const answer = (id, result) => {
    const p = waiting.get(id)
    waiting.delete(id)
    if (result) p?.ok(result)
    else p?.no(fail('engine'))
  }
  const ask = (message) =>
    new Promise((ok, no) => {
      if (!alive) return no(fail('engine'))
      const id = next++
      waiting.set(id, { ok, no })
      send(id, message, answer)
    })
  const close = () => child.kill('SIGKILL')
  // 会話より優先度を下げ、IS01 で打鍵を待たせない。
  try {
    setPriority(child.pid, constants.priority.PRIORITY_BELOW_NORMAL)
  } catch {}
  const timer = setTimeout(close, loadMs)
  try {
    await ask({ models })
  } catch (e) {
    close()
    throw e
  } finally {
    clearTimeout(timer)
  }
  return { speak: (text) => ask({ text }), close, closed }
}

/** 合成のプロセスを起動して読み込ませる。models は fetchModels の結果。引数・環境に文や証明を入れない。 */
export function startEngine(models, { file, args = ['--voice-worker'], loadMs = 120_000 } = {}) {
  const child = fork(file, args, { serialization: 'advanced', stdio: ['ignore', 'ignore', 'ignore', 'ipc'], execArgv: [] })
  let reply
  child.on('message', ({ id, error, ...result }) => reply(id, error ? null : result))
  return connect(child, models, loadMs, (id, message, answer) => {
    reply = answer
    child.send({ id, ...message }, (e) => e && answer(id, null))
  })
}

const FAILED = 0xffffffff
/** kohako-voice（voice-arm/）を起動して読み込ませる。names(文) は [[語, 読み]]。長さと中身をパイプで渡し、頼んだ順に受け取る。 */
export function startNative(models, { file, args = [], names, loadMs = 120_000 }) {
  const child = spawn(file, args, { stdio: ['pipe', 'pipe', 'ignore'], env: {} })
  const asked = []
  let reply, parts = [], size = 0
  const take = (n) => {
    const all = Buffer.concat(parts)
    parts = [all.subarray(n)]
    size -= n
    return all.subarray(0, n)
  }
  let body = null
  child.stdout.on('data', (d) => {
    parts.push(d)
    size += d.length
    while (asked.length && size >= (body ?? 4)) {
      if (body === null) {
        const n = take(4).readUInt32LE()
        if (n === FAILED) reply(asked.shift(), null)
        else body = n
      } else {
        const pcm = take(body)
        body = null
        reply(asked.shift(), { pcm, rate: 24000 })
      }
    }
  })
  // 相手が先に消えた時の書き込みの失敗。待っている人には終了として知らせる。
  child.stdin.on('error', () => {})
  const put = (bytes) => {
    const head = Buffer.alloc(4)
    head.writeUInt32LE(bytes.length)
    child.stdin.write(head)
    child.stdin.write(bytes)
  }
  return connect(child, models, loadMs, (id, { models, text }, answer) => {
    reply = answer
    asked.push(id)
    if (models) for (const m of models) put(m)
    else put(Buffer.from(`${names(text).map((n) => n.join('\t')).join('\n')}\0${text}`))
  })
}
