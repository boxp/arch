import { describe, expect, it } from 'vitest'
import { readTicketWide, TICKET_WIDE_KEY, writeTicketWide } from './ticketWide'

// 期待値は vault Projects/kohako-home/kanban-board-spec.md「票の欄の読みやすさ（BOXP-1025）」から書く。
function mem(init: Record<string, string> = {}) {
  const m = new Map(Object.entries(init))
  return {
    get length() {
      return m.size
    },
    key: (i: number) => [...m.keys()][i] ?? null,
    getItem: (k: string) => m.get(k) ?? null,
    setItem: (k: string, v: string) => void m.set(k, v),
    removeItem: (k: string) => void m.delete(k),
    m,
  }
}
const broken = {
  length: 0,
  key: () => null,
  getItem: () => {
    throw new Error('denied')
  },
  setItem: () => {
    throw new Error('quota')
  },
  removeItem: () => {
    throw new Error('denied')
  },
}

describe('広げる の端末の記憶', () => {
  it('鍵は kohako-home-board-wide', () => expect(TICKET_WIDE_KEY).toBe('kohako-home-board-wide'))
  it('値が 1 の時だけ広げる', () => {
    expect(readTicketWide(mem({ 'kohako-home-board-wide': '1' }))).toBe(true)
    expect(readTicketWide(mem({ 'kohako-home-board-wide': '0' }))).toBe(false)
    expect(readTicketWide(mem({ 'kohako-home-board-wide': 'true' }))).toBe(false)
    expect(readTicketWide(mem())).toBe(false)
  })
  it('読めない・無い端末は毎回半分から', () => {
    expect(readTicketWide(broken)).toBe(false)
    expect(readTicketWide(null)).toBe(false)
  })
  it('広げる → 1 を書き、元の幅へ → 鍵を消す。書けなくても例外を出さない', () => {
    const kv = mem()
    writeTicketWide(kv, true)
    expect(kv.m.get('kohako-home-board-wide')).toBe('1')
    expect(readTicketWide(kv)).toBe(true)
    writeTicketWide(kv, false)
    expect(kv.m.has('kohako-home-board-wide')).toBe(false)
    expect(() => writeTicketWide(broken, true)).not.toThrow()
    expect(() => writeTicketWide(null, true)).not.toThrow()
  })
})
