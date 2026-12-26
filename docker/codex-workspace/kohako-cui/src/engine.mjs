// 合成のプロセス（同じファイルを --voice-worker で起動したもの）を 1 つ持つ。声の重みは親が取って照合し、メモリのまま渡す。
import { fork } from 'node:child_process'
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

/** 合成のプロセスを起動して読み込ませる。models は fetchModels の結果。 */
export async function startEngine(models, { file, args = ['--voice-worker'], loadMs = 120_000 } = {}) {
  // 引数・環境に文や証明を入れない。会話より優先度を下げ、IS01 で打鍵を待たせない。
  const child = fork(file, args, { serialization: 'advanced', stdio: ['ignore', 'ignore', 'ignore', 'ipc'], execArgv: [] })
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
  child.on('message', ({ id, error, ...result }) => {
    const p = waiting.get(id)
    waiting.delete(id)
    if (error) p?.no(fail('engine'))
    else p?.ok(result)
  })
  const ask = (message) =>
    new Promise((ok, no) => {
      if (!alive) return no(fail('engine'))
      const id = next++
      waiting.set(id, { ok, no })
      child.send({ id, ...message }, (e) => {
        if (e && waiting.delete(id)) no(fail('engine'))
      })
    })
  const close = () => child.kill('SIGKILL')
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
