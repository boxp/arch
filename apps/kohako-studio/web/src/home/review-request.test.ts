import { describe, expect, it } from 'vitest'
import { parseRequestRows, requestSelection, requestError } from './review-request'

describe('資料の依頼', () => {
  it('依頼記録を読み、未達と送信中を区別する', () => {
    const rows = parseRequestRows(
      'R {"id":1,"phase":"pending","text":"全文","digest":"abc","mode":"fix"}\nR {"id":2,"phase":"sending","text":"確認","digest":"def","mode":"consult"}',
    )
    expect(rows.map((r) => r.phase)).toEqual(['pending', 'sending'])
    expect(rows[0].text).toBe('全文')
  })
  it('下書きのみ初期選択し、依頼中は手で追加する', () => {
    expect(
      requestSelection([
        { id: 1, rev: 2, state: 'draft' },
        { id: 2, rev: 3, state: 'requested' },
      ]),
    ).toEqual([{ id: 1, rev: 2 }])
  })
  it('空と31件を拒否し、版変更と容量超過を伝える', () => {
    expect(requestError(0, '')).toContain('選')
    expect(requestError(31, '')).toContain('30')
    expect(requestError(1, 'note_changed')).toContain('新しく')
    expect(requestError(1, 'too_large')).toContain('減ら')
  })
})
