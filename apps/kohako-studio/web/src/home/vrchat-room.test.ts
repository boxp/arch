// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { contactText, initVrchatRoom, sightText, validateRoomView } from './vrchat-room'

// 仕様: vault Projects/kohako-home/vrchat-room-spec.md
const off = {
  contact: { state: 'off' },
  mock: null,
  scenes: [
    { id: 'stars', label: '星' },
    { id: 'sea', label: '海' },
  ],
}
const on = { ...off, contact: { state: 'on', until: 1, touches: 2, lastTouchAt: 1, other: 3, dropped: 1 } }
const base = { touches: 0, other: 0, dropped: 0 }
beforeEach(() => void vi.useFakeTimers())
afterEach(() => void vi.useRealTimers())
const flush = () => vi.advanceTimersByTimeAsync(0)

it('届いた段階を言い分け、ほかの信号は件数だけを出す', () => {
  expect(contactText({ state: 'on', ...base })).toContain('まだ何も届いていません')
  expect(contactText({ state: 'on', ...base, other: 5 })).toContain('接触はまだです')
  expect(contactText({ state: 'on', ...base, touches: 2, lastTouchAt: 1, other: 5 })).toMatch(/接触 2 回.*5 件/)
  expect(contactText({ state: 'off', ...base })).toContain('止まっています')
  expect(sightText({ scene: 'behind', seen: [] })).toContain('なし')
  expect(sightText(null)).toContain('使っていません')
})
it('形の違う応答は受け取らない', () => {
  for (const x of [null, {}, { contact: { state: 'x' }, scenes: [] }, { contact: { state: 'on' } }])
    expect(validateRoomView(x)).toBeNull()
  expect(validateRoomView(off)?.contact.state).toBe('off')
})
it('開いただけでは何も始めず、押した時だけ始めて、いつでも止められる', async () => {
  const calls: [string, string | undefined][] = []
  let view: unknown = off
  const root = document.createElement('section')
  initVrchatRoom({
    root,
    call: async (path, init) => {
      calls.push([path, init?.body as string | undefined])
      if (path.endsWith('/start')) view = on
      if (path.endsWith('/stop')) view = off
      return { status: 200, data: view as Record<string, unknown> }
    },
  })
  await flush()
  await vi.advanceTimersByTimeAsync(9000)
  expect(calls.every(([p]) => p === 'vrchat-room')).toBe(true)
  const find = (text: string) => [...root.querySelectorAll('button')].find((b) => b.textContent === text)
  expect(find('■ 受信を止める')?.hidden).toBe(true)
  find('接触の受信を始める')?.click()
  await flush()
  expect(root.textContent).toContain('接触 2 回')
  expect(find('接触の受信を始める')?.hidden).toBe(true)
  find('■ 受信を止める')?.click()
  await flush()
  expect(root.textContent).toContain('止まっています')
  const select = root.querySelector('select') as HTMLSelectElement
  select.value = 'sea'
  find('この場面にする')?.click()
  await flush()
  expect(calls.at(-1)).toEqual(['vrchat-room/mock', '{"scene":"sea"}'])
})
it('操作の前に出した照会の遅れた答えで、操作後の表示を戻さない', async () => {
  let release: (() => void) | undefined
  const root = document.createElement('section')
  initVrchatRoom({
    root,
    call: (path) =>
      path === 'vrchat-room'
        ? new Promise((r) => {
            release = () => r({ status: 200, data: on })
          })
        : Promise.resolve({ status: 200, data: off }),
  })
  for (const b of root.querySelectorAll('button')) if (b.textContent === '■ 受信を止める') b.click()
  await flush()
  release?.()
  await flush()
  expect(root.textContent).toContain('止まっています')
})
it('始める直後から止められ、始める要求が遅れて通っても、もう一度止める', async () => {
  const calls: string[] = []
  let started: (() => void) | undefined
  const root = document.createElement('section')
  initVrchatRoom({
    root,
    call: (path) => {
      calls.push(path)
      return path.endsWith('/start')
        ? new Promise((r) => {
            started = () => r({ status: 200, data: on })
          })
        : Promise.resolve({ status: 200, data: off })
    },
  })
  await flush()
  const find = (text: string) => [...root.querySelectorAll('button')].find((b) => b.textContent === text)
  find('接触の受信を始める')?.click()
  expect(find('■ 受信を止める')?.hidden).toBe(false)
  expect(find('接触の受信を始める')?.hidden).toBe(true)
  expect(root.textContent).toContain('準備しています')
  find('■ 受信を止める')?.click()
  await flush()
  expect(calls.filter((c) => c.endsWith('/stop'))).toHaveLength(1)
  started?.()
  await flush()
  expect(calls.filter((c) => c.endsWith('/stop'))).toHaveLength(2)
  expect(root.textContent).toContain('止まっています')
})
it('空の欄は出さず、操作に失敗した時だけ案内を出す', async () => {
  const root = document.createElement('section')
  initVrchatRoom({
    root,
    call: async (path) => (path === 'vrchat-room' ? { status: 200, data: off } : { status: 500, data: null }),
  })
  await flush()
  const shown = () => [...root.querySelectorAll('p')].filter((p) => !p.hidden)
  expect(shown().every((p) => p.textContent)).toBe(true)
  expect(shown()).toHaveLength(2)
  for (const b of root.querySelectorAll('button')) if (b.textContent === 'この場面にする') b.click()
  await flush()
  expect(root.textContent).toContain('操作できませんでした')
  expect(shown()).toHaveLength(3)
})
it('?vrchat=1 の時だけ欄を出す', () => {
  expect(readFileSync('home.html', 'utf8')).toMatch(/<section id="vrchat-panel"[^>]* hidden>/)
  expect(readFileSync('src/home/main.ts', 'utf8')).toContain(
    "if (new URLSearchParams(window.location.search).get('vrchat') === '1')\n  initVrchatRoom(",
  )
})
