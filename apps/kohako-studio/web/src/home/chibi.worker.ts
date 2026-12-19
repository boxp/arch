// BOXP-1320: chibi-tts を端末で合成する Worker。モデルは同じ家のサイト（CHIBI_MODEL_BASE）から取り、chibi-runtime が
// catalog のサイズと SHA-256 を確かめて Cache Storage に置く（2 回目以降は取りに行かない）。文は外へ送らない。
import { load, type Speaker } from 'chibi-runtime/tts'
import { CHIBI_MODEL_BASE, type ChibiReply, type ChibiRequest, encodeWav, speakOrSilence } from './chibi'

const scope = self as unknown as {
  location: { origin: string }
  onmessage: ((e: MessageEvent<ChibiRequest>) => void) | null
  postMessage(message: ChibiReply, transfer: Transferable[]): void
}
let loading: Promise<Speaker> | null = null
// 要求は 1 件ずつ順に処理する（WASM は 1 スレッド）。
let queue: Promise<void> = Promise.resolve()

async function handle({ id, text, voice }: ChibiRequest) {
  let loadMs: number | undefined
  try {
    if (!loading) {
      const started = performance.now()
      loading = load('chibi-tts', { base: new URL(CHIBI_MODEL_BASE, scope.location.origin).href })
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
    if (loadMs !== undefined) loading = null
    scope.postMessage({ id, ok: false, error: e instanceof Error ? e.message : String(e), loadMs }, [])
  }
}
scope.onmessage = (e) => {
  queue = queue.then(() => handle(e.data))
}
