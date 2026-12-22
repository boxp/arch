// BOXP-1364 TD-12: 期待値は vault Projects/kohako-home/video-avatar-spec.md「第10版」の表と遷移図から取る。
import { expect, it } from 'vitest'
import {
  type AvatarEvent,
  type AvatarState,
  acceptClip,
  forcedRig,
  initialAvatar,
  motionFor,
  nextAvatar,
  nextIdle,
  parseAvatar,
  videoVisible,
  visemeMouth,
} from './videoavatar'

it('既定・壊れた値・知らない値は今の姿', () => {
  for (const raw of [null, '', '{', 'rig', 'VIDEO', '1']) expect(parseAvatar(raw)).toBe('rig')
  expect(parseAvatar('video')).toBe('video')
  expect(forcedRig('?avatar=rig')).toBe(true)
  expect(forcedRig('?avatar=video')).toBe(false)
  expect(forcedRig('')).toBe(false)
})

it('選ぶ → 描けた → 戻す', () => {
  let s = initialAvatar
  expect(s.phase).toBe('rig')
  s = nextAvatar(s, { type: 'choose', avatar: 'video' })
  expect(s.phase).toBe('loading')
  const seq = s.seq
  s = nextAvatar(s, { type: 'painted', seq })
  expect(s.phase).toBe('video')
  s = nextAvatar(s, { type: 'choose', avatar: 'rig' })
  expect(s.phase).toBe('rig')
  expect(nextAvatar(s, { type: 'painted', seq }).phase).toBe('rig')
})

it('失敗したら今の姿。選び直すとやり直し、前回の遅い通知では変わらない', () => {
  let s = nextAvatar(initialAvatar, { type: 'choose', avatar: 'video' })
  const old = s.seq
  s = nextAvatar(s, { type: 'failed', seq: old, reason: 'load' })
  expect(s).toMatchObject({ phase: 'failed', reason: 'load' })
  expect(nextAvatar(s, { type: 'painted', seq: old }).phase).toBe('failed')
  s = nextAvatar(s, { type: 'choose', avatar: 'video' })
  expect(s.phase).toBe('loading')
  expect(nextAvatar(s, { type: 'failed', seq: old, reason: 'stall' }).phase).toBe('loading')
  expect(nextAvatar(s, { type: 'painted', seq: old }).phase).toBe('loading')
})

it('どの順の出来事でも、選んでいない・描けていない・失敗した動画は出ない（長さ 6 までの全列）', () => {
  type Step = 'video' | 'rig' | 'painted' | 'failed' | 'oldPainted' | 'oldFailed'
  const steps: Step[] = ['video', 'rig', 'painted', 'failed', 'oldPainted', 'oldFailed']
  let checked = 0
  // 仕様側の追跡: 最後の選択と、その選択の後に今の番号で届いた描画・失敗だけを見る。
  const walk = (s: AvatarState, want: { video: boolean; painted: boolean; failed: boolean }, depth: number) => {
    const shown = want.video && want.painted && !want.failed
    expect(s.phase === 'video').toBe(shown)
    expect(videoVisible(s, { forced: false, reduced: false, arrival: 'home' })).toBe(shown)
    checked++
    if (!depth) return
    for (const step of steps) {
      const w = { ...want }
      let e: AvatarEvent
      if (step === 'video') {
        e = { type: 'choose', avatar: 'video' }
        if (!w.video || w.failed) Object.assign(w, { video: true, painted: false, failed: false })
      } else if (step === 'rig') {
        e = { type: 'choose', avatar: 'rig' }
        Object.assign(w, { video: false, painted: false, failed: false })
      } else {
        const old = step.startsWith('old'),
          seq = old ? s.seq - 1 : s.seq
        if (step.toLowerCase().endsWith('painted')) {
          e = { type: 'painted', seq }
          if (!old && w.video && !w.failed) w.painted = true
        } else {
          e = { type: 'failed', seq, reason: 'stall' }
          if (!old && w.video) w.failed = true
        }
      }
      walk(nextAvatar(s, e), w, depth - 1)
    }
  }
  walk(initialAvatar, { video: false, painted: false, failed: false }, 6)
  expect(checked).toBe((6 ** 7 - 1) / 5)
})

it('強制・動きを減らす・転送の演出中は今の姿', () => {
  const s: AvatarState = { phase: 'video', seq: 1 }
  expect(videoVisible(s, { forced: true, reduced: false, arrival: 'home' })).toBe(false)
  expect(videoVisible(s, { forced: false, reduced: true, arrival: 'home' })).toBe(false)
  for (const arrival of ['arriving', 'away', 'landing'])
    expect(videoVisible(s, { forced: false, reduced: false, arrival })).toBe(false)
})

it('家の状態と文の内容 → 動き', () => {
  for (const s of ['idle', 'done', 'listening', 'approval', 'failed', 'offline', 'stopped'] as const)
    expect(motionFor(s, '')).toBe('idle')
  expect(motionFor('thinking', '')).toBe('think')
  expect(motionFor('speaking', '明日は晴れです。')).toBe('talk')
  expect(motionFor('speaking', 'テストが成功しました。')).toBe('joy')
  expect(motionFor('speaking', '照れてしまいます。')).toBe('shy')
  expect(motionFor('speaking', 'ありがとうございます。')).toBe('bow')
  expect(motionFor('speaking', '申し訳ありません。')).toBe('bow')
  expect(motionFor('thinking', '申し訳ありません。')).toBe('think')
})

it('追加の待機は基本と交互で、同じものが続かず、届いていない時は基本', () => {
  const all = ['breathe', 'tilt', 'chest', 'down'] as const
  expect(nextIdle('breathe', all, 'breathe', () => 0)).toBe('idle')
  expect(nextIdle('idle', [], null, () => 0)).toBe('idle')
  for (const last of all)
    for (const r of [0, 0.3, 0.6, 0.999]) {
      const m = nextIdle('idle', all, last, () => r)
      expect(all).toContain(m)
      expect(m).not.toBe(last)
    }
  expect(nextIdle('idle', ['tilt'], 'tilt', () => 0)).toBe('idle')
})

it('素材は決めた送り元の窓そのものからだけ受け取る', () => {
  const parent = {},
    data = {
      type: 'kohako-avatar-clip',
      name: 'idle',
      blob: new Blob(['x']),
      track: { track: [], end: [], next: [], far: [] },
    }
  const ok = { origin: 'https://pi-web.b0xp.io', source: parent, data }
  expect(acceptClip(ok, parent)?.name).toBe('idle')
  expect(acceptClip({ ...ok, origin: 'https://pi-web.b0xp.io.example.com' }, parent)).toBeNull()
  expect(acceptClip({ ...ok, origin: 'http://pi-web.b0xp.io' }, parent)).toBeNull()
  expect(acceptClip({ ...ok, source: {} }, parent)).toBeNull()
  expect(acceptClip({ ...ok, data: { ...data, name: '__proto__' } }, parent)).toBeNull()
  expect(acceptClip({ ...ok, data: { ...data, blob: 'x' } }, parent)).toBeNull()
  expect(acceptClip({ ...ok, data: null }, parent)).toBeNull()
})

it('波形が無い時の口は母音の値から作り、閉口は 0', () => {
  expect(visemeMouth({ open: 0, width: 1 })).toEqual([0, 0])
  const [ao, aw] = visemeMouth({ open: 0.9, width: 1 }),
    [, iw] = visemeMouth({ open: 0.3, width: 1.12 }),
    [, uw] = visemeMouth({ open: 0.3, width: 0.8 })
  expect(ao).toBeGreaterThan(0.5)
  expect(aw).toBe(0)
  expect(iw).toBeGreaterThan(0)
  expect(uw).toBeLessThan(0)
  for (const w of [iw, uw]) expect(Math.abs(w)).toBeLessThanOrEqual(1)
})
