import { notePathOk } from './notes.js'
import { pdfPathOk } from './pdf.js'

export type ReviewBody = {
  op_id: string
  path: string
} & (
  | { op: 'review-add'; text: string; anchor: Record<string, unknown> }
  | { op: 'review-edit'; id: number; rev: number; text: string; anchor: Record<string, unknown> }
  | { op: 'review-state'; id: number; rev: number; state: 'draft' | 'resolved' | 'withdrawn' }
)
const positive = (n: unknown): n is number => typeof n === 'number' && Number.isSafeInteger(n) && n > 0
const digest = (s: unknown) => typeof s === 'string' && /^[a-f0-9]{64}$/.test(s)
const ratio = (n: unknown) => typeof n === 'number' && n >= 0 && n <= 1
function validAnchor(value: unknown, pdf: boolean): value is Record<string, unknown> {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return false
  const a = value as Record<string, unknown>
  const fields = pdf ? ['count', 'title', 'near', 'x', 'y'] : ['section', 'quote', 'selection']
  if (Object.keys(a).some((k) => !['kind', 'sha', 'index', 'hash', ...fields].includes(k))) return false
  if (!digest(a.sha) || ('hash' in a && !digest(a.hash))) return false
  for (const [key, max] of Object.entries({ section: 2000, quote: 400, selection: 400, title: 80, near: 80 })) {
    const v = a[key]
    if (v !== undefined && (typeof v !== 'string' || [...v].length > max)) return false
  }
  if (pdf)
    return (
      a.kind === 'pdf' &&
      positive(a.index) &&
      positive(a.count) &&
      a.index <= a.count &&
      ((!('x' in a) && !('y' in a)) || (ratio(a.x) && ratio(a.y)))
    )
  return a.kind === 'md' && (a.index === undefined || a.index === 0 || positive(a.index))
}

// board/apply の本人確認後。原本の相対パスだけを受け、保存先は runner で決める。
export function reviewBody(r: Record<string, unknown>, op_id: string): ReviewBody | undefined {
  const { op, path, id, rev, text, anchor, state } = r
  if (
    typeof path !== 'string' ||
    /^Reviews\//i.test(path) ||
    !notePathOk(`Reviews/${path}.review.md`) ||
    !(notePathOk(path) || pdfPathOk(path))
  )
    return
  if (op === 'review-state') {
    if (positive(id) && positive(rev) && (state === 'draft' || state === 'resolved' || state === 'withdrawn'))
      return { op_id, op, path, id, rev, state }
    return
  }
  if (typeof text !== 'string' || !text.trim() || [...text].length > 2000 || !validAnchor(anchor, pdfPathOk(path)))
    return
  if (op === 'review-add') return { op_id, op, path, text, anchor }
  if (op === 'review-edit' && positive(id) && positive(rev)) return { op_id, op, path, text, anchor, id, rev }
}
