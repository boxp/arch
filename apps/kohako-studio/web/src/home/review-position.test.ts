import { expect, it } from 'vitest'
import { locate, normalized, type Anchor } from './review-position'

it('M1–5 選択文が重複した時は節で絞り、消えたら節頭か位置不明。元の記録は変えない', () => {
  const a: Anchor = { kind: 'md', sha: 'old', index: 1, section: 'B', selection: '検算' }
  const first = { index: 0, section: 'B', heading: true, text: 'B' }
  const line = { index: 1, section: 'B', text: '検算できます' }
  const other = { ...line, index: 2, section: 'A' }
  expect(locate(a, 'old', [first, line]).rule).toBe('M1')
  expect(locate(a, 'new', [other])).toMatchObject({ rule: 'M2', index: 2 })
  expect(locate(a, 'new', [first, line, other])).toMatchObject({ rule: 'M3', index: 1 })
  expect(locate(a, 'new', [first])).toMatchObject({ rule: 'M4', index: 0 })
  expect(locate(a, 'new', [])).toEqual({ rule: 'M5' })
  expect(a.index).toBe(1)
})
it('P1–5 指紋の重複と互換文字、点の解除、画像だけのページ削除', () => {
  const a: Anchor = { kind: 'pdf', sha: 'old', index: 16, hash: 'h', near: '入門', x: 0, y: 1 }
  const p = { index: 15, hash: 'h', text: '入門' }
  const q = { ...p, index: 16 }
  expect(locate(a, 'old', [q])).toMatchObject({ rule: 'P1', x: 0, y: 1 })
  expect(locate(a, 'new', [p])).toMatchObject({ rule: 'P2', index: 15, x: 0, y: 1 })
  expect(locate(a, 'new', [p, q]).index).toBe(16)
  expect(locate(a, 'new', [{ ...p, text: '⼊ 門！', hash: 'different' }])).toEqual({ rule: 'P3', index: 15 })
  expect(normalized('⼊ 門！')).toBe('入門')
  expect(locate(a, 'new', [{ index: 16, text: '' }])).toEqual({ rule: 'P4', index: 16 })
  expect(locate({ ...a, hash: undefined }, 'new', [{ index: 1, text: '' }])).toEqual({ rule: 'P5' })
})
