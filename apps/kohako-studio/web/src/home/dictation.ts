import { must } from '../must'
import { pcm16 } from '../studio/model'
import type { LocalSession } from './local-asr'

export type DictationState = 'idle' | 'starting' | 'recording' | 'transcribing'
export type CaptionPhase = 'idle' | 'recording' | 'finalizing'
export type CaptionEvent = 'start' | 'stop' | 'cancel' | 'partial' | 'stalePartial' | 'final' | 'staleFinal'
export function captionStep(
  phase: CaptionPhase,
  event: CaptionEvent,
): [CaptionPhase, 'none' | 'show' | 'clear' | 'append'] {
  if (event === 'cancel') return ['idle', 'clear']
  if (phase === 'idle' && event === 'start') return ['recording', 'none']
  if (phase === 'recording' && event === 'stop') return ['finalizing', 'clear']
  if (phase === 'recording' && event === 'partial') return ['recording', 'show']
  if (phase === 'finalizing' && event === 'final') return ['idle', 'append']
  return [phase, 'none']
}
type Result = { status: number; data: Record<string, unknown> | null }
type Resources = {
  stream: MediaStream
  context: AudioContext
  source: MediaStreamAudioSourceNode
  processor: ScriptProcessorNode
  chunks: Float32Array[]
  size: number
  /** 二乗の和（無音の判定用）。 */
  energy: number
  /** BOXP-1388: 端末内で認識する録音。録音の開始時に決まり、途中で変わらない。ある間は deps.transcribe を呼ばない。 */
  local: LocalSession | null
  timer: number
  tick: number
  started: number
  partial?: Promise<void>
  nextPartial: number
  ended?: () => void
}
export function captionsAllowed(search: string, available: boolean): boolean {
  const value = new URLSearchParams(search).get('captions')
  return available && (value === null || value === '1')
}
export function supportsDictation(env: { secure: boolean; getUserMedia: unknown; audioContext: unknown }): boolean {
  return env.secure && typeof env.getUserMedia === 'function' && typeof env.audioContext === 'function'
}
export function appendDictation(draft: string, text: string): string {
  return draft + (draft ? '\n' : '') + text.trim()
}
export const LOCAL_ASR_ERROR =
  '「この端末の中」での音声認識に失敗しました。録音は捨て、どこにも送っていません。もう一度録音するか、設定の「音声入力の認識」で Haas に戻せます。'
export function createDictation(deps: {
  getUserMedia: (constraints: MediaStreamConstraints) => Promise<MediaStream>
  createContext: () => AudioContext
  transcribe: (pcm: Uint8Array, options?: { partial: boolean; signal: AbortSignal }) => Promise<Result>
  /** 端末内で認識する時だけ、その録音の受け口を返す（BOXP-1388）。null なら従来どおり transcribe で認識する。 */
  openLocal?: (handlers: { onCaption: (text: string) => void; onFail: () => void }) => LocalSession | null
  captionsEnabled?: (local: boolean) => boolean
  onCaption?: (text: string) => void
  now: () => number
  setTimeout: (fn: () => void, ms: number) => number
  clearTimeout: (id: number) => void
  onState: (state: DictationState, seconds: number) => void
  onError: (text: string) => void
  onAuth: (status: number, data: Result['data']) => void
  onText: (text: string) => void
}) {
  let state: DictationState = 'idle',
    generation = 0,
    resources: Resources | null = null,
    captionPhase: CaptionPhase = 'idle',
    pendingAbort: AbortController | undefined,
    pendingLocal: LocalSession | null = null
  const update = (next: DictationState, seconds = 0) => {
    state = next
    if (next === 'idle') captionPhase = 'idle'
    deps.onState(next, seconds)
  }
  async function release(r: Resources) {
    deps.clearTimeout(r.timer)
    deps.clearTimeout(r.tick)
    r.processor.onaudioprocess = null
    r.processor.disconnect()
    r.source.disconnect()
    r.stream.getTracks().forEach((t) => {
      if (r.ended) t.removeEventListener?.('ended', r.ended)
      t.stop()
    })
    await r.context.close().catch(() => {})
  }
  async function cancel() {
    ++generation
    captionPhase = captionStep(captionPhase, 'cancel')[0]
    deps.onCaption?.('')
    const r = resources
    pendingAbort?.abort()
    pendingAbort = undefined
    pendingLocal?.cancel()
    pendingLocal = null
    r?.local?.cancel()
    resources = null
    update('idle')
    if (r) await release(r)
  }
  async function start() {
    if (state !== 'idle') return
    const id = ++generation
    update('starting')
    let stream: MediaStream | undefined,
      context: AudioContext | undefined,
      source: MediaStreamAudioSourceNode | undefined,
      processor: ScriptProcessorNode | undefined,
      mine: Resources | undefined
    try {
      stream = await deps.getUserMedia({ audio: { channelCount: 1, echoCancellation: true, noiseSuppression: true } })
      if (id !== generation) {
        stream.getTracks().forEach((t) => {
          t.stop()
        })
        return
      }
      context = deps.createContext()
      source = context.createMediaStreamSource(stream)
      processor = context.createScriptProcessor(4096, 1, 1)
      const r: Resources = {
        stream,
        context,
        source,
        processor,
        chunks: [],
        size: 0,
        energy: 0,
        local: null,
        timer: 0,
        tick: 0,
        started: deps.now(),
        nextPartial: deps.now() + 1000,
      }
      mine = r
      resources = r
      r.local =
        deps.openLocal?.({
          onCaption: (text) => {
            if (id !== generation || captionStep(captionPhase, 'partial')[1] !== 'show') return
            if (deps.captionsEnabled?.(true)) deps.onCaption?.(text.trim())
          },
          onFail: () => {
            if (id !== generation) return
            void cancel()
            deps.onError(LOCAL_ASR_ERROR)
          },
        }) ?? null
      const ended = () => {
        if (id === generation) void cancel()
      }
      r.ended = ended
      stream.getTracks().forEach((t) => {
        t.addEventListener?.('ended', ended)
      })
      processor.onaudioprocess = (e) => {
        const chunk = new Float32Array(e.inputBuffer.getChannelData(0))
        r.size += chunk.length
        for (const sample of chunk) r.energy += sample * sample
        if (r.local) {
          r.local.push(chunk, r.context.sampleRate)
          return
        }
        r.chunks.push(chunk)
        // 1秒の tick 直後に音声が1秒分に達した場合も、次の tick まで待たない。
        if (resources === r && deps.now() >= r.nextPartial) partial()
      }
      source.connect(processor)
      processor.connect(context.destination)
      captionPhase = captionStep(captionPhase, 'start')[0]
      const partial = () => {
        if (
          r.local ||
          !deps.captionsEnabled?.(false) ||
          r.partial ||
          deps.now() < r.nextPartial ||
          r.size < r.context.sampleRate
        )
          return
        const length = Math.min(r.size, Math.floor(r.context.sampleRate * 12))
        const truncated = r.size > length
        const samples = new Float32Array(length)
        let remaining = length
        for (let i = r.chunks.length - 1; i >= 0 && remaining > 0; i--) {
          const chunk = r.chunks[i],
            take = Math.min(remaining, chunk.length)
          remaining -= take
          samples.set(chunk.subarray(chunk.length - take), remaining)
        }
        const controller = new AbortController()
        pendingAbort = controller
        let timeout = 0
        const deadline = new Promise<null>((resolve) => {
          timeout = deps.setTimeout(() => {
            controller.abort()
            resolve(null)
          }, 5000)
        })
        const request = Promise.resolve()
          .then(() =>
            deps.transcribe(pcm16(samples, r.context.sampleRate), { partial: true, signal: controller.signal }),
          )
          .catch(() => null)
        r.partial = Promise.race([request, deadline])
          .then((result) => {
            if (
              id === generation &&
              captionStep(captionPhase, 'partial')[1] === 'show' &&
              result?.status === 200 &&
              typeof result.data?.text === 'string'
            ) {
              const text = result.data.text.trim()
              deps.onCaption?.(text ? `${truncated ? '…' : ''}${text}` : '')
            }
          })
          .finally(() => {
            deps.clearTimeout(timeout)
            if (pendingAbort === controller) pendingAbort = undefined
            r.partial = undefined
            r.nextPartial = deps.now() + 1000
          })
      }
      const tick = () => {
        if (resources !== r) return
        partial()
        update('recording', Math.min(30, Math.floor((deps.now() - r.started) / 1000)))
        r.tick = deps.setTimeout(tick, 1000)
      }
      r.timer = deps.setTimeout(() => void stop(), 30000)
      tick()
    } catch (e) {
      // Release only what this attempt acquired; a stale attempt must never touch a newer recording's resources.
      if (mine) {
        if (resources === mine) resources = null
        mine.local?.cancel()
        await release(mine)
      } else {
        processor?.disconnect()
        source?.disconnect()
        stream?.getTracks().forEach((t) => {
          t.stop()
        })
        if (context) await context.close().catch(() => {})
      }
      if (id !== generation) return
      const name =
        e instanceof Error || (typeof e === 'object' && e !== null && 'name' in e)
          ? String((e as { name: unknown }).name)
          : ''
      deps.onError(
        name === 'NotAllowedError' || name === 'SecurityError'
          ? 'マイクの使用が許可されていません。ブラウザのサイト設定でマイクを許可してください。'
          : name === 'NotFoundError' || name === 'OverconstrainedError'
            ? 'マイクが見つかりません。'
            : name === 'NotReadableError'
              ? 'マイクを他のアプリが使用中です。'
              : 'マイクを利用できません。',
      )
      update('idle')
    }
  }
  function dropLocal(r: Resources) {
    r.local?.cancel()
    pendingLocal = null
  }
  async function recognize(r: Resources): Promise<Result> {
    if (r.local) return { status: 200, data: { text: await r.local.finish() } }
    const samples = new Float32Array(r.size)
    let offset = 0
    for (const chunk of r.chunks) {
      samples.set(chunk, offset)
      offset += chunk.length
    }
    const controller = new AbortController()
    pendingAbort = controller
    return deps.transcribe(pcm16(samples, r.context.sampleRate).slice(0, 960000), {
      partial: false,
      signal: controller.signal,
    })
  }
  async function stop() {
    const r = resources
    if (!r || state !== 'recording') return
    const id = generation
    resources = null
    captionPhase = captionStep(captionPhase, 'stop')[0]
    deps.onCaption?.('')
    update('transcribing')
    pendingLocal = r.local
    await release(r)
    if (r.partial) await r.partial
    if (id !== generation) return
    if (r.size < r.context.sampleRate * 0.5) {
      dropLocal(r)
      deps.onError('0.5秒以上話してください。')
      update('idle')
      return
    }
    if (Math.sqrt(r.energy / r.size) < 0.004) {
      dropLocal(r)
      deps.onError('声が聞き取れませんでした。もう一度お試しください。')
      update('idle')
      return
    }
    try {
      const result = await recognize(r)
      if (id !== generation) return
      if (result.status === 401 || result.status === 403) deps.onAuth(result.status, result.data)
      else if (
        result.status === 422 ||
        result.data?.error === 'no_speech' ||
        (result.status === 200 && (typeof result.data?.text !== 'string' || !result.data.text.trim()))
      )
        deps.onError('音声を認識できませんでした。')
      else if (result.status === 413) deps.onError('録音が長すぎます（最大30秒までです）。')
      else if (result.status !== 200) deps.onError('音声認識に接続できませんでした。もう一度お試しください。')
      else if (captionStep(captionPhase, 'final')[1] === 'append') {
        captionPhase = captionStep(captionPhase, 'final')[0]
        deps.onText((must(result.data).text as string).trim())
      }
    } catch {
      if (id === generation)
        deps.onError(r.local ? LOCAL_ASR_ERROR : '音声認識に接続できませんでした。もう一度お試しください。')
    } finally {
      if (id === generation) {
        pendingAbort = undefined
        pendingLocal = null
        captionPhase = 'idle'
        update('idle')
      }
    }
  }
  return {
    start,
    stop,
    cancel,
    get state() {
      return state
    },
  }
}
