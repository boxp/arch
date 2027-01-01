// @vitest-environment happy-dom
// BOXP-1568: 期待値は仕様（vault Projects/kohako-home-koekake/spec.md 決まり 11〜13、例 19・25）から取る。
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { initKoekake } from './koekake'

const MIN = 60_000
const hide = (hidden: boolean) => Object.defineProperty(document, 'hidden', { configurable: true, value: hidden })
beforeEach(() => void vi.useFakeTimers())
afterEach(() => {
  vi.useRealTimers()
  hide(false)
})

function setup(onClaim?: () => void, onConfirm?: () => void) {
  const s = {
    free: true,
    ready: { id: 'koe-1' } as { id: string } | null,
    ok: true,
    down: false,
    calls: [] as string[],
  }
  const shown: string[] = []
  const forgot: string[] = []
  const silent: boolean[] = []
  initKoekake({
    call: async (path, init) => {
      s.calls.push(path)
      if (path === 'koekake') return { status: 200, data: { ready: s.ready } }
      expect(JSON.parse(String(init?.body))).toEqual({ id: 'koe-1' })
      if (path === 'koekake/confirm') {
        if (s.down) throw Error('offline')
        onConfirm?.()
        return { status: 200, data: { ok: s.ok } }
      }
      // BFF は 1 回だけ渡す。
      const got = s.ready ? { id: 'koe-1', text: 'お約束の時間です。' } : null
      s.ready = null
      onClaim?.()
      return { status: 200, data: { koekake: got } }
    },
    free: () => s.free,
    show: (_id, text, quiet) => {
      shown.push(text)
      silent.push(quiet)
    },
    forget: (id) => forgot.push(id),
  })
  return { s, shown, forgot, silent }
}

it('空いている時に、出す直前に確かめて 1 回だけ出し、60 分で画面から消す', async () => {
  const { s, shown, forgot, silent } = setup()
  await vi.advanceTimersByTimeAsync(MIN)
  expect(s.calls.slice(0, 3)).toEqual(['koekake', 'koekake/claim', 'koekake/confirm'])
  await vi.advanceTimersByTimeAsync(58 * MIN)
  expect(shown).toEqual(['お約束の時間です。'])
  expect(silent).toEqual([false])
  expect(forgot).toEqual([])
  await vi.advanceTimersByTimeAsync(3 * MIN)
  expect(forgot).toEqual(['koe-1'])
})
it('割り込みになる間・画面が隠れている間は聞きにも行かず、見えたらすぐ聞く', async () => {
  const { s, shown } = setup()
  s.free = false
  await vi.advanceTimersByTimeAsync(5 * MIN)
  s.free = true
  hide(true)
  await vi.advanceTimersByTimeAsync(5 * MIN)
  expect(s.calls).toEqual([])
  hide(false)
  document.dispatchEvent(new Event('visibilitychange'))
  await vi.advanceTimersByTimeAsync(0)
  expect(shown).toHaveLength(1)
})
it('受け取る間に本人が打ち始めたら待ち、空いてから確かめて出す。10 分を過ぎたら出さない', async () => {
  for (const [wait, count] of [
    [2, 1],
    [11, 0],
  ] as const) {
    const x = setup(() => {
      x.s.free = false
    })
    await vi.advanceTimersByTimeAsync(wait * MIN)
    expect(x.s.calls).not.toContain('koekake/confirm')
    x.s.free = true
    await vi.advanceTimersByTimeAsync(MIN)
    expect(x.shown).toHaveLength(count)
  }
})
it('例 33: 確認の返事を待つ間に画面が隠れた・本人が動き始めたら、読み上げずに文字だけ 1 回出す', async () => {
  for (const change of [() => hide(true), (x: { free: boolean }) => Object.assign(x, { free: false })]) {
    const x = setup(undefined, () => change(x.s))
    await vi.advanceTimersByTimeAsync(5 * MIN)
    expect(x.shown).toEqual(['お約束の時間です。'])
    expect(x.silent).toEqual([true])
    hide(false)
  }
})
it('例 25: 確認に通らなければ（取消・静かな時間など）、その後も出さない', async () => {
  const x = setup()
  x.s.ok = false
  await vi.advanceTimersByTimeAsync(MIN)
  x.s.ok = true
  await vi.advanceTimersByTimeAsync(5 * MIN)
  expect(x.shown).toEqual([])
})
it('確かめられない間は出さず、つながってから 1 回だけ出す', async () => {
  const x = setup()
  x.s.down = true
  await vi.advanceTimersByTimeAsync(2 * MIN)
  expect(x.shown).toEqual([])
  x.s.down = false
  await vi.advanceTimersByTimeAsync(2 * MIN)
  expect(x.shown).toHaveLength(1)
})
