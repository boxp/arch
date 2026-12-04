// BOXP-1029: 期待値は vault の Projects/kohako-home/tts-trial-voice-spec.md「撤去後の決まり（BFF）」から取る。
import { expect, it } from 'vitest'
import { createServer } from 'node:http'
import { createTts, KOHAKU } from './tts.js'
import { createApp } from './app.js'
import { readConfig } from './config.js'
import * as tts from './tts.js'

const json = (x: unknown) => new Response(JSON.stringify(x), { headers: { 'content-type': 'application/json' } })

it('no longer ships the trial voice engine client', () => {
  expect(Object.keys(tts).filter((k) => /drama/i.test(k))).toEqual([])
})

it('ignores a leftover KOHAKO_TTS_DRAMA3_URL', () => {
  const config = readConfig({
    KOHAKO_TTS_URL: 'http://tts:10101',
    KOHAKO_TTS_DRAMA3_URL: 'http://drama3:8080',
  } as NodeJS.ProcessEnv) as unknown as Record<string, unknown>
  expect(config).not.toHaveProperty('ttsDrama3Url')
  expect(JSON.stringify(config)).not.toContain('drama3')
  // 以前は TTS の URL なしで試用声の URL だけあると起動失敗だった。今は読まないので起動できる。
  expect(() => readConfig({ KOHAKO_TTS_DRAMA3_URL: 'http://drama3:8080' } as NodeJS.ProcessEnv)).not.toThrow()
})

it('answers every voice request with コハク, treating the former drama3 value as コハク', async () => {
  const kohakuCalls: string[] = []
  const t = createTts({
    url: 'http://tts',
    now: Date.now,
    fetcher: (async (input: string | URL | Request) => {
      const url = String(input)
      kohakuCalls.push(url)
      if (url.endsWith('/speakers'))
        return json([{ speaker_uuid: KOHAKU.speakerUuid, styles: [{ name: 'ノーマル', id: 7 }] }])
      return url.includes('audio_query') ? json({}) : new Response('RIFFdata')
    }) as typeof fetch,
  })
  const auth = async (h: Record<string, unknown>) =>
    h.authorization === 'owner'
      ? 'owner'
      : h.authorization === 'verifier'
        ? 'verifier'
        : h.authorization === 'g2'
          ? 'g2'
          : null
  const server = createServer(
    createApp({ authenticate: auth as Parameters<typeof createApp>[0]['authenticate'], tts: t }),
  )
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
  const base = `http://127.0.0.1:${(server.address() as { port: number }).port}/kohako/api/v1/tts`
  const post = (who: string, body: unknown) =>
    fetch(base, {
      method: 'POST',
      headers: { authorization: who, 'content-type': 'application/json' },
      body: JSON.stringify(body),
    })
  try {
    for (const body of [
      { text: 'おはよう' },
      { text: 'おはよう', voice: 'kohaku' },
      { text: 'おはよう', voice: 'drama3' },
    ]) {
      const r = await post('owner', body)
      expect(r.status).toBe(200)
      expect(r.headers.get('content-type')).toBe('audio/wav')
      expect(r.headers.get('x-kohako-tts-voice')).toBe('kohaku')
    }
    expect(kohakuCalls.every((u) => u.startsWith('http://tts/'))).toBe(true)
    expect(kohakuCalls.filter((u) => u.includes('/synthesis'))).toHaveLength(3)
    expect((await post('verifier', { text: 'おはよう', voice: 'drama3' })).status).toBe(200)
    expect((await post('owner', { text: 'おはよう', voice: 'other' })).status).toBe(400)
    expect((await post('owner', { text: 'おはよう', voice: 3 })).status).toBe(400)
    expect((await post('g2', { text: 'おはよう', voice: 'drama3' })).status).toBe(403)
    const s = await fetch(`${base}?voice=drama3`, { headers: { authorization: 'owner' } })
    const status = await s.json()
    expect(status).toMatchObject({ voice: KOHAKU.label })
    expect(JSON.stringify(status)).not.toContain('Fish Audio')
  } finally {
    server.closeAllConnections()
    await new Promise<void>((r) => server.close(() => r()))
  }
})
