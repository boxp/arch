import { afterEach, expect, it, vi } from 'vitest'

const { load, fetchVoiceG } = vi.hoisted(() => ({ load: vi.fn(), fetchVoiceG: vi.fn() }))
vi.mock('chibi-runtime/tts', () => ({ load }))
vi.mock('./voice-g', () => ({ fetchVoiceG }))
afterEach(() => {
  vi.unstubAllGlobals()
  vi.resetModules()
  vi.clearAllMocks()
})

it('loads G bytes into the worker synthesizer, retries failures and switches back to mio', async () => {
  const bytes = new Uint8Array([1, 2, 3])
  const speak = vi.fn(() => ({ audio: new Float32Array([0.5]) }))
  load.mockResolvedValue({ speak, sampleRate: 24000 })
  fetchVoiceG.mockRejectedValueOnce(new Error('unavailable')).mockResolvedValue(bytes)
  const postMessage = vi.fn()
  const scope = {
    location: { origin: 'https://home.example' },
    onmessage: null as null | ((e: unknown) => void),
    postMessage,
  }
  vi.stubGlobal('self', scope)
  await import('./chibi.worker')
  const send = (id: number, voice: string) => scope.onmessage?.({ data: { id, text: 'おはよう', voice } })
  send(1, 'kohako-akarui')
  await vi.waitFor(() => expect(postMessage).toHaveBeenCalledTimes(1))
  expect(postMessage.mock.calls[0][0]).toMatchObject({ id: 1, ok: false })
  send(2, 'kohako-akarui')
  await vi.waitFor(() => expect(postMessage).toHaveBeenCalledTimes(2))
  expect(load).toHaveBeenCalledWith(bytes, { base: 'https://home.example/kohako/chibi' })
  expect(speak).toHaveBeenCalledWith('おはよう', { voice: 'kohako-akarui', words: [] })
  expect(postMessage.mock.calls[1][0]).toMatchObject({ id: 2, ok: true })
  send(3, 'mio')
  await vi.waitFor(() => expect(postMessage).toHaveBeenCalledTimes(3))
  expect(load).toHaveBeenLastCalledWith('chibi-tts', { base: 'https://home.example/kohako/chibi' })
  expect(speak).toHaveBeenLastCalledWith('おはよう', { voice: 'mio', words: [] })
})
