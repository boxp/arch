import { readFileSync } from 'node:fs'
import { expect, it, vi } from 'vitest'
import { chibiVoice } from './chibi'
import { parsePrefs } from './prefs'
import { fetchVoiceG, VOICE_G_SIZE, VOICE_G_SHA256 } from './voice-g'

it('preserves G and existing choices across saved settings', () => {
  expect(parsePrefs(null).voice).toBe('kohaku')
  expect(parsePrefs(JSON.stringify({ voice: 'chibi-g' })).voice).toBe('chibi-g')
  expect(parsePrefs(JSON.stringify({ voice: 'chibi-mio' })).voice).toBe('chibi-mio')
  expect(chibiVoice('chibi-g')).toBe('kohako-akarui')
  expect(readFileSync(new URL('../../home.html', import.meta.url), 'utf8')).toContain(
    '<option value="chibi-g">コハコ G</option>',
  )
})

it('fetches G only from the private same-origin endpoint without redirects or caching, verifying size and SHA', async () => {
  const bytes = new Uint8Array(VOICE_G_SIZE)
  const fetcher = vi.fn(async () => new Response(bytes))
  const digest = vi.fn(async () => Uint8Array.from(VOICE_G_SHA256.match(/../g) ?? [], (s) => parseInt(s, 16)).buffer)
  expect((await fetchVoiceG(fetcher as typeof fetch, digest)).byteLength).toBe(3101664)
  expect(fetcher).toHaveBeenCalledWith('/kohako/api/v1/voice-g', {
    method: 'GET',
    credentials: 'same-origin',
    cache: 'no-store',
    redirect: 'error',
  })
  expect(digest).toHaveBeenCalledOnce()
})

it('rejects unavailable, wrong size and wrong digest without fallback', async () => {
  const digest = vi.fn(async () => new Uint8Array(32).buffer)
  await expect(fetchVoiceG(async () => new Response('', { status: 401 }), digest)).rejects.toThrow()
  await expect(fetchVoiceG(async () => new Response('wrong'), digest)).rejects.toThrow()
  expect(digest).not.toHaveBeenCalled()
  await expect(fetchVoiceG(async () => new Response(new Uint8Array(VOICE_G_SIZE)), digest)).rejects.toThrow()
})
