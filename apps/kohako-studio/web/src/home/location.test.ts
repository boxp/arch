import { describe as group, expect, it, vi } from 'vitest'
import {
  acquire,
  chipOf,
  COARSE_TIMEOUT_MS,
  describeShare as describe,
  failureOf,
  FRESH_MS,
  fixOf,
  isVisitText,
  missOf,
  SHARE_NOTICE,
  shareDecision,
  type ShareView,
  TIMEOUT_MS,
} from './location'

// 架空の位置（本人の実位置ではない）。
const NOW = Date.UTC(2026, 10, 21, 3, 0, 0)
const coords = { latitude: 35.6812345, longitude: 139.7671234, accuracy: 24.6 }

group('location helpers', () => {
  it('maps geolocation error codes', () => {
    expect(missOf(1)).toBe('denied')
    expect(missOf(2)).toBe('unavailable')
    expect(missOf(3)).toBe('timeout')
    expect(missOf(undefined)).toBe('unavailable')
  })
  // BOXP-1198 決まり A3（本人判断 J2）: 丸めない。精度は整数 m。
  it('keeps the fix unrounded and rejects invalid coordinates', () => {
    expect(fixOf(coords, NOW)).toEqual({ lat: 35.6812345, lon: 139.7671234, accuracy: 25, capturedAt: NOW })
    expect(fixOf({ ...coords, latitude: 95 }, NOW)).toBeNull()
    expect(fixOf({ ...coords, accuracy: Number.NaN }, NOW)).toBeNull()
  })
})

// BOXP-1198（vault Projects/kohako-home/location-spec 決まり A・C・G、例 9・16・17・18）
group('shared last known position', () => {
  const view = (over: Partial<ShareView> = {}): ShareView => ({
    state: 'on',
    capturedAt: NOW - 3 * 60_000,
    accuracy: 25,
    failure: null,
    ...over,
  })
  it('decides what this device does when the page opens', () => {
    // 参加中（合い札あり）: ON なら測る、ON でなければ参加をやめる（例 9）
    expect(shareDecision({ token: 't', legacy: false }, view())).toBe('measure')
    expect(shareDecision({ token: 't', legacy: true }, view({ state: 'off' }))).toBe('forget')
    expect(shareDecision({ token: 't', legacy: false }, view({ state: 'unset' }))).toBe('forget')
    // 旧設定 ON の端末は移行を求める（OFF の家では求めない）（例 16・18）
    expect(shareDecision({ token: null, legacy: true }, view({ state: 'unset' }))).toBe('migrate')
    expect(shareDecision({ token: null, legacy: true }, view({ state: 'on' }))).toBe('migrate')
    expect(shareDecision({ token: null, legacy: true }, view({ state: 'off' }))).toBe('forget')
    // 旧設定 OFF・未設定の端末は何もしない（例 17）
    for (const state of ['unset', 'on', 'off'] as const)
      expect(shareDecision({ token: null, legacy: false }, view({ state }))).toBe('idle')
  })
  it('maps a measuring failure to the reason the BFF keeps', () => {
    expect(failureOf('denied')).toBe('denied')
    expect(failureOf('timeout')).toBe('timeout')
    expect(failureOf('unavailable')).toBe('unavailable')
    expect(failureOf('unsupported')).toBe('unsupported')
  })
  it('describes the state without coordinates, and tells a stale position apart', () => {
    expect(describe(false, view(), NOW)).toContain('共有していません')
    const fresh = describe(true, view(), NOW)
    expect(fresh).toContain('11:57取得（3分前）')
    expect(fresh).toContain('精度約25m')
    expect(fresh).not.toMatch(/35\.6|139\.7/)
    expect(describe(true, view({ accuracy: 2500 }), NOW)).toContain('約2.5km（おおまか）')
    const stale = describe(true, view({ capturedAt: NOW - 3 * 3600_000 }), NOW)
    expect(stale).toContain('最後に分かっている位置')
    expect(stale).toContain('3時間前')
    expect(describe(true, view({ capturedAt: null, accuracy: null }), NOW)).toContain('家の画面を開いている間')
    expect(describe(true, view({ failure: { reason: 'denied', at: NOW - 60_000 } }), NOW)).toContain(
      '許可されていません',
    )
    // 位置より古い失敗は出さない
    expect(describe(true, view({ failure: { reason: 'denied', at: NOW - 10 * 60_000 } }), NOW)).not.toContain('許可')
  })
  it('keeps the composer chip short and flags stale or failed states', () => {
    expect(chipOf(view(), NOW)).toEqual({ label: '11:57', warn: false })
    expect(chipOf(view({ capturedAt: NOW - FRESH_MS - 1 }), NOW)).toEqual({ label: '11:49', warn: true })
    expect(chipOf(view({ failure: { reason: 'timeout', at: NOW - 1000 } }), NOW)).toEqual({
      label: '11:57',
      warn: true,
    })
    expect(chipOf(view({ capturedAt: null, accuracy: null, failure: { reason: 'denied', at: NOW } }), NOW)).toEqual({
      label: '未許可',
      warn: true,
    })
    expect(chipOf(view({ capturedAt: null, accuracy: null }), NOW)).toEqual({ label: 'ON', warn: false })
  })
  it('has a one-time notice for the automatic migration (K2)', () => {
    expect(SHARE_NOTICE).toContain('新しくなりました')
    expect(SHARE_NOTICE).toContain('Even AI')
    expect(SHARE_NOTICE).toContain('OFF')
  })
})

group('acquire', () => {
  it('reports unsupported without geolocation', async () => {
    expect(await acquire(undefined, () => NOW)).toEqual({ fix: null, miss: 'unsupported' })
  })
  it('requests a single position and returns the fix', async () => {
    const getCurrentPosition = vi.fn((ok: PositionCallback) =>
      ok({ coords, timestamp: NOW } as unknown as GeolocationPosition),
    )
    expect(await acquire({ getCurrentPosition }, () => NOW)).toEqual({
      fix: { lat: 35.6812345, lon: 139.7671234, accuracy: 25, capturedAt: NOW },
      miss: 'unavailable',
    })
    expect(getCurrentPosition).toHaveBeenCalledTimes(1)
  })
  it('returns the denial reason', async () => {
    const getCurrentPosition = vi.fn((_ok: PositionCallback, ng?: PositionErrorCallback | null) =>
      ng?.({ code: 1 } as GeolocationPositionError),
    )
    expect(await acquire({ getCurrentPosition }, () => NOW)).toEqual({ fix: null, miss: 'denied' })
  })
  it('gives up when the browser never answers', async () => {
    vi.useFakeTimers()
    try {
      const pending = acquire({ getCurrentPosition: () => undefined }, () => NOW)
      await vi.advanceTimersByTimeAsync(TIMEOUT_MS + 2000 + COARSE_TIMEOUT_MS + 2000)
      expect(await pending).toEqual({ fix: null, miss: 'timeout' })
    } finally {
      vi.useRealTimers()
    }
  })
})

group('TD-01 transient failures', () => {
  it('retries once with coarse accuracy after a precise timeout', async () => {
    const calls: PositionOptions[] = []
    const getCurrentPosition = vi.fn((ok: PositionCallback, ng?: PositionErrorCallback | null, o?: PositionOptions) => {
      calls.push(o ?? {})
      if (o?.enableHighAccuracy) ng?.({ code: 3 } as GeolocationPositionError)
      else ok({ coords: { ...coords, accuracy: 800 }, timestamp: NOW - 60_000 } as unknown as GeolocationPosition)
    })
    expect(await acquire({ getCurrentPosition }, () => NOW)).toEqual({
      fix: { lat: 35.6812345, lon: 139.7671234, accuracy: 800, capturedAt: NOW - 60_000 },
      miss: 'unavailable',
    })
    expect(calls.map((o) => o.enableHighAccuracy)).toEqual([true, false])
    expect(calls[1].maximumAge).toBe(FRESH_MS)
  })
  it('does not retry a denial and keeps the precise reason when both fail', async () => {
    const denied = vi.fn((_ok: PositionCallback, ng?: PositionErrorCallback | null) =>
      ng?.({ code: 1 } as GeolocationPositionError),
    )
    expect(await acquire({ getCurrentPosition: denied }, () => NOW)).toEqual({ fix: null, miss: 'denied' })
    expect(denied).toHaveBeenCalledTimes(1)
    const fails = vi.fn((_ok: PositionCallback, ng?: PositionErrorCallback | null, o?: PositionOptions) =>
      ng?.({ code: o?.enableHighAccuracy ? 3 : 2 } as GeolocationPositionError),
    )
    expect(await acquire({ getCurrentPosition: fails }, () => NOW)).toEqual({ fix: null, miss: 'timeout' })
    expect(fails).toHaveBeenCalledTimes(2)
  })
})

group('isVisitText', () => {
  it('matches typed or resent visit requests so no location is attached', () => {
    for (const t of [
      '見てきて',
      ' 見てきて。',
      '見てきて!',
      '現場を見てきて',
      '自宅クラスタを見てきて',
      'プラグインして',
    ])
      expect(isVisitText(t)).toBe(true)
    for (const t of ['近くのカフェは？', '駅を見てきて', '']) expect(isVisitText(t)).toBe(false)
  })
})
