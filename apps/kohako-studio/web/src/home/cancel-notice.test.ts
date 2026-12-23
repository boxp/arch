import { readFileSync } from 'node:fs'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { CANCEL_NOTICE_TEXT, createCancelNotice } from './cancel-notice'

function setup() {
  let text = ''
  const notice = createCancelNotice({
    read: () => text,
    write: (next) => {
      text = next
    },
    setTimeout: (fn, ms) => setTimeout(fn, ms) as unknown as number,
    clearTimeout: (id) => clearTimeout(id),
  })
  return {
    notice,
    read: () => text,
    set: (next: string) => {
      text = next
    },
  }
}
beforeEach(() => {
  vi.useFakeTimers()
})
afterEach(() => {
  vi.useRealTimers()
})

describe('録音取消の案内（BOXP-1389）', () => {
  it('2 秒で消える', () => {
    const t = setup()
    t.notice.show()
    expect(t.read()).toBe('録音を取り消しました（音声は破棄しました）。')
    vi.advanceTimersByTime(1999)
    expect(t.read()).toBe(CANCEL_NOTICE_TEXT)
    vi.advanceTimersByTime(1)
    expect(t.read()).toBe('')
  })

  it('取り消し直すと、最後の取消から 2 秒表示する', () => {
    const t = setup()
    t.notice.show()
    vi.advanceTimersByTime(1500)
    t.set('● 録音中 0:00 / 0:30')
    t.notice.show()
    vi.advanceTimersByTime(1999)
    expect(t.read()).toBe(CANCEL_NOTICE_TEXT)
    vi.advanceTimersByTime(1)
    expect(t.read()).toBe('')
  })

  it('Lean の全列と、各操作の後の表示が一致する', () => {
    const rows = readFileSync(new URL('../../contract/cancel-notice-model/cases.txt', import.meta.url), 'utf8')
      .trim()
      .split('\n')
    expect(rows).toHaveLength(5 ** 5)
    const mismatches: string[] = []
    for (const row of rows) {
      const [events, notes] = row.split(' '),
        t = setup()
      let seen = ''
      for (const event of events) {
        if (event === 'C') t.notice.show()
        else if (event === 'R') t.set('● 録音中 0:00 / 0:30')
        else if (event === 'I') t.notice.dismiss()
        else if (event === 'E') t.set('マイクが見つかりません。')
        else vi.advanceTimersByTime(1000)
        const text = t.read()
        seen += text === '' ? '-' : text === CANCEL_NOTICE_TEXT ? 'c' : 'o'
      }
      if (seen !== notes) mismatches.push(`${row} 実装=${seen}`)
      vi.clearAllTimers()
    }
    expect(mismatches).toEqual([])
  })
})
