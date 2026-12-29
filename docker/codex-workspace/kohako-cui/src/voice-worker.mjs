// 合成のプロセスの中身。コハコ G の重みと chibi-yomi をメモリだけで使う。文も音も親との間だけで渡し、書き出さない。
import { Speaker } from 'chibi-runtime/tts'
import { writeFileSync } from 'node:fs'
import { speakOrSilence } from '../../../../apps/kohako-studio/web/src/home/chibi.ts'
import * as tts from '../node_modules/chibi-runtime/dist/tts/web/simd/chibi_tts.js'
import ttsWasm from '../node_modules/chibi-runtime/dist/tts/web/simd/chibi_tts_bg.wasm'
import * as yomi from '../node_modules/chibi-runtime/dist/yomi/web/simd/chibi_yomi.js'
import yomiWasm from '../node_modules/chibi-runtime/dist/yomi/web/simd/chibi_yomi_bg.wasm'

function place(module, wasm, bytes) {
  module.initSync({ module: wasm })
  const at = module.reserve(bytes.length)
  new Uint8Array(module.wasm_memory().buffer, at, bytes.length).set(bytes)
}

export function runVoiceWorker() {
  let speaker
  // メモリが足りない時は、会話ではなくこちらを先に消してもらう。
  try {
    writeFileSync('/proc/self/oom_score_adj', '1000')
  } catch {}
  process.on('disconnect', () => process.exit(0))
  process.on('message', ({ id, models, text }) => {
    try {
      if (models) {
        const [voice, reading, words] = models
        place(yomi, yomiWasm, reading)
        const reader = yomi.Reader.from_reserved()
        reader.set_dictionary(new TextDecoder().decode(words))
        place(tts, ttsWasm, voice)
        speaker = new Speaker(tts.Synthesizer.from_reserved(), reader)
        return process.send({ id })
      }
      const { audio } = speakOrSilence(speaker, text, 'kohako-akarui')
      const pcm = Buffer.alloc(audio.length * 2)
      for (let i = 0; i < audio.length; i++) pcm.writeInt16LE(Math.round(Math.max(-1, Math.min(1, audio[i])) * 32767), i * 2)
      process.send({ id, pcm, rate: speaker.sampleRate })
    } catch {
      // 文を含みうる message は渡さない。
      process.send({ id, error: true })
    }
  })
}
