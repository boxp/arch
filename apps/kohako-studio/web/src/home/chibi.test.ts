// BOXP-1320: 期待値は vault の Projects/kohako-home/tts-trial-voice-spec.md「端末で合成する試用声 chibi-tts」から取る。
import { readFileSync } from 'node:fs'
import { expect, it, vi } from 'vitest'
import {
  CHIBI_SILENCE_SECONDS,
  chibiVoice,
  createChibiEngine,
  encodeWav,
  speakOrSilence,
  type ChibiReply,
  type ChibiRequest,
} from './chibi'
import { parsePrefs, defaults } from './prefs'
import { createVoicePlayer, replyTextWaitMs } from './voice'

it('keeps コハク as the default and keeps a saved chibi voice as it is', () => {
  expect(defaults.voice).toBe('kohaku')
  expect(parsePrefs('{"voice":"chibi-mio"}').voice).toBe('chibi-mio')
  expect(parsePrefs('{"voice":"chibi-yamato"}').voice).toBe('chibi-yamato')
  expect(parsePrefs('{"voice":"chibi-other"}').voice).toBe('kohaku')
  expect(parsePrefs('{"voice":"drama3"}').voice).toBe('kohaku')
})

it('maps the standard chibi choices to a chibi-tts voice', () => {
  expect(chibiVoice('chibi-mio')).toBe('mio')
  expect(chibiVoice('chibi-yamato')).toBe('yamato')
  expect(chibiVoice('kohaku')).toBeNull()
  expect(chibiVoice('browser')).toBeNull()
  expect(chibiVoice('mio')).toBeNull()
})

it('waits 8s for chibi audio before showing the reply text, as for コハク', () => {
  expect(replyTextWaitMs('chibi-mio')).toBe(8000)
  expect(replyTextWaitMs('chibi-yamato')).toBe(8000)
})

it('labels the chibi choices and notes their licence and that the voices are not real people', () => {
  const html = readFileSync(new URL('../../home.html', import.meta.url), 'utf8')
  expect(html).toContain('<option value="chibi-mio">chibi-tts mio（端末で合成・試用）</option>')
  expect(html).toContain('<option value="chibi-yamato">chibi-tts yamato（端末で合成・試用）</option>')
  expect(html).toContain(
    'chibi-tts / chibi-yomi（Simulacra、Apache-2.0）。G・mio・yamato は Irodori-TTS（MIT）で文章から設計した合成の声で、実在の人の声ではありません。',
  )
})

it('writes 16-bit mono PCM WAV at the given rate', async () => {
  const wav = new DataView(encodeWav(new Float32Array([0, 1, -1, 2]), 24000))
  const text = (o: number) => String.fromCharCode(...new Uint8Array(wav.buffer, o, 4))
  expect(text(0)).toBe('RIFF')
  expect(text(8)).toBe('WAVE')
  expect(wav.getUint16(22, true)).toBe(1) // mono
  expect(wav.getUint32(24, true)).toBe(24000)
  expect(wav.getUint16(34, true)).toBe(16)
  expect(wav.getUint32(40, true)).toBe(8)
  expect([0, 1, 2, 3].map((i) => wav.getInt16(44 + i * 2, true))).toEqual([0, 32767, -32767, 32767])
})

it('skips a part that is not Japanese with 0.05s of silence instead of stopping', () => {
  expect(CHIBI_SILENCE_SECONDS).toBe(0.05)
  const speaker = {
    sampleRate: 24000,
    speak: vi.fn(() => {
      throw new Error('chibi-tts reads Japanese sentences only.')
    }),
  }
  const r = speakOrSilence(speaker, 'OK', 'mio')
  expect(r.audio.length).toBe(1200)
  expect(r.audio.every((v) => v === 0)).toBe(true)
  const broken = {
    sampleRate: 24000,
    speak: () => {
      throw new Error('memory access out of bounds')
    },
  }
  expect(() => speakOrSilence(broken, 'おはよう。', 'mio')).toThrow('memory access out of bounds')
})

type Fake = {
  posted: ChibiRequest[]
  onmessage: ((e: { data: ChibiReply }) => void) | null
  onerror: ((e: unknown) => void) | null
  terminate: ReturnType<typeof vi.fn>
  reply(r: ChibiReply): void
}
function fakeWorkers() {
  const workers: Fake[] = []
  const create = vi.fn(() => {
    const w: Fake = {
      posted: [],
      onmessage: null,
      onerror: null,
      terminate: vi.fn(),
      reply: (r) => w.onmessage?.({ data: r }),
      postMessage(this: void, m: ChibiRequest) {
        w.posted.push(m)
      },
    } as Fake & { postMessage(m: ChibiRequest): void }
    workers.push(w)
    return w as unknown as Worker
  })
  return { workers, create }
}
const wavReply = (id: number, extra: { synthMs?: number; loadMs?: number } = {}): ChibiReply => ({
  id,
  ok: true,
  wav: encodeWav(new Float32Array(2400), 24000),
  synthMs: 12,
  seconds: 0.1,
  ...extra,
})

it('uses one worker for every request, sends only the text and the voice, and returns a WAV blob', async () => {
  const f = fakeWorkers()
  const engine = createChibiEngine({ createWorker: f.create })
  const a = engine.synthesize('おはよう。', 'mio', new AbortController().signal)
  const b = engine.synthesize('こんばんは。', 'yamato', new AbortController().signal)
  expect(f.create).toHaveBeenCalledTimes(1)
  const [w] = f.workers
  expect(w.posted.map(({ text, voice }) => ({ text, voice }))).toEqual([
    { text: 'おはよう。', voice: 'mio' },
    { text: 'こんばんは。', voice: 'yamato' },
  ])
  w.reply(wavReply(w.posted[1].id, { synthMs: 20 }))
  w.reply(wavReply(w.posted[0].id, { loadMs: 300 }))
  const blob = await a
  expect(blob.type).toBe('audio/wav')
  await b
  // 記録には時間と音声長だけ。文の中身は残さない。
  expect(JSON.stringify(engine.stats)).not.toMatch(/おはよう|こんばんは/)
  expect(engine.stats.loads).toEqual([{ ms: 300, ok: true }])
  expect(engine.stats.syntheses.map((s) => s.ms)).toEqual([20, 12])
})

it('rejects a failed synthesis, and tries again with the same worker when it is still alive', async () => {
  const f = fakeWorkers()
  const engine = createChibiEngine({ createWorker: f.create })
  const a = engine.synthesize('おはよう。', 'mio', new AbortController().signal)
  const [w] = f.workers
  w.reply({ id: w.posted[0].id, ok: false, error: 'fetch failed', loadMs: 50 })
  await expect(a).rejects.toThrow('fetch failed')
  expect(engine.stats.loads).toEqual([{ ms: 50, ok: false }])
  const b = engine.synthesize('おはよう。', 'mio', new AbortController().signal)
  expect(f.create).toHaveBeenCalledTimes(1)
  w.reply(wavReply(w.posted[1].id))
  await expect(b).resolves.toBeInstanceOf(Blob)
})

it('drops a worker that broke (for example no WebAssembly SIMD) and starts a new one next time', async () => {
  const f = fakeWorkers()
  const engine = createChibiEngine({ createWorker: f.create })
  const a = engine.synthesize('おはよう。', 'mio', new AbortController().signal)
  f.workers[0].onerror?.(new Event('error'))
  await expect(a).rejects.toThrow('chibi_worker_failed')
  expect(f.workers[0].terminate).toHaveBeenCalled()
  const b = engine.synthesize('おはよう。', 'mio', new AbortController().signal)
  expect(f.create).toHaveBeenCalledTimes(2)
  const w = f.workers[1]
  w.reply(wavReply(w.posted[0].id))
  await expect(b).resolves.toBeInstanceOf(Blob)
})

it('throws AbortError for a stopped request and discards its late result', async () => {
  const f = fakeWorkers()
  const engine = createChibiEngine({ createWorker: f.create })
  const stop = new AbortController()
  const a = engine.synthesize('おはよう。', 'mio', stop.signal)
  stop.abort()
  await expect(a).rejects.toMatchObject({ name: 'AbortError' })
  const w = f.workers[0]
  w.reply(wavReply(w.posted[0].id))
  expect(engine.stats.syntheses).toEqual([])
  const already = new AbortController()
  already.abort()
  await expect(engine.synthesize('x', 'mio', already.signal)).rejects.toMatchObject({ name: 'AbortError' })
})

it('lets the voice player read with the device synthesis without calling the BFF', async () => {
  const fetcher = vi.fn() as unknown as typeof fetch
  const audio = {
    src: '',
    duration: 1,
    onplaying: null as null | (() => void),
    onended: null as null | (() => void),
    play: vi.fn(async () => {
      queueMicrotask(() => {
        audio.onplaying?.()
        audio.onended?.()
      })
    }),
    pause: vi.fn(),
    load: vi.fn(),
    removeAttribute: vi.fn(),
  }
  const texts: string[] = []
  const p = createVoicePlayer({
    fetcher,
    audio: audio as unknown as HTMLAudioElement,
    createUrl: () => 'blob:x',
    revokeUrl: () => {},
    retryDelay: async () => {},
    synthesize: (text) => {
      texts.push(text)
      return Promise.resolve(new Blob(['wav'], { type: 'audio/wav' }))
    },
  })
  const events = { onSentence: vi.fn(), onEnd: vi.fn(), onError: vi.fn() }
  p.speak(['おはよう。', 'いい天気ですね。'], events, 0)
  await vi.waitFor(() => expect(events.onEnd).toHaveBeenCalled())
  expect(fetcher).not.toHaveBeenCalled()
  expect(texts.join('')).toBe('おはよう。いい天気ですね。')
})

it('falls back to the BFF when the synthesis hook declines (コハク chosen)', async () => {
  const fetcher = vi.fn(async () => new Response('wav')) as unknown as typeof fetch
  const audio = {
    src: '',
    duration: 1,
    onplaying: null as null | (() => void),
    onended: null as null | (() => void),
    play: vi.fn(async () => {
      queueMicrotask(() => {
        audio.onplaying?.()
        audio.onended?.()
      })
    }),
    pause: vi.fn(),
    load: vi.fn(),
    removeAttribute: vi.fn(),
  }
  const p = createVoicePlayer({
    fetcher,
    audio: audio as unknown as HTMLAudioElement,
    createUrl: () => 'blob:x',
    revokeUrl: () => {},
    synthesize: () => null,
  })
  const events = { onSentence: vi.fn(), onEnd: vi.fn(), onError: vi.fn() }
  p.speak(['おはよう。'], events, 0)
  await vi.waitFor(() => expect(events.onEnd).toHaveBeenCalled())
  expect(fetcher).toHaveBeenCalledTimes(1)
})

it('throws away a worker whose load or synthesis outlives the 90s limit, so the next reading starts on a new worker', async () => {
  vi.useFakeTimers()
  try {
    const f = fakeWorkers()
    const engine = createChibiEngine({ createWorker: f.create })
    const audio = {
      src: '',
      duration: 1,
      onplaying: null as null | (() => void),
      onended: null as null | (() => void),
      play: vi.fn(async () => {
        queueMicrotask(() => {
          audio.onplaying?.()
          audio.onended?.()
        })
      }),
      pause: vi.fn(),
      load: vi.fn(),
      removeAttribute: vi.fn(),
    }
    const fetcher = vi.fn() as unknown as typeof fetch
    const p = createVoicePlayer({
      fetcher,
      audio: audio as unknown as HTMLAudioElement,
      createUrl: () => 'blob:x',
      revokeUrl: () => {},
      retryDelay: async () => {},
      synthesize: (text, signal) => engine.synthesize(text, 'mio', signal),
    })
    const first = { onSentence: vi.fn(), onEnd: vi.fn(), onError: vi.fn() }
    p.speak(['おはよう。'], first, 0)
    await vi.advanceTimersByTimeAsync(0)
    expect(f.create).toHaveBeenCalledTimes(1)
    // 読み込みが終わらないまま 90 秒を超える。
    await vi.advanceTimersByTimeAsync(90000)
    expect(first.onError).toHaveBeenCalled()
    expect(f.workers[0].terminate).toHaveBeenCalled()
    // 「続きから読む」: 終わらない Worker の後ろに並ばず、新しい Worker で読み込みから。
    const again = { onSentence: vi.fn(), onEnd: vi.fn(), onError: vi.fn() }
    p.speak(['おはよう。'], again, 0)
    await vi.advanceTimersByTimeAsync(0)
    expect(f.create).toHaveBeenCalledTimes(2)
    const w = f.workers[1]
    w.reply(wavReply(w.posted[0].id))
    await vi.advanceTimersByTimeAsync(10)
    expect(again.onEnd).toHaveBeenCalled()
    expect(fetcher).not.toHaveBeenCalled()
  } finally {
    vi.useRealTimers()
  }
})

it('keeps the worker when the reading is stopped by hand, and fails the other waiting parts when it times out', async () => {
  const f = fakeWorkers()
  const engine = createChibiEngine({ createWorker: f.create })
  const stop = new AbortController()
  const a = engine.synthesize('おはよう。', 'mio', stop.signal)
  stop.abort()
  await expect(a).rejects.toMatchObject({ name: 'AbortError' })
  expect(f.workers[0].terminate).not.toHaveBeenCalled()
  const timeout = new AbortController()
  const b = engine.synthesize('おはよう。', 'mio', timeout.signal)
  const c = engine.synthesize('こんばんは。', 'mio', new AbortController().signal)
  expect(f.create).toHaveBeenCalledTimes(1)
  timeout.abort(Error('timeout'))
  await expect(b).rejects.toThrow()
  await expect(c).rejects.toThrow('chibi_timeout')
  expect(f.workers[0].terminate).toHaveBeenCalled()
})

// BOXP-1414: 期待値は同じ仕様の「固有名詞の読み（BOXP-1414）」の表から取る。
it.each([
  ['Hermesから通知です。', [['Hermes', 'ヘルメス']]],
  ['hermes-agentの設定です。', [['Hermes', 'ヘルメス']]],
  ['golyat-4のメモリです。', [['golyat', 'ゴリアテ']]],
  ['LOLICEへ反映しました。', [['lolice', 'ロリス']]],
  ['Claudeの利用枠です。', [['Claude', 'クロード']]],
  ['一箱', [['一箱', 'ヒトハコ']]],
  [
    'Hermesと一箱さん',
    [
      ['Hermes', 'ヘルメス'],
      ['一箱', 'ヒトハコ'],
    ],
  ],
  // 数の一部・別の語は変えない
  ['十一箱あります。', []],
  ['21一箱', []],
  ['第一箱', []],
  ['一箱根', []],
  ['十一箱と一箱です。', []],
  // 読みが未確定の語と、今の読みで正しい語は登録しない
  ['IS01とBOXP-1414とkohako-homeです。', []],
  ['おはようございます。', []],
])('gives the fixed readings of names in %s', (text, words) => {
  const speak = vi.fn(() => ({ audio: new Float32Array(1) }))
  speakOrSilence({ sampleRate: 24000, speak }, text, 'kohako-akarui')
  expect(speak).toHaveBeenCalledWith(text, { voice: 'kohako-akarui', words })
})
