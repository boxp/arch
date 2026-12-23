// BOXP-1388: 端末内の音声認識 chibi-asr（仕様 vault Projects/kohako-voice-captions/spec.md「端末内認識の選択」）。
// 認識は Web Worker の WebAssembly（local-asr.worker.ts）で行う。録音も認識文もこのモジュールと Worker の間だけを通り、
// 通信・保存・ログ化はしない。失敗しても別の認識先へは切り替えない（切り替える道を持たない）。

/** 停止してから確定文を待つ上限（準備が終わらない・認識が終わらない時に Worker ごと捨てる）。 */
export const LOCAL_ASR_TIMEOUT_MS = 90_000

export type AsrRequest =
  | { type: 'load' }
  | { type: 'start'; id: number }
  | { type: 'push'; id: number; samples: Int16Array }
  | { type: 'finish'; id: number }
  | { type: 'cancel'; id: number }
export type AsrReply =
  | { type: 'ready'; loadMs: number }
  /** 準備の失敗。待っている録音はすべて失敗になる。 */
  | { type: 'loadFailed'; loadMs: number }
  | { type: 'caption'; id: number; text: string }
  | { type: 'final'; id: number; text: string; ms: number }
  | { type: 'failed'; id: number }

/** 録音の区切りごとに 16 kHz・16-bit へ直す。studio/model の pcm16 を録音全体に掛けた結果と同じ値を順に返す。 */
export function createDownsampler(rate: number): (chunk: Float32Array) => Int16Array {
  let rest = new Float32Array(0),
    /** rest の先頭が録音全体の何標本目か。 */
    base = 0,
    /** 次に作る 16 kHz の標本の番号。 */
    next = 0
  return (chunk) => {
    const all = new Float32Array(rest.length + chunk.length)
    all.set(rest)
    all.set(chunk, rest.length)
    const total = base + all.length,
      out = new Int16Array(Math.max(0, Math.floor((total * 16000) / rate) - next))
    for (let i = 0; i < out.length; i++, next++) {
      const start = Math.floor((next * rate) / 16000),
        end = Math.max(start + 1, Math.floor(((next + 1) * rate) / 16000))
      let sum = 0
      for (let j = start; j < end; j++) sum += all[j - base] ?? 0
      const value = Math.max(-1, Math.min(1, sum / (end - start)))
      out[i] = value < 0 ? value * 32768 : value * 32767
    }
    const keep = Math.min(total, Math.floor((next * rate) / 16000))
    rest = all.slice(keep - base)
    base = keep
    return out
  }
}

export type LocalAsrStatus = 'idle' | 'loading' | 'ready' | 'failed'
export type LocalAsrStats = { loads: { ms: number; ok: boolean }[]; finals: { ms: number; seconds: number }[] }
export type LocalSession = {
  push(chunk: Float32Array, rate: number): void
  finish(): Promise<string>
  cancel(): void
}
type Handlers = { onCaption(text: string): void; onFail(): void }
type Entry = Handlers & {
  samples: number
  resample?: (chunk: Float32Array) => Int16Array
  timer?: number
  waiting?: { resolve(text: string): void; reject(e: Error): void }
}
type WorkerLike = Pick<Worker, 'terminate'> & {
  postMessage(message: AsrRequest, transfer?: Transferable[]): void
  onmessage: ((e: MessageEvent<AsrReply>) => void) | null
  onerror: ((e: unknown) => void) | null
}
const STATS_MAX = 40

export function createLocalAsr(deps: {
  createWorker(): Worker
  onStatus(status: LocalAsrStatus): void
  setTimeout(fn: () => void, ms: number): number
  clearTimeout(id: number): void
}) {
  let worker: WorkerLike | null = null,
    status: LocalAsrStatus = 'idle',
    nextId = 1
  const sessions = new Map<number, Entry>()
  const stats: LocalAsrStats = { loads: [], finals: [] }
  const keep = <T>(list: T[], item: T) => {
    list.push(item)
    if (list.length > STATS_MAX) list.shift()
  }
  const setStatus = (next: LocalAsrStatus) => {
    if (status === next) return
    status = next
    deps.onStatus(next)
  }
  function take(id: number): Entry | undefined {
    const s = sessions.get(id)
    sessions.delete(id)
    if (s?.timer !== undefined) deps.clearTimeout(s.timer)
    return s
  }
  function fail(id: number, error: Error) {
    const s = take(id)
    if (s?.waiting) s.waiting.reject(error)
    else s?.onFail()
  }
  /** Worker を捨てる。次に使う時は作り直して準備からやり直す。 */
  function drop(next: LocalAsrStatus, error: Error) {
    worker?.terminate()
    worker = null
    setStatus(next)
    for (const id of [...sessions.keys()]) fail(id, error)
  }
  function current(): WorkerLike {
    if (worker) return worker
    const w = deps.createWorker() as unknown as WorkerLike
    w.onmessage = (e) => {
      if (worker !== w) return
      const m = e.data
      if (m.type === 'ready') {
        keep(stats.loads, { ms: m.loadMs, ok: true })
        setStatus('ready')
      } else if (m.type === 'loadFailed') {
        keep(stats.loads, { ms: m.loadMs, ok: false })
        drop('failed', Error('local_asr_load_failed'))
      } else if (m.type === 'caption') sessions.get(m.id)?.onCaption(m.text)
      else if (m.type === 'failed') fail(m.id, Error('local_asr_failed'))
      else {
        const s = take(m.id)
        if (!s) return
        keep(stats.finals, { ms: m.ms, seconds: s.samples / 16000 })
        s.waiting?.resolve(m.text)
      }
    }
    w.onerror = () => {
      if (worker === w) drop('failed', Error('local_asr_worker_failed'))
    }
    worker = w
    setStatus('loading')
    w.postMessage({ type: 'load' })
    return w
  }
  function open(handlers: Handlers): LocalSession {
    const w = current(),
      id = nextId++,
      s: Entry = { ...handlers, samples: 0 }
    sessions.set(id, s)
    w.postMessage({ type: 'start', id })
    return {
      push(chunk, rate) {
        if (sessions.get(id) !== s) return
        s.resample ??= createDownsampler(rate)
        const samples = s.resample(chunk)
        s.samples += samples.length
        w.postMessage({ type: 'push', id, samples }, [samples.buffer])
      },
      finish() {
        if (sessions.get(id) !== s) return Promise.reject(Error('local_asr_failed'))
        return new Promise<string>((resolve, reject) => {
          s.waiting = { resolve, reject }
          s.timer = deps.setTimeout(() => drop('failed', Error('local_asr_timeout')), LOCAL_ASR_TIMEOUT_MS)
          w.postMessage({ type: 'finish', id })
        })
      },
      cancel() {
        if (sessions.get(id) !== s) return
        take(id)
        w.postMessage({ type: 'cancel', id })
        s.waiting?.reject(Error('local_asr_cancelled'))
      },
    }
  }
  return {
    /** モデルの準備だけを始める（設定で選んだ時）。 */
    prepare: () => void current(),
    open,
    /** Worker を止めてメモリを返す（Haas へ戻した時）。 */
    dispose() {
      if (worker) drop('idle', Error('local_asr_disposed'))
      else setStatus('idle')
    },
    stats,
  }
}
