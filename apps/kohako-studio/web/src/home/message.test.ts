// @vitest-environment happy-dom
import { watchLength } from './message'
import { expect, it } from 'vitest'
import { MessageQueue } from './queue'
import { parseReauth, serializeReauth } from './reauth'
import { parseUnconfirmed, messageBody } from './resume'
const text = `  ${'あ'.repeat(99994)}\n😀終\n`
const notice = {
  eventId: 'event-123456',
  source: 'alertmanager',
  title: '題',
  kind: 'text' as const,
  value: text,
  replyId: 'reply-123456',
}
const payload = { kind: 'text' as const, requestId: 'request-123456', text, expiresAt: 12345 }
it('10万文字の前後空白・改行・絵文字を通常と通知の送信待ち、再認証、未確認再送で保つ', () => {
  const q = new MessageQueue()
  expect(q.add(text, 1).ok).toBe(true)
  expect(q.addNotice(notice, 2).ok).toBe(true)
  const stash = { v: 1 as const, draft: text, queue: q.list().map((x) => x.notice ?? x.text), at: 2, reloadAt: 2 }
  expect(parseReauth(serializeReauth(stash), 2)).toEqual({ ...stash, queue: [text, notice] })
  expect(parseUnconfirmed(messageBody(payload))).toEqual(payload)
})
it('末尾の改行も数え、10万1文字は積まず未確認としても送らない', () => {
  const q = new MessageQueue()
  const over = `${text}\n`
  expect(q.add(over, 1).ok).toBe(false)
  expect(q.addNotice({ ...notice, value: over }, 2).ok).toBe(false)
  expect(q.size).toBe(0)
  expect(parseUnconfirmed(messageBody({ ...payload, text: over }))).toBeNull()
})
it('貼り付け直後に上限と対処を示し、編集後に解除する', () => {
  const input = document.createElement('textarea')
  const { note, check } = watchLength(input)
  input.value = `${text}終`
  input.dispatchEvent(new Event('input'))
  expect(note.hidden).toBe(false)
  expect(note.textContent).toContain('100,000文字')
  expect(note.textContent).toContain('分けて')
  expect(check()).toBe(false)
  expect(input.value).toBe(`${text}終`)
  input.value = text
  input.dispatchEvent(new Event('input'))
  expect(note.hidden).toBe(true)
  expect(check()).toBe(true)
})
