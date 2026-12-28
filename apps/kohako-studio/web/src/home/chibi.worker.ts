// 標準モデルと辞書は chibi-runtime がキャッシュする。G の重みは検証済みのバイト列を直接渡し、メモリだけで使う。
import { load, type Speaker } from 'chibi-runtime/tts'
import { fetchVoiceG } from './voice-g'
import { CHIBI_MODEL_BASE, type ChibiReply, type ChibiRequest, encodeWav, speakOrSilence } from './chibi'

const scope = self as unknown as {
  location: { origin: string }
  onmessage: ((e: MessageEvent<ChibiRequest>) => void) | null
  postMessage(message: ChibiReply, transfer: Transferable[]): void
}
let loading: Promise<Speaker> | null = null
let model: 'g' | 'standard' | null = null
// 要求は 1 件ずつ順に処理する（WASM は 1 スレッド）。
let queue: Promise<void> = Promise.resolve()

async function handle({ id, text, voice }: ChibiRequest) {
  let loadMs: number | undefined
  try {
    const requestedModel = voice === 'kohako-akarui' ? 'g' : 'standard'
    if (!loading || model !== requestedModel) {
      const started = performance.now()
      model = requestedModel
      loading = (async () => {
        const bytes = requestedModel === 'g' ? await fetchVoiceG() : 'chibi-tts'
        return load(bytes, { base: new URL(CHIBI_MODEL_BASE, scope.location.origin).href })
      })()
      try {
        await loading
      } finally {
        loadMs = Math.round(performance.now() - started)
      }
    }
    const speaker = await loading
    const started = performance.now()
    const { audio } = speakOrSilence(speaker, text, voice)
    const synthMs = Math.round(performance.now() - started)
    const wav = encodeWav(audio, speaker.sampleRate)
    scope.postMessage({ id, ok: true, wav, synthMs, seconds: audio.length / speaker.sampleRate, loadMs }, [wav])
  } catch (e) {
    // 読み込みの失敗は覚えず、次の要求で読み込みから試す。
    if (loadMs !== undefined) {
      loading = null
      model = null
    }
    scope.postMessage({ id, ok: false, error: e instanceof Error ? e.message : String(e), loadMs }, [])
  }
}
scope.onmessage = (e) => {
  queue = queue.then(() => handle(e.data))
}
