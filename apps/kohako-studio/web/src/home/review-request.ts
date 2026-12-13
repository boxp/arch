export type RequestRow = {
  id: number
  sha?: string
  ticket?: string
  phase: 'pending' | 'sending' | 'sent' | 'cancelled'
  text: string
  digest: string
  mode: 'consult' | 'fix'
}
export function parseRequestRows(text: string): RequestRow[] {
  return text
    .split('\n')
    .filter((line) => line.startsWith('R '))
    .map((line) => {
      const r = JSON.parse(line.slice(2)) as RequestRow
      if (
        !Number.isSafeInteger(r.id) ||
        r.id < 1 ||
        !['pending', 'sending', 'sent', 'cancelled'].includes(r.phase) ||
        typeof r.text !== 'string' ||
        typeof r.digest !== 'string' ||
        !['consult', 'fix'].includes(r.mode)
      )
        throw Error('invalid request')
      return r
    })
}
export function requestSelection(rows: { id: number; rev: number; state: string }[]) {
  return rows.filter((r) => r.state === 'draft').map(({ id, rev }) => ({ id, rev }))
}
export function requestError(count: number, error: unknown): string {
  if (!count) return 'コメントを選んでください。'
  if (count > 30) return '30件以内に減らしてください。'
  if (error === 'note_changed') return '資料が新しくなっています。読み直してから頼んでください。'
  if (error === 'too_large') return '渡る文が大きすぎます。コメントを減らしてください。'
  if (error === 'changed') return 'コメントが更新されました。読み直して選び直してください。'
  if (error === 'pending') return '未達の依頼を先に確認してください。'
  return '結果を確認できません。読み直して依頼の状態を確認してください。'
}
