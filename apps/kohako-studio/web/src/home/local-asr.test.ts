// BOXP-1388: 期待値は vault の Projects/kohako-voice-captions/spec.md「端末内認識の選択」の表から取る。
import { readFileSync } from 'node:fs'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { pcm16 } from '../studio/model'
import { createDictation } from './dictation'
import { type AsrReply, type AsrRequest, createDownsampler, createLocalAsr, LOCAL_ASR_TIMEOUT_MS } from './local-asr'
import { createAsrWatch, defaults, parsePrefs } from './prefs'

const { load } = vi.hoisted(() => ({ load: vi.fn() }))
vi.mock('chibi-runtime-asr/asr', () => ({ load }))

beforeEach(() => void vi.useFakeTimers())
afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
  vi.resetModules()
  vi.clearAllMocks()
})

describe('settings', () => {
  it('keeps Haas unless the device chose local recognition', () => {
    expect(defaults.asr).toBe('haas')
    for (const raw of [null, '{}', '{"asr":"haas"}', '{"asr":"other"}', '{"asr":true}'])
      expect(parsePrefs(raw).asr, String(raw)).toBe('haas')
    expect(parsePrefs('{"asr":"local"}').asr).toBe('local')
  })
  it('offers Haas first and local recognition second', () => {
    const html = readFileSync(new URL('../../home.html', import.meta.url), 'utf8')
    const select = /<select id="pref-asr">([\s\S]*?)<\/select>/.exec(html)?.[1] ?? ''
    expect([...select.matchAll(/<option value="([^"]+)"/g)].map((m) => m[1])).toEqual(['haas', 'local'])
  })
})

describe('choice made in another tab', () => {
  const setup = (raw: string | null) => {
    const store = { raw }
    return { store, watch: createAsrWatch(() => store.raw) }
  }
  it('is adopted once when the saved choice changes', () => {
    const { store, watch } = setup('{"asr":"haas"}')
    expect(watch.changed()).toBeNull()
    store.raw = '{"asr":"local"}'
    expect(watch.changed()).toBe('local')
    expect(watch.changed()).toBeNull()
    store.raw = '{"asr":"haas"}'
    expect(watch.changed()).toBe('haas')
  })
  it('is adopted when nothing was saved before', () => {
    const { store, watch } = setup(null)
    store.raw = '{"asr":"local"}'
    expect(watch.changed()).toBe('local')
  })
  it('does not treat the value saved by this tab as a change', () => {
    const { store, watch } = setup('{"asr":"haas"}')
    store.raw = '{"asr":"local"}'
    watch.saved()
    expect(watch.changed()).toBeNull()
  })
  it('keeps the choice of this tab when saving failed or the saved value is missing or broken', () => {
    const { store, watch } = setup('{"asr":"haas"}')
    watch.saved() // 書き込みに失敗し、古い haas が残った
    expect(watch.changed()).toBeNull()
    for (const raw of [null, '', 'x', 'null', '[]', '{}', '{"asr":"other"}', '{"asr":true}']) {
      store.raw = raw
      expect(watch.changed(), String(raw)).toBeNull()
    }
  })
})

describe('downsampler', () => {
  it.each([48000, 44100, 16000, 96000])('gives the same samples as the whole recording at %i Hz', (rate) => {
    const all = Float32Array.from({ length: 20011 }, (_, i) => Math.sin(i / 7) * 1.1)
    const push = createDownsampler(rate),
      got: number[] = []
    for (let at = 0, n = 1; at < all.length; at += n, n = ((n * 7) % 4096) + 1) got.push(...push(all.slice(at, at + n)))
    const bytes = pcm16(all, rate)
    expect(got).toEqual([...new Int16Array(bytes.buffer)])
  })
})

/** 1 つの偽 Worker。届いた要求を記録し、返事はテストが送る。 */
function fakeWorkers() {
  const list: { sent: AsrRequest[]; terminate: ReturnType<typeof vi.fn>; reply(m: AsrReply): void; crash(): void }[] =
    []
  const createWorker = vi.fn(() => {
    const w = {
      sent: [] as AsrRequest[],
      terminate: vi.fn(),
      onmessage: null as null | ((e: unknown) => void),
      onerror: null as null | ((e: unknown) => void),
      postMessage: (m: AsrRequest) => void w.sent.push(m),
      reply: (m: AsrReply) => w.onmessage?.({ data: m }),
      crash: () => w.onerror?.({}),
    }
    list.push(w)
    return w as unknown as Worker
  })
  return { list, createWorker }
}
function setup(options: { captions?: boolean; local?: () => boolean } = {}) {
  const workers = fakeWorkers(),
    statuses: string[] = []
  const asr = createLocalAsr({
    createWorker: workers.createWorker,
    onStatus: (s) => statuses.push(s),
    setTimeout: (fn, ms) => setTimeout(fn, ms) as unknown as number,
    clearTimeout: (id) => clearTimeout(id),
  })
  const listeners = new Set<() => void>()
  const track = {
    stop: vi.fn(),
    addEventListener: (_: string, fn: () => void) => listeners.add(fn),
    removeEventListener: (_: string, fn: () => void) => listeners.delete(fn),
  }
  const processor = {
    connect: vi.fn(),
    disconnect: vi.fn(),
    onaudioprocess: null as ((e: unknown) => void) | null,
  }
  const context = {
    sampleRate: 16000,
    destination: {},
    createMediaStreamSource: () => ({ connect: vi.fn(), disconnect: vi.fn() }),
    createScriptProcessor: () => processor,
    close: vi.fn(async () => {}),
  } as unknown as AudioContext
  const errors: string[] = [],
    texts: string[] = [],
    captions: string[] = [],
    transcribe = vi.fn(async () => ({ status: 200, data: { text: 'サーバー' } as Record<string, unknown> }))
  const d = createDictation({
    getUserMedia: async () => ({ getTracks: () => [track] }) as unknown as MediaStream,
    createContext: () => context,
    transcribe,
    openLocal: (handlers) => ((options.local?.() ?? true) ? asr.open(handlers) : null),
    captionsEnabled: () => options.captions !== false,
    onCaption: (t) => captions.push(t),
    now: () => Date.now(),
    setTimeout: (fn, ms) => setTimeout(fn, ms) as unknown as number,
    clearTimeout: (id) => clearTimeout(id),
    onState: () => {},
    onError: (e) => errors.push(e),
    onAuth: vi.fn(),
    onText: (t) => texts.push(t),
  })
  const audio = (length: number, value = 0.1) =>
    processor.onaudioprocess?.({ inputBuffer: { getChannelData: () => new Float32Array(length).fill(value) } })
  const flush = () => vi.advanceTimersByTimeAsync(0)
  return {
    d,
    asr,
    workers,
    statuses,
    audio,
    errors,
    texts,
    captions,
    transcribe,
    flush,
    unplug: () => {
      for (const f of listeners) f()
    },
  }
}

describe('recording on the device', () => {
  it('shows captions, appends the final text once and never calls the server', async () => {
    const x = setup()
    await x.d.start()
    const w = x.workers.list[0]
    x.audio(16000)
    await vi.advanceTimersByTimeAsync(5000)
    w.reply({ type: 'ready', loadMs: 5 })
    w.reply({ type: 'caption', id: 1, text: '明日の' })
    expect(x.captions).toEqual(['明日の'])
    expect(x.texts).toEqual([])
    const stopped = x.d.stop()
    await x.flush()
    expect(x.captions.at(-1)).toBe('')
    w.reply({ type: 'caption', id: 1, text: '遅れた途中' })
    w.reply({ type: 'final', id: 1, text: ' 明日の朝です。 ', ms: 9 })
    await stopped
    expect(x.captions).not.toContain('遅れた途中')
    expect(x.texts).toEqual(['明日の朝です。'])
    expect(x.d.state).toBe('idle')
    expect(x.transcribe).not.toHaveBeenCalled()
    expect(w.sent.map((m) => m.type)).toEqual(['load', 'start', 'push', 'finish'])
    expect(x.asr.stats).toEqual({ loads: [{ ms: 5, ok: true }], finals: [{ ms: 9, seconds: 1 }] })
  })
  it('hides captions when they are turned off but still gives the final text', async () => {
    const x = setup({ captions: false })
    await x.d.start()
    x.audio(16000)
    x.workers.list[0].reply({ type: 'caption', id: 1, text: '途中' })
    expect(x.captions).not.toContain('途中')
    const stopped = x.d.stop()
    await x.flush()
    x.workers.list[0].reply({ type: 'final', id: 1, text: '確定', ms: 1 })
    await stopped
    expect(x.texts).toEqual(['確定'])
  })
  it.each(['loadFailed', 'crash'] as const)(
    'discards the recording on %s without falling back to the server',
    async (kind) => {
      const x = setup()
      await x.d.start()
      x.audio(16000)
      const w = x.workers.list[0]
      if (kind === 'crash') w.crash()
      else w.reply({ type: 'loadFailed', loadMs: 1 })
      await x.flush()
      expect(x.d.state).toBe('idle')
      expect(x.errors).toHaveLength(1)
      expect(x.errors[0]).toMatch(/この端末の中/)
      expect(x.statuses.at(-1)).toBe('failed')
      expect(w.terminate).toHaveBeenCalledOnce()
      // 次の録音は新しい Worker で準備からやり直す。
      await x.d.start()
      expect(x.workers.list).toHaveLength(2)
      expect(x.workers.list[1].sent[0]).toEqual({ type: 'load' })
      await x.d.cancel()
      expect(x.transcribe).not.toHaveBeenCalled()
      expect(x.texts).toEqual([])
    },
  )
  it('reports a failed or endless final recognition once and never sends the audio', async () => {
    const x = setup()
    await x.d.start()
    x.audio(16000)
    let stopped = x.d.stop()
    await x.flush()
    x.workers.list[0].reply({ type: 'failed', id: 1 })
    await stopped
    expect(x.errors).toHaveLength(1)
    await x.d.start()
    x.audio(16000)
    stopped = x.d.stop()
    await vi.advanceTimersByTimeAsync(LOCAL_ASR_TIMEOUT_MS)
    await stopped
    expect(x.errors).toHaveLength(2)
    expect(x.workers.list[0].terminate).toHaveBeenCalledOnce()
    expect(x.d.state).toBe('idle')
    expect(x.transcribe).not.toHaveBeenCalled()
  })
  it('discards short, silent, cancelled and unplugged recordings', async () => {
    const x = setup()
    const last = () => x.workers.list[0].sent.at(-1)?.type
    await x.d.start()
    x.audio(7999)
    await x.d.stop()
    expect(x.errors.pop()).toBe('0.5秒以上話してください。')
    expect(last()).toBe('cancel')
    await x.d.start()
    x.audio(8000, 0.001)
    await x.d.stop()
    expect(x.errors.pop()).toBe('声が聞き取れませんでした。もう一度お試しください。')
    expect(last()).toBe('cancel')
    await x.d.start()
    x.audio(16000)
    x.unplug()
    await x.flush()
    expect(last()).toBe('cancel')
    // 確定待ちの取消: 遅れて届いた確定は捨てる。
    await x.d.start()
    x.audio(16000)
    const stopped = x.d.stop()
    await x.flush()
    await x.d.cancel()
    x.workers.list[0].reply({ type: 'final', id: 4, text: '古い確定', ms: 1 })
    await stopped
    expect(last()).toBe('cancel')
    expect(x.texts).toEqual([])
    expect(x.errors).toEqual([])
    expect(x.transcribe).not.toHaveBeenCalled()
  })
  it('says so when nothing was recognized', async () => {
    const x = setup()
    await x.d.start()
    x.audio(16000)
    const stopped = x.d.stop()
    await x.flush()
    x.workers.list[0].reply({ type: 'final', id: 1, text: '', ms: 1 })
    await stopped
    expect(x.errors).toEqual(['音声を認識できませんでした。'])
  })
  it('finishes by itself at thirty seconds', async () => {
    const x = setup()
    await x.d.start()
    x.audio(16000)
    await vi.advanceTimersByTimeAsync(30000)
    expect(x.workers.list[0].sent.at(-1)?.type).toBe('finish')
    await x.d.cancel()
  })
  it('keeps the engine a recording started with and uses the new one from the next recording', async () => {
    let local = true
    const x = setup({ local: () => local })
    await x.d.start()
    local = false
    x.audio(16000)
    await vi.advanceTimersByTimeAsync(3000)
    const stopped = x.d.stop()
    await x.flush()
    x.workers.list[0].reply({ type: 'final', id: 1, text: '端末', ms: 1 })
    await stopped
    expect(x.transcribe).not.toHaveBeenCalled()
    x.asr.dispose()
    expect(x.workers.list[0].terminate).toHaveBeenCalledOnce()
    expect(x.statuses.at(-1)).toBe('idle')
    await x.d.start()
    x.audio(16000)
    await x.d.stop()
    expect(x.texts).toEqual(['端末', 'サーバー'])
    expect(x.workers.list).toHaveLength(1)
  })
})

describe('worker', () => {
  async function start() {
    const posted: AsrReply[] = []
    const scope = {
      location: { origin: 'https://home.example' },
      onmessage: null as null | ((e: { data: AsrRequest }) => void),
      postMessage: (m: AsrReply) => void posted.push(m),
    }
    vi.stubGlobal('self', scope)
    await import('./local-asr.worker')
    return { posted, send: (m: AsrRequest) => scope.onmessage?.({ data: m }) }
  }
  const listener = () => ({
    push: vi.fn((s: Int16Array) =>
      JSON.stringify(
        s.length > 2 ? { utterances: [{ text: '一つ目。' }], partial: '二' } : { utterances: [], partial: '一' },
      ),
    ),
    finish: vi.fn(() => JSON.stringify({ utterances: [{ text: '二つ目。' }], partial: '' })),
    free: vi.fn(),
  })
  it('reads audio that came before the model was ready, from the start', async () => {
    const l = listener()
    let ready!: (r: unknown) => void
    load.mockReturnValue(new Promise((r) => (ready = r)))
    const { posted, send } = await start()
    send({ type: 'load' })
    send({ type: 'start', id: 1 })
    send({ type: 'push', id: 1, samples: new Int16Array([1, 2]) })
    send({ type: 'push', id: 1, samples: new Int16Array([3]) })
    await vi.advanceTimersByTimeAsync(10)
    expect(posted).toEqual([])
    ready({ listen: () => l })
    await vi.advanceTimersByTimeAsync(10)
    expect(load).toHaveBeenCalledExactlyOnceWith('chibi-asr', { base: 'https://home.example/kohako/chibi' })
    expect(l.push).toHaveBeenCalledExactlyOnceWith(new Int16Array([1, 2, 3]))
    expect(posted.at(-1)).toEqual({ type: 'caption', id: 1, text: '一つ目。二' })
    send({ type: 'finish', id: 1 })
    await vi.advanceTimersByTimeAsync(10)
    expect(posted.at(-1)).toMatchObject({ type: 'final', id: 1, text: '一つ目。二つ目。' })
    expect(l.free).toHaveBeenCalledOnce()
  })
  it('drops a cancelled recording and reports load and recognition failures', async () => {
    const l = listener()
    load.mockRejectedValueOnce(new Error('sha')).mockResolvedValue({ listen: () => l })
    const { posted, send } = await start()
    send({ type: 'load' })
    await vi.advanceTimersByTimeAsync(10)
    expect(posted.at(-1)).toMatchObject({ type: 'loadFailed' })
    send({ type: 'load' })
    await vi.advanceTimersByTimeAsync(10)
    expect(posted.at(-1)).toMatchObject({ type: 'ready' })
    send({ type: 'start', id: 1 })
    send({ type: 'push', id: 1, samples: new Int16Array([1]) })
    send({ type: 'cancel', id: 1 })
    send({ type: 'finish', id: 1 })
    await vi.advanceTimersByTimeAsync(10)
    expect(l.push).not.toHaveBeenCalled()
    expect(posted).toHaveLength(2)
    l.push.mockImplementationOnce(() => {
      throw new Error('trap')
    })
    send({ type: 'start', id: 2 })
    send({ type: 'push', id: 2, samples: new Int16Array([1]) })
    await vi.advanceTimersByTimeAsync(10)
    expect(posted.at(-1)).toEqual({ type: 'failed', id: 2 })
  })
})
