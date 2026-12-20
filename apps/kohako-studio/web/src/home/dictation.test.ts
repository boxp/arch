import { readFileSync } from 'node:fs'
import { describe, expect, it, vi } from 'vitest'
import { appendDictation, captionsAllowed, createDictation, supportsDictation } from './dictation'

function setup(
  transcribe = vi.fn(
    async (_pcm: Uint8Array): Promise<{ status: number; data: Record<string, unknown> | null }> => ({
      status: 200,
      data: { text: '認識文' },
    }),
  ),
  options: { captions?: boolean } = {},
) {
  vi.useFakeTimers()
  const listeners = new Set<() => void>()
  const track = {
      stop: vi.fn(),
      addEventListener: vi.fn((_event: string, fn: () => void) => listeners.add(fn)),
      removeEventListener: vi.fn((_event: string, fn: () => void) => listeners.delete(fn)),
      end: () => {
        for (const fn of listeners) fn()
      },
    },
    stream = { getTracks: () => [track] } as unknown as MediaStream
  const processor = {
    connect: vi.fn(),
    disconnect: vi.fn(),
    onaudioprocess: null as ((e: { inputBuffer: { getChannelData: () => Float32Array } }) => void) | null,
  }
  const source = { connect: vi.fn(), disconnect: vi.fn() },
    context = {
      sampleRate: 16000,
      destination: {},
      createMediaStreamSource: () => source,
      createScriptProcessor: () => processor,
      close: vi.fn(async () => {}),
    } as unknown as AudioContext
  const errors: string[] = [],
    texts: string[] = [],
    states: string[] = [],
    auth = vi.fn(),
    captions: string[] = []
  const getUserMedia = vi.fn(async () => stream)
  const d = createDictation({
    getUserMedia,
    createContext: () => context,
    transcribe,
    captionsEnabled: () => options.captions === true,
    onCaption: (text) => captions.push(text),
    now: () => Date.now(),
    setTimeout: (fn, ms) => setTimeout(fn, ms) as unknown as number,
    clearTimeout: (id) => clearTimeout(id),
    onState: (s) => states.push(s),
    onError: (e) => errors.push(e),
    onAuth: auth,
    onText: (t) => texts.push(t),
  })
  const audio = (length: number, value: number) =>
    processor.onaudioprocess?.({ inputBuffer: { getChannelData: () => new Float32Array(length).fill(value) } })
  return {
    d,
    audio,
    track,
    context,
    processor,
    source,
    errors,
    texts,
    transcribe,
    states,
    auth,
    getUserMedia,
    captions,
  }
}
describe('dictation', () => {
  it('checks support and appends without exceeding the draft limit', () => {
    expect(supportsDictation({ secure: false, getUserMedia: () => {}, audioContext: () => {} })).toBe(false)
    expect(supportsDictation({ secure: true, getUserMedia: () => {}, audioContext: () => {} })).toBe(true)
    expect(appendDictation('草稿', '認識文', 5)).toEqual({ value: '草稿\n認識', truncated: true })
  })
  it('releases resources before uploading and appends the result', async () => {
    const x = setup()
    await x.d.start()
    expect(x.getUserMedia).toHaveBeenCalledWith({
      audio: { channelCount: 1, echoCancellation: true, noiseSuppression: true },
    })
    x.audio(8000, 0.1)
    await x.d.stop()
    expect(x.track.stop).toHaveBeenCalledOnce()
    expect(x.context.close).toHaveBeenCalledOnce()
    expect(x.processor.disconnect).toHaveBeenCalledOnce()
    expect(x.transcribe).toHaveBeenCalledOnce()
    expect(x.texts).toEqual(['認識文'])
    expect(x.d.state).toBe('idle')
  })
  it('rejects short and silent clips', async () => {
    const x = setup()
    await x.d.start()
    x.audio(7999, 0.1)
    await x.d.stop()
    expect(x.errors.pop()).toBe('0.5秒以上話してください。')
    await x.d.start()
    x.audio(8000, 0.001)
    await x.d.stop()
    expect(x.errors.pop()).toBe('声が聞き取れませんでした。もう一度お試しください。')
    expect(x.transcribe).not.toHaveBeenCalled()
  })
  it('discards a late transcription after cancellation', async () => {
    let resolve!: (result: { status: number; data: Record<string, unknown> | null }) => void
    const x = setup(
      vi.fn(
        () =>
          new Promise((r) => {
            resolve = r
          }),
      ),
    )
    await x.d.start()
    x.audio(8000, 0.1)
    const stopped = x.d.stop()
    while (!x.transcribe.mock.calls.length) await Promise.resolve()
    await x.d.cancel()
    resolve({ status: 200, data: { text: '古い結果' } })
    await stopped
    expect(x.texts).toEqual([])
    expect(x.d.state).toBe('idle')
  })
  it('stops automatically after 30 seconds', async () => {
    const x = setup()
    await x.d.start()
    x.audio(8000, 0.1)
    await vi.advanceTimersByTimeAsync(30000)
    expect(x.transcribe).toHaveBeenCalledOnce()
    expect(x.d.state).toBe('idle')
  })
  it('routes authorization and recognition errors', async () => {
    const x = setup(vi.fn(async () => ({ status: 401, data: null })))
    await x.d.start()
    x.audio(8000, 0.1)
    await x.d.stop()
    expect(x.auth).toHaveBeenCalledWith(401, null)
    expect(x.d.state).toBe('idle')
  })
  it('keeps a newer recording when a cancelled permission request rejects late', async () => {
    const x = setup()
    let reject!: (e: unknown) => void
    x.getUserMedia.mockImplementationOnce(
      () =>
        new Promise((_, r) => {
          reject = r
        }),
    )
    const first = x.d.start()
    await x.d.cancel()
    await x.d.start()
    expect(x.d.state).toBe('recording')
    reject(Object.assign(new Error('denied'), { name: 'NotAllowedError' }))
    await first
    expect(x.track.stop).not.toHaveBeenCalled()
    expect(x.context.close).not.toHaveBeenCalled()
    expect(x.errors).toEqual([])
    expect(x.d.state).toBe('recording')
    x.audio(8000, 0.1)
    await x.d.stop()
    expect(x.texts).toEqual(['認識文'])
    expect(x.d.state).toBe('idle')
  })
})

it('BOXP-1336 exposes a caption state transition for replay', async () => {
  const { captionStep } = await import('./dictation')
  expect(captionStep('recording', 'partial')).toEqual(['recording', 'show'])
  expect(captionStep('finalizing', 'partial')).toEqual(['finalizing', 'none'])
  expect(captionStep('finalizing', 'staleFinal')).toEqual(['finalizing', 'none'])
})

it('replays all Lean-generated event sequences', async () => {
  const { captionStep } = await import('./dictation')
  const events = {
    S: 'start',
    T: 'stop',
    X: 'cancel',
    P: 'partial',
    p: 'stalePartial',
    F: 'final',
    f: 'staleFinal',
  } as const
  const rows = readFileSync(new URL('../../contract/captions-model/cases.txt', import.meta.url), 'utf8')
    .trim()
    .split('\n')
  expect(rows).toHaveLength(2401)
  for (const row of rows) {
    const [path, effects, expected] = row.split(' ')
    let phase: Parameters<typeof captionStep>[0] = 'idle'
    const actual: string[] = []
    for (const code of path) {
      const [next, effect] = captionStep(phase, events[code as keyof typeof events])
      phase = next
      actual.push(effect)
    }
    expect(`${actual.join(',')}, ${phase}`).toBe(`${effects} ${expected}`)
  }
})

it('shows only partial captions, waits at most five seconds, and ignores late partials', async () => {
  let late!: (value: { status: number; data: Record<string, unknown> | null }) => void
  const send = vi.fn(
    (_pcm: Uint8Array) =>
      new Promise<{ status: number; data: Record<string, unknown> | null }>((resolve) => {
        late = resolve
      }),
  )
  send.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        late = resolve
      }),
  )
  send.mockImplementationOnce(async () => ({ status: 200, data: { text: '確定' } }))
  const x = setup(send, { captions: true })
  await x.d.start()
  x.audio(16000, 0.1)
  await vi.advanceTimersByTimeAsync(1000)
  expect(send).toHaveBeenCalledTimes(1)
  const stop = x.d.stop()
  await vi.advanceTimersByTimeAsync(4999)
  expect(send).toHaveBeenCalledTimes(1)
  await vi.advanceTimersByTimeAsync(1)
  await stop
  expect(send).toHaveBeenCalledTimes(2)
  expect(x.texts).toEqual(['確定'])
  late({ status: 200, data: { text: '遅着' } })
  await Promise.resolve()
  expect(x.captions).not.toContain('遅着')
})

it('displays partials without modifying the draft and suppresses old results after cancellation', async () => {
  let resolve!: (value: { status: number; data: Record<string, unknown> | null }) => void
  const send = vi.fn(
    async (_pcm: Uint8Array): Promise<{ status: number; data: Record<string, unknown> | null }> => ({
      status: 200,
      data: { text: '途中' },
    }),
  )
  const x = setup(send, { captions: true })
  await x.d.start()
  x.audio(16000, 0.1)
  await vi.advanceTimersByTimeAsync(1000)
  expect(x.captions).toContain('途中')
  expect(x.texts).toEqual([])
  send.mockImplementationOnce(
    () =>
      new Promise((r) => {
        resolve = r
      }),
  )
  await vi.advanceTimersByTimeAsync(1000)
  await x.d.cancel()
  resolve({ status: 200, data: { text: '古い途中' } })
  await Promise.resolve()
  expect(x.captions.at(-1)).toBe('')
  expect(x.texts).toEqual([])
})

it('limits partial audio to the latest twelve seconds and waits a second after response', async () => {
  let resolve!: (value: { status: number; data: Record<string, unknown> | null }) => void
  const send = vi.fn(
    (_pcm: Uint8Array) =>
      new Promise<{ status: number; data: Record<string, unknown> | null }>((r) => {
        resolve = r
      }),
  )
  const x = setup(send, { captions: true })
  await x.d.start()
  x.audio(16000 * 13, 0.1)
  await vi.advanceTimersByTimeAsync(1000)
  expect(send).toHaveBeenCalledTimes(1)
  expect(send.mock.calls[0][0].length).toBe(12 * 32000)
  await vi.advanceTimersByTimeAsync(2000)
  expect(send).toHaveBeenCalledTimes(1)
  resolve({ status: 200, data: { text: '末尾' } })
  await vi.advanceTimersByTimeAsync(0)
  expect(x.captions).toContain('…末尾')
  await vi.advanceTimersByTimeAsync(1000)
  expect(send).toHaveBeenCalledTimes(2)
  await x.d.cancel()
})

it('does not start partial recognition when captions are disabled', async () => {
  const x = setup()
  await x.d.start()
  x.audio(32000, 0.1)
  await vi.advanceTimersByTimeAsync(5000)
  expect(x.transcribe).not.toHaveBeenCalled()
  await x.d.stop()
  expect(x.transcribe).toHaveBeenCalledTimes(1)
})

it('discards an old final result after cancelling and starting another recording', async () => {
  let resolve!: (result: { status: number; data: Record<string, unknown> | null }) => void
  const send = vi.fn(
    () =>
      new Promise<{ status: number; data: Record<string, unknown> | null }>((r) => {
        resolve = r
      }),
  )
  const x = setup(send)
  await x.d.start()
  x.audio(16000, 0.1)
  const old = x.d.stop()
  while (!send.mock.calls.length) await Promise.resolve()
  await x.d.cancel()
  await x.d.start()
  resolve({ status: 200, data: { text: '古い確定' } })
  await old
  expect(x.texts).toEqual([])
  expect(x.d.state).toBe('recording')
  await x.d.cancel()
})

it('discards in-flight work if the microphone disconnects', async () => {
  const x = setup(undefined, { captions: true })
  await x.d.start()
  x.audio(16000, 0.1)
  x.track.end()
  await Promise.resolve()
  expect(x.d.state).toBe('idle')
  expect(x.track.stop).toHaveBeenCalledOnce()
  expect(x.texts).toEqual([])
  expect(x.captions.at(-1)).toBe('')
})

it('defaults captions on only when Haas is available and accepts only the value 1', () => {
  for (const search of ['', '?other=1', '?captions=1']) {
    expect(captionsAllowed(search, true), search).toBe(true)
    expect(captionsAllowed(search, false), search).toBe(false)
  }
  for (const search of ['?captions=0', '?captions=', '?captions=other']) {
    expect(captionsAllowed(search, true), search).toBe(false)
    expect(captionsAllowed(search, false), search).toBe(false)
  }
})

it('starts a caption as soon as buffered audio reaches one second between clock ticks', async () => {
  const x = setup(undefined, { captions: true })
  await x.d.start()
  x.audio(15360, 0.1)
  await vi.advanceTimersByTimeAsync(1000)
  expect(x.transcribe).not.toHaveBeenCalled()
  x.audio(1024, 0.1)
  await vi.advanceTimersByTimeAsync(50)
  expect(x.transcribe).toHaveBeenCalledOnce()
  expect(x.captions).toEqual(['認識文'])
  expect(x.texts).toEqual([])
  await x.d.cancel()
})
