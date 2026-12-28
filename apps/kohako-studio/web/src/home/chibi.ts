// BOXP-1320: 端末で合成する試用声 chibi-tts（仕様 vault Projects/kohako-home/tts-trial-voice-spec.md「端末で合成する試用声」）。
// 合成は Web Worker の WebAssembly（chibi.worker.ts）で行い、文は端末の外へ出さない。このモジュールは Worker との受け渡しと
// WAV への書き出しだけを持ち、chibi-runtime 本体は Worker 側だけが読み込む（選んだ時だけ取りに行く）。

export type ChibiVoiceName = 'mio' | 'yamato' | 'kohako-akarui'
/** 設定の保存値 → chibi-tts の声。chibi 以外の声は null。 */
export function chibiVoice(voice: string): ChibiVoiceName | null {
  if (voice === 'chibi-mio') return 'mio'
  if (voice === 'chibi-yamato') return 'yamato'
  if (voice === 'chibi-g') return 'kohako-akarui'
  return null
}
/** モデルを置く場所（同じ家のサイト。画像のビルドで固定 revision から取り、SHA-256 を確かめて同梱する）。 */
export const CHIBI_MODEL_BASE = '/kohako/chibi'
/** 日本語として読めない区切りの代わりに置く無音。 */
export const CHIBI_SILENCE_SECONDS = 0.05

export type ChibiRequest = { id: number; text: string; voice: ChibiVoiceName }
export type ChibiReply =
  | { id: number; ok: true; wav: ArrayBuffer; synthMs: number; seconds: number; loadMs?: number }
  | { id: number; ok: false; error: string; loadMs?: number }

/** 16-bit モノラル PCM の WAV。 */
export function encodeWav(samples: Float32Array, sampleRate: number): ArrayBuffer {
  const buffer = new ArrayBuffer(44 + samples.length * 2),
    view = new DataView(buffer)
  const ascii = (offset: number, s: string) => {
    for (let i = 0; i < s.length; i++) view.setUint8(offset + i, s.charCodeAt(i))
  }
  ascii(0, 'RIFF')
  view.setUint32(4, 36 + samples.length * 2, true)
  ascii(8, 'WAVE')
  ascii(12, 'fmt ')
  view.setUint32(16, 16, true)
  view.setUint16(20, 1, true)
  view.setUint16(22, 1, true)
  view.setUint32(24, sampleRate, true)
  view.setUint32(28, sampleRate * 2, true)
  view.setUint16(32, 2, true)
  view.setUint16(34, 16, true)
  ascii(36, 'data')
  view.setUint32(40, samples.length * 2, true)
  for (let i = 0; i < samples.length; i++) {
    const v = Math.max(-1, Math.min(1, samples[i]))
    view.setInt16(44 + i * 2, Math.round(v * 32767), true)
  }
  return buffer
}

type Reading = [word: string, reading: string]
// BOXP-1414: 読みの正本があり、登録しないと誤読する固有名詞だけ（仕様「固有名詞の読み」）。未確定の読みは足さない。
const NAMES: { word: string; reading: string; found: RegExp; part?: RegExp }[] = [
  { word: 'Hermes', reading: 'ヘルメス', found: /hermes/i },
  { word: 'golyat', reading: 'ゴリアテ', found: /golyat/i },
  { word: 'lolice', reading: 'ロリス', found: /lolice/i },
  { word: 'Claude', reading: 'クロード', found: /claude/i },
  // 「十一箱」「第一箱」「一箱根」の一部は名前ではない。登録は区切り全体に効くため、1 つでもあれば使わない。
  { word: '一箱', reading: 'ヒトハコ', found: /一箱/, part: /[\d０-９〇一二三四五六七八九十百千万第]一箱|一箱根/ },
]
export function nameReadings(text: string): Reading[] {
  return NAMES.filter((n) => n.found.test(text) && !n.part?.test(text)).map((n) => [n.word, n.reading])
}

type SpeakerLike = {
  sampleRate: number
  speak(text: string, options: { voice: string; words: Reading[] }): { audio: Float32Array }
}
/** 合成する。日本語として読めない区切り（chibi-tts が文を見つけない）は短い無音にして読み上げを止めない。 */
export function speakOrSilence(speaker: SpeakerLike, text: string, voice: ChibiVoiceName): { audio: Float32Array } {
  try {
    return speaker.speak(text, { voice, words: nameReadings(text) })
  } catch (e) {
    if (e instanceof Error && /Japanese sentences only/.test(e.message))
      return { audio: new Float32Array(Math.round(speaker.sampleRate * CHIBI_SILENCE_SECONDS)) }
    throw e
  }
}

export type ChibiStats = {
  loads: { ms: number; ok: boolean }[]
  syntheses: { ms: number; seconds: number; chars: number }[]
}
const STATS_MAX = 40

type WorkerLike = Pick<Worker, 'postMessage' | 'terminate'> & {
  onmessage: ((e: MessageEvent<ChibiReply>) => void) | null
  onerror: ((e: unknown) => void) | null
}

/**
 * Worker を 1 つだけ作って使い続け、区切りごとの合成を頼む。Worker が壊れたら（読み込めない・SIMD 非対応など）待っている要求を
 * 失敗にして捨て、次の要求で作り直す。90 秒の待ち上限を超えた時も同じく捨てる。モデルの読み込み失敗は Worker 側で忘れ、次の要求で読み込みから試す。
 */
export function createChibiEngine(deps: { createWorker(): Worker }) {
  let worker: WorkerLike | null = null,
    nextId = 1
  const pending = new Map<number, { resolve(b: Blob): void; reject(e: unknown): void; chars: number }>()
  const stats: ChibiStats = { loads: [], syntheses: [] }
  const keep = <T>(list: T[], item: T) => {
    list.push(item)
    if (list.length > STATS_MAX) list.shift()
  }
  function drop(error: Error) {
    worker?.terminate()
    worker = null
    for (const p of pending.values()) p.reject(error)
    pending.clear()
  }
  function current(): WorkerLike {
    if (worker) return worker
    const w = deps.createWorker() as unknown as WorkerLike
    w.onmessage = (e) => {
      const r = e.data
      const p = pending.get(r.id)
      if (r.loadMs !== undefined) keep(stats.loads, { ms: r.loadMs, ok: r.ok })
      if (!p) return
      pending.delete(r.id)
      if (r.ok) {
        keep(stats.syntheses, { ms: r.synthMs, seconds: r.seconds, chars: p.chars })
        p.resolve(new Blob([r.wav], { type: 'audio/wav' }))
      } else p.reject(Error(r.error || 'chibi_failed'))
    }
    w.onerror = () => {
      if (worker === w) drop(Error('chibi_worker_failed'))
    }
    worker = w
    return w
  }
  function synthesize(text: string, voice: ChibiVoiceName, signal: AbortSignal): Promise<Blob> {
    const aborted = () => new DOMException('stopped', 'AbortError')
    if (signal.aborted) return Promise.reject(aborted())
    const w = current(),
      id = nextId++
    return new Promise<Blob>((resolve, reject) => {
      const onAbort = () => {
        pending.delete(id)
        // 90 秒の待ち上限で打ち切られた: 読み込みや合成が終わらない Worker の後ろに次の要求を並べないよう、Worker ごと捨てる。
        // 本人の停止（理由なし）では捨てない（合成は数十〜数百 ms で終わる）。
        const timedOut = signal.reason instanceof Error && signal.reason.message === 'timeout'
        reject(timedOut ? signal.reason : aborted())
        if (timedOut && worker === w) drop(Error('chibi_timeout'))
      }
      signal.addEventListener('abort', onAbort, { once: true })
      pending.set(id, {
        resolve: (b) => {
          signal.removeEventListener('abort', onAbort)
          resolve(b)
        },
        reject: (e) => {
          signal.removeEventListener('abort', onAbort)
          reject(e)
        },
        chars: Array.from(text).length,
      })
      w.postMessage({ id, text, voice } satisfies ChibiRequest)
    })
  }
  return { synthesize, stats }
}
