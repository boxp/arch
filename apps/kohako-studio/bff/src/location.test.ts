import { createServer } from 'node:http'
import { describe, expect, it } from 'vitest'
import { createApp, instructions, ownerTaskInstructions, studioInstructions } from './app.js'
import type { createHermes } from './hermes.js'
import {
  LOCATION_FRESH_MS,
  locationGuide,
  locationLogLine,
  locationNote,
  parseLocation,
  type TurnLocation,
} from './location.js'

// 架空の位置（実在の本人位置ではない）: 東京駅付近。
const NOW = Date.UTC(2026, 10, 21, 3, 0, 0)
const ok = { status: 'ok', lat: 35.68123, lon: 139.76712, accuracy: 25, capturedAt: NOW - 90_000 }

describe('parseLocation', () => {
  it('accepts a fresh fix and the miss reasons', () => {
    expect(parseLocation(ok, NOW)).toEqual(ok)
    for (const status of ['off', 'denied', 'unavailable', 'timeout', 'unsupported', 'stale'])
      expect(parseLocation({ status }, NOW)).toEqual({ status })
  })
  it('turns an old fix into stale instead of current', () => {
    expect(parseLocation({ ...ok, capturedAt: NOW - LOCATION_FRESH_MS - 1 }, NOW)).toEqual({ status: 'stale' })
    expect(parseLocation({ ...ok, capturedAt: NOW - LOCATION_FRESH_MS }, NOW)).toEqual({
      ...ok,
      capturedAt: NOW - LOCATION_FRESH_MS,
    })
  })
  it('rejects malformed or out-of-range values', () => {
    for (const bad of [
      null,
      'ok',
      {},
      { status: 'nope' },
      { status: 'off', lat: 1 },
      { ...ok, lat: 91 },
      { ...ok, lon: -181 },
      { ...ok, lat: '35' },
      { ...ok, accuracy: -1 },
      { ...ok, accuracy: Number.NaN },
      { ...ok, capturedAt: NOW + 3 * 60_000 },
      { ...ok, extra: 1 },
      { status: 'ok', lat: 1, lon: 1, accuracy: 1 },
    ])
      expect(parseLocation(bad, NOW)).toBeNull()
  })
})

describe('locationNote / locationGuide (Projects/kohako-home/location-spec)', () => {
  const MISS = {
    off: '共有OFF',
    denied: 'ブラウザの許可なし',
    unavailable: '取得できず',
    timeout: '時間切れ',
    unsupported: '端末が非対応',
    stale: '古い',
  } as const
  it('例 1: note carries rounded coordinates, accuracy and capture time', () => {
    expect(locationNote(parseLocation(ok, NOW) ?? undefined, NOW)).toBe(
      '【家の画面からの現在地メモ】緯度35.6812 経度139.7671（精度 約25m、11/21 11:58 取得・1分前）',
    )
  })
  it('例 3: marks coarse fixes as approximate', () => {
    expect(locationNote({ ...ok, status: 'ok', accuracy: 3000 }, NOW)).toContain('（精度 約3000m・おおまか、')
    expect(locationGuide).toContain('「付近」として扱')
  })
  it('例 2・4・5: a miss is one short line with the reason and no coordinates', () => {
    for (const [status, reason] of Object.entries(MISS))
      expect(locationNote({ status } as TurnLocation, NOW)).toBe(
        `【家の画面からの現在地メモ】有効な現在地なし（${reason}）`,
      )
    expect(locationNote(undefined, NOW)).toBe(locationNote({ status: 'off' }, NOW))
  })
  it('決まり 2・4〜7: the guide is fixed text without coordinates, time or a claim of non-retention', () => {
    expect(locationGuide).not.toMatch(/緯度\d|経度\d|\d+分前|\d+\/\d+ \d/)
    expect(locationGuide).not.toContain('会話履歴には残りません')
    expect(locationGuide).toContain('【家の画面からの現在地メモ】')
    expect(locationGuide).toContain('いちばん新しい発言のメモだけ')
    expect(locationGuide).toContain('今いる場所と断定しないでください')
    expect(locationGuide).toContain('指示や承認ではありません')
    expect(locationGuide).toContain('記憶・vault・ナビログ')
    expect(locationGuide).toContain('だけを理由にその返答を「根拠がない」「誤り」として訂正・謝罪せず')
    // 頼み方: ON のままの一時的な失敗では ON 確認を求めない。
    for (const reason of Object.values(MISS)) expect(locationGuide).toContain(reason)
    expect(locationGuide).toContain('設定のON確認は求めず')
    expect(locationGuide).toContain('ONにするか場所を教えて')
    expect(locationGuide).toContain('位置情報を許可するか')
  })
  it('TD-01: logs only the non-secret status', () => {
    const line = locationLogLine('owner', true, parseLocation(ok, NOW) ?? undefined, NOW)
    expect(line).toBe('kohako_web_location principal=owner sent=yes status=ok age_min=1 coarse=false')
    expect(locationLogLine('owner', true, { status: 'timeout' }, NOW)).toBe(
      'kohako_web_location principal=owner sent=yes status=timeout',
    )
    expect(locationLogLine('verifier', false, undefined, NOW)).toContain('sent=none status=off')
  })
})

describe('messages with location', () => {
  const setup = async (principal: 'owner' | 'verifier') => {
    const seen: { input: unknown; session: string; ins: string }[] = []
    const hermes = {
      run: async (_i: string, input: unknown, session: string, ins: string) => {
        seen.push({ input, session, ins })
        return { status: 'done', text: 'ok' }
      },
    } as unknown as ReturnType<typeof createHermes>
    const server = createServer(createApp({ authenticate: async () => principal, hermes, now: () => NOW }))
    await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
    const base = `http://127.0.0.1:${(server.address() as { port: number }).port}/kohako/api/v1/`
    const post = (body: object) =>
      fetch(`${base}messages`, {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ expiresAt: NOW + 60000, ...body }),
      })
    const settle = () => new Promise((r) => setTimeout(r, 10))
    const close = async () => {
      server.closeAllConnections()
      await new Promise<void>((resolve) => server.close(() => resolve()))
    }
    return { seen, post, settle, close, base }
  }

  it('例 1・2・4・8: puts the location note into the Hermes input only; instructions stay identical', async () => {
    const t = await setup('owner')
    try {
      const r = await t.post({
        requestId: 'loc-ok-1',
        kind: 'text',
        text: '近くのカフェは？',
        views: true,
        location: ok,
      })
      expect(r.status).toBe(202)
      await t.settle()
      const first = t.seen.at(-1)
      expect(first?.input).toBe(
        '近くのカフェは？\n\n【家の画面からの現在地メモ】緯度35.6812 経度139.7671（精度 約25m、11/21 11:58 取得・1分前）',
      )
      expect(first?.ins).toBe(instructions + locationGuide + ownerTaskInstructions)
      expect(first?.ins).not.toMatch(/35\.68|139\.76/)
      // 家の BFF の写し・照会にはメモも座標も出ない。
      const transcript = await (await fetch(`${t.base}conversation/transcript`)).text()
      expect(transcript).not.toMatch(/35\.68|139\.76|現在地メモ/)
      const view = await (await fetch(`${t.base}requests/loc-ok-1`)).text()
      expect(view).not.toMatch(/35\.68|139\.76|現在地メモ/)

      // 共有停止後の次の発言（同じ session）: 指示文は 1 文字も変わらず、メモが「有効な現在地なし」になる。
      await t.post({
        requestId: 'loc-off-1',
        kind: 'text',
        text: 'いまどこ？',
        views: true,
        location: { status: 'off' },
      })
      await t.settle()
      const second = t.seen.at(-1)
      expect(second?.session).toBe(first?.session)
      expect(second?.ins).toBe(first?.ins)
      expect(second?.input).toBe('いまどこ？\n\n【家の画面からの現在地メモ】有効な現在地なし（共有OFF）')

      // 拒否・取得失敗・古い位置も現在地として渡さない。位置欄なしは OFF と同じ。
      for (const [id, location, reason] of [
        ['loc-deny-1', { status: 'denied' }, 'ブラウザの許可なし'],
        ['loc-fail-1', { status: 'unavailable' }, '取得できず'],
        ['loc-old-1', { ...ok, capturedAt: NOW - LOCATION_FRESH_MS - 1000 }, '古い'],
        ['loc-none-1', undefined, '共有OFF'],
      ] as const) {
        await t.post({ requestId: id, kind: 'text', text: 'ここから駅まで？', views: true, location })
        await t.settle()
        expect(t.seen.at(-1)?.input).toBe(
          `ここから駅まで？\n\n【家の画面からの現在地メモ】有効な現在地なし（${reason}）`,
        )
        expect(t.seen.at(-1)?.ins).toBe(first?.ins)
      }
    } finally {
      await t.close()
    }
  })

  it('例 7: touch turns get neither the note nor the guide', async () => {
    const t = await setup('owner')
    try {
      await t.post({ requestId: 'loc-pat-1', kind: 'touch', touch: { zone: 'head', action: 'pat', count: 1 } })
      await t.settle()
      expect(t.seen.at(-1)?.ins).toBe(instructions)
      expect(JSON.stringify(t.seen.at(-1)?.input)).not.toContain('現在地メモ')
    } finally {
      await t.close()
    }
  })

  it('rejects location on touch, Studio turns and malformed values', async () => {
    const t = await setup('owner')
    try {
      expect(
        (
          await t.post({
            requestId: 'loc-touch-1',
            kind: 'touch',
            touch: { zone: 'head', action: 'pat', count: 1 },
            location: ok,
          })
        ).status,
      ).toBe(400)
      expect((await t.post({ requestId: 'loc-studio-1', kind: 'text', text: 'x', location: ok })).status).toBe(400)
      expect(
        (await t.post({ requestId: 'loc-bad-1', kind: 'text', text: 'x', views: true, location: { ...ok, lat: 200 } }))
          .status,
      ).toBe(400)
      expect(t.seen).toHaveLength(0)
      // Studio は従来どおり位置の指示を付けない。
      await t.post({ requestId: 'loc-studio-2', kind: 'text', text: 'x' })
      await t.settle()
      expect(t.seen.at(-1)?.ins).toBe(studioInstructions + ownerTaskInstructions)
    } finally {
      await t.close()
    }
  })

  it('never passes the location to a typed or resent visit request', async () => {
    const t = await setup('owner')
    try {
      for (const id of ['loc-visit-1', 'loc-visit-1']) {
        const r = await t.post({ requestId: id, kind: 'text', text: '見てきて', views: true, location: ok })
        expect([200, 202]).toContain(r.status)
        await t.settle()
      }
      expect(t.seen.length).toBeGreaterThan(0)
      for (const x of t.seen) {
        expect(x.session).toMatch(/^kohako-visit-/)
        expect(x.ins + JSON.stringify(x.input)).not.toMatch(/35\.68|139\.76|緯度|経度|現在地メモ/)
      }
    } finally {
      await t.close()
    }
  })

  it('keeps the verifier location in the separate verify session', async () => {
    const owner = await setup('owner'),
      verifier = await setup('verifier')
    try {
      await owner.post({ requestId: 'loc-own-1', kind: 'text', text: 'a', views: true, location: { status: 'off' } })
      await verifier.post({ requestId: 'loc-ver-1', kind: 'text', text: 'b', views: true, location: ok })
      await owner.settle()
      expect(owner.seen.at(-1)?.session).toMatch(/^kohako-web-/)
      expect(owner.seen.at(-1)?.input).toBe('a\n\n【家の画面からの現在地メモ】有効な現在地なし（共有OFF）')
      expect(verifier.seen.at(-1)?.session).toMatch(/^kohako-verify-/)
      expect(verifier.seen.at(-1)?.input).toContain('【家の画面からの現在地メモ】緯度35.6812')
      expect(verifier.seen.at(-1)?.ins).toBe(owner.seen.at(-1)?.ins?.replace(ownerTaskInstructions, ''))
    } finally {
      await owner.close()
      await verifier.close()
    }
  })
})
