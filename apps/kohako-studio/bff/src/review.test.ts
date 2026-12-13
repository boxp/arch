import { expect, it } from 'vitest'
import { validateApply } from './kanban.js'

it('本人用の適用口へ渡すのは資料別の保存・編集・状態操作だけ', () => {
  const sha = 'a'.repeat(64)
  const add = {
    op_id: 'abc12345',
    op: 'review-add',
    path: 'Projects/説明.md',
    text: '直したい',
    anchor: { kind: 'md', sha, index: 0, selection: '説明' },
  }
  const edit = { ...add, op: 'review-edit', id: 1, rev: 2 }
  const state = { op_id: add.op_id, op: 'review-state', path: add.path, id: 1, rev: 2, state: 'resolved' }
  const pdf = { ...add, path: 'a.pdf', anchor: { kind: 'pdf', sha, index: 1, count: 2, x: 0, y: 1 } }
  for (const b of [add, edit, state, pdf]) expect(validateApply(b)).toEqual({ ok: true, body: b })
  for (const b of [
    { ...add, op: 'review-request' },
    { ...state, state: 'requested' },
    { ...edit, rev: 0 },
    { ...add, text: ' ' },
    { ...add, text: 'あ'.repeat(2001) },
    { ...pdf, anchor: { ...pdf.anchor, x: 1.1 } },
    { ...add, path: 'a.pdf' },
    { ...add, path: 'Reviews/a.md' },
    { ...add, path: '../a.md' },
    { ...add, anchor: { ...add.anchor, selection: '文'.repeat(401) } },
  ])
    expect(validateApply(b).ok).toBe(false)
})
