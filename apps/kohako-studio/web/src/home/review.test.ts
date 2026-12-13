import { expect, it, vi } from 'vitest'
import { hasPin, jumpTo, place } from './review'
import { locate, type Anchor } from './review-position'

it('改版 PDF の P3・P4 とページ全体には点を出さず、ページへ移動する', () => {
  const anchor: Anchor = { kind: 'pdf', sha: 'old', index: 1, hash: 'old', near: '残った文', x: 0, y: 0 }
  const p3 = locate(anchor, 'new', [{ index: 2, text: '残った文', hash: 'new' }])
  const p4 = locate(anchor, 'new', [{ index: 1, text: '', hash: '' }])
  const page = locate({ kind: 'pdf', sha: 'new', index: 1 }, 'new', [{ index: 1, text: '' }])
  expect(p3.rule).toBe('P3')
  expect(p4.rule).toBe('P4')
  for (const position of [p3, p4, page]) expect(hasPin(true, position)).toBe(false)
  expect(place(anchor, p3)).toBe('1 → 2 ページ')
  expect(place(anchor, p4)).toBe('1 ページ')
  const body = { scrollTop: 0, getBoundingClientRect: () => ({ top: 50 }) } as HTMLElement
  const target = { getBoundingClientRect: () => ({ top: 200 }) } as HTMLElement
  jumpTo(body, target)
  expect(body.scrollTop).toBe(126)
})

it('同版・指紋一致の (0, 0) と Markdown は印を残してそこへ移動する', () => {
  const anchor: Anchor = { kind: 'pdf', sha: 'old', index: 1, hash: 'h', x: 0, y: 0 }
  const p1 = locate(anchor, 'old', [{ index: 1, text: '', hash: 'h' }])
  const p2 = locate(anchor, 'new', [{ index: 2, text: '', hash: 'h' }])
  expect(hasPin(true, p1)).toBe(true)
  expect(hasPin(true, p2)).toBe(true)
  expect(hasPin(false, { rule: 'M1', index: 0 })).toBe(true)
  expect(place(anchor, p2)).toBe('1 → 2 ページ・印の所')
  const body = { scrollTop: 0, getBoundingClientRect: () => ({ top: 50 }) } as HTMLElement
  const target = { getBoundingClientRect: () => ({ top: 200 }) } as HTMLElement
  const focus = vi.fn()
  const pin = { getBoundingClientRect: () => ({ top: 160 }), focus } as unknown as HTMLElement
  jumpTo(body, target, pin)
  expect(body.scrollTop).toBe(86)
  expect(focus).toHaveBeenCalledWith({ preventScroll: true })
})
