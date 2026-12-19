// @vitest-environment happy-dom
// BOXP-1326: 期待値は仕様（vault Projects/kohako-home-proactive-talk/spec.md 決まり 9・10・11・12）から取る。
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { initTalk } from './talk'

beforeEach(() => void vi.useFakeTimers())
afterEach(() => {
  vi.useRealTimers()
  hide(false)
})
const hide = (hidden: boolean) => Object.defineProperty(document, 'hidden', { configurable: true, value: hidden })

function setup(over: { onClaim?: () => void } = {}) {
  const s = {
    free: true,
    spoken: 'a',
    ready: { id: 'talk-1' } as { id: string } | null,
    calls: [] as string[],
    ok: true,
    down: false,
  }
  const shown: string[] = []
  const talk = initTalk({
    call: async (path, init) => {
      s.calls.push(path)
      if (path === 'talk') return { status: 200, data: { ready: s.ready } }
      if (path === 'talk/confirm') {
        if (s.down) throw Error('offline')
        return { status: 200, data: { ok: s.ok } }
      }
      if (path === 'talk/stop') return { status: 200, data: { status: 'ok' } }
      expect(JSON.parse(String(init?.body))).toEqual({ id: 'talk-1' })
      // BFF は 1 回だけ渡す。
      const text = s.ready ? '喉の調子はどうですか？' : null
      s.ready = null
      over.onClaim?.()
      return { status: 200, data: { talk: text ? { id: 'talk-1', text } : null } }
    },
    free: () => s.free,
    spoken: () => s.spoken,
    show: (text) => shown.push(text),
  })
  return { s, shown, talk }
}

it('空いている時に 1 回だけ受け取って出す', async () => {
  const { shown } = setup()
  await vi.advanceTimersByTimeAsync(10 * 60_000)
  expect(shown).toEqual(['喉の調子はどうですか？'])
})
it('割り込みになる間・画面が隠れている間は、BFF に聞きにも行かない', async () => {
  const { s, shown } = setup()
  s.free = false
  await vi.advanceTimersByTimeAsync(5 * 60_000)
  s.free = true
  hide(true)
  await vi.advanceTimersByTimeAsync(5 * 60_000)
  expect(s.calls).toEqual([])
  hide(false)
  await vi.advanceTimersByTimeAsync(60_000)
  expect(shown).toHaveLength(1)
})
it('受け取る間に本人が打ち始めたら待ち、空いてから出す', async () => {
  const x = setup({
    onClaim: () => {
      x.s.free = false
    },
  })
  await vi.advanceTimersByTimeAsync(60_000)
  expect(x.shown).toEqual([])
  x.s.free = true
  await vi.advanceTimersByTimeAsync(60_000)
  expect(x.shown).toHaveLength(1)
})
it('待った後は出す直前に BFF へ確かめ、だめなら（別の画面で止めた・静かな時間など）出さない', async () => {
  const x = setup({
    onClaim: () => {
      x.s.free = false
    },
  })
  await vi.advanceTimersByTimeAsync(60_000)
  x.s.ok = false
  x.s.free = true
  await vi.advanceTimersByTimeAsync(60_000)
  expect(x.s.calls).toContain('talk/confirm')
  x.s.ok = true
  await vi.advanceTimersByTimeAsync(5 * 60_000)
  expect(x.shown).toEqual([])
})
it('確かめられない間は出さず、つながってから出す', async () => {
  const x = setup({
    onClaim: () => {
      x.s.free = false
    },
  })
  await vi.advanceTimersByTimeAsync(60_000)
  x.s.down = true
  x.s.free = true
  await vi.advanceTimersByTimeAsync(2 * 60_000)
  expect(x.shown).toEqual([])
  x.s.down = false
  await vi.advanceTimersByTimeAsync(60_000)
  expect(x.shown).toHaveLength(1)
})
it('受け取った後に本人が先に話したら出さない', async () => {
  const x = setup({
    onClaim: () => {
      x.s.spoken = 'b'
    },
  })
  await vi.advanceTimersByTimeAsync(10 * 60_000)
  expect(x.shown).toEqual([])
})
it('止める', async () => {
  const { s, talk } = setup()
  expect(await talk.stop()).toBe(true)
  expect(s.calls).toContain('talk/stop')
})
