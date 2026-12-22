// BOXP-1029: 期待値は vault の Projects/kohako-home/tts-trial-voice-spec.md「撤去後の決まり（家の画面）」から取る。
import { readFileSync } from 'node:fs'
import { expect, it, vi } from 'vitest'
import { createVoicePlayer, replyTextWaitMs, speechHoldsQueue, VOICE_REQUEST_TIMEOUT_MS } from './voice'
import { defaults, parsePrefs } from './prefs'

it('keeps コハク as the default and sends a former drama3 choice back to コハク', () => {
  expect(defaults.voice).toBe('kohaku')
  expect(parsePrefs(null).voice).toBe('kohaku')
  expect(parsePrefs('{"voice":"kohaku"}').voice).toBe('kohaku')
  expect(parsePrefs('{"voice":"browser"}').voice).toBe('browser')
  expect(parsePrefs('{"voice":"drama3"}').voice).toBe('kohaku')
  expect(parsePrefs('{"voice":"other"}').voice).toBe('kohaku')
})

it('offers コハク, the device voice and G and both standard chibi-tts voices in the settings, without the Drama-3 note', () => {
  const html = readFileSync(new URL('../../home.html', import.meta.url), 'utf8')
  const select = /<select id="pref-voice">([\s\S]*?)<\/select>/.exec(html)?.[1] ?? ''
  expect([...select.matchAll(/<option value="([^"]+)"/g)].map((m) => m[1])).toEqual([
    'kohaku',
    'browser',
    'chibi-mio',
    'chibi-yamato',
    'chibi-g',
  ])
  expect(html).not.toMatch(/Drama-3|drama3|Fish Audio/)
})

function slowPlayer(respond: (init?: RequestInit) => Promise<Response>) {
  const bodies: unknown[] = []
  let inFlight = 0,
    maxInFlight = 0
  const fetcher = vi.fn(async (_url: unknown, init?: RequestInit) => {
    bodies.push(JSON.parse(String(init?.body)))
    inFlight++
    maxInFlight = Math.max(maxInFlight, inFlight)
    try {
      return await respond(init)
    } finally {
      inFlight--
    }
  }) as unknown as typeof fetch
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
    retryDelay: async () => {},
  })
  return { p, bodies, fetcher, max: () => maxInFlight }
}

it('sends only the text (no voice field) and merges short chunks for コハク', async () => {
  const events = { onSentence: vi.fn(), onEnd: vi.fn(), onError: vi.fn() }
  const k = slowPlayer(async () => new Response('wav'))
  const SHORT = ['あ。', `${'い'.repeat(10)}。`, `${'う'.repeat(10)}。`, `${'え'.repeat(10)}。`]
  k.p.speak(SHORT, events, 0)
  await vi.waitFor(() => expect(events.onEnd).toHaveBeenCalled())
  expect(k.bodies).toEqual([{ text: SHORT[0] }, { text: SHORT.slice(1).join('') }])
})

it('waits 8s for コハク audio before showing the reply text, and never for the device voice', () => {
  expect(replyTextWaitMs('kohaku')).toBe(8000)
  expect(replyTextWaitMs('drama3')).toBe(8000)
  expect(replyTextWaitMs('browser')).toBeNull()
})

it('gives up a synthesis request after 90s without retrying and reports the error', async () => {
  vi.useFakeTimers()
  try {
    expect(VOICE_REQUEST_TIMEOUT_MS).toBe(90000)
    const events = { onSentence: vi.fn(), onEnd: vi.fn(), onError: vi.fn() }
    const d = slowPlayer(
      (init) =>
        new Promise<Response>((_resolve, reject) => {
          init?.signal?.addEventListener('abort', () => reject(new DOMException('timeout', 'TimeoutError')))
        }),
    )
    d.p.speak(['おはよう。'], events, 0)
    await vi.advanceTimersByTimeAsync(89000)
    expect(events.onError).not.toHaveBeenCalled()
    await vi.advanceTimersByTimeAsync(2000)
    expect(events.onError).toHaveBeenCalledWith('timeout', 0)
    expect(d.fetcher).toHaveBeenCalledTimes(1)
    expect(events.onEnd).not.toHaveBeenCalled()
  } finally {
    vi.useRealTimers()
  }
})

it('still retries once when a request fails quickly (503)', async () => {
  const events = { onSentence: vi.fn(), onEnd: vi.fn(), onError: vi.fn() }
  const d = slowPlayer(async () => new Response('{}', { status: 503 }))
  d.p.speak(['おはよう。'], events, 0)
  await vi.waitFor(() => expect(events.onError).toHaveBeenCalled())
  expect(d.fetcher).toHaveBeenCalledTimes(2)
})

it('holds the next message after a コハク failure or a pause', () => {
  const r = { remaining: true }
  expect(speechHoldsQueue({ ...r, trouble: true, paused: false })).toBe(true)
  expect(speechHoldsQueue({ ...r, trouble: false, paused: true })).toBe(true)
  expect(speechHoldsQueue({ ...r, trouble: false, paused: false })).toBe(false)
  expect(speechHoldsQueue({ remaining: false, trouble: true, paused: true })).toBe(false)
})
