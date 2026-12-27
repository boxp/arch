// note-preview-spec BOXP-1234。再配置は表示用。保存した anchor に書き戻さない。
export type Anchor = {
  sha: string
  kind: 'md' | 'pdf'
  index?: number
  section?: string
  quote?: string
  selection?: string
  hash?: string
  count?: number
  title?: string
  near?: string
  x?: number
  y?: number
}
export type Part = { index: number; text: string; section?: string; heading?: boolean; hash?: string }
export type Position = {
  rule: 'M1' | 'M2' | 'M3' | 'M4' | 'M5' | 'P1' | 'P2' | 'P3' | 'P4' | 'P5'
  index?: number
  x?: number
  y?: number
}
export const normalized = (s: string) => s.normalize('NFKC').replace(/[^\p{L}\p{N}]/gu, '')
export const limit = (s: string, n: number) => Array.from(s).slice(0, n).join('')
export async function fingerprint(s: string) {
  const data = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(s))
  return Array.from(new Uint8Array(data), (n) => n.toString(16).padStart(2, '0')).join('')
}
export function locate(a: Anchor, sha: string, parts: Part[]): Position {
  const original = parts.find((p) => p.index === a.index)
  if (a.kind === 'md') {
    if (a.index === undefined || (sha === a.sha && original)) return { rule: 'M1', index: a.index }
    const needle = a.selection && normalized(a.selection)
    const matches = parts.filter((p) => (needle ? p.text.includes(needle) : !!a.hash && p.hash === a.hash))
    if (matches.length === 1) return { rule: 'M2', index: matches[0].index }
    const local = matches.filter((p) => p.section === a.section)
    if (local.length === 1) return { rule: 'M3', index: local[0].index }
    const section = parts.filter((p) => p.heading && p.section === a.section)
    return section.length === 1 ? { rule: 'M4', index: section[0].index } : { rule: 'M5' }
  }
  const point = { x: a.x, y: a.y }
  if (sha === a.sha && original) return { rule: 'P1', index: a.index, ...point }
  const exact = parts.filter((p) => a.hash && p.hash === a.hash)
  const page = exact.length === 1 ? exact[0] : exact.find((p) => p.index === a.index)
  if (page) return { rule: 'P2', index: page.index, ...point }
  const text = normalized(a.near || a.title || '')
  const near = parts.filter((p) => text && normalized(p.text).includes(text))
  if (near.length === 1) return { rule: 'P3', index: near[0].index }
  return original ? { rule: 'P4', index: a.index } : { rule: 'P5' }
}

export type PageText = { text: string; x: number; y: number }[]
export type PageReader = (page: number) => Promise<PageText>
export type Target = Part & { node: HTMLElement; raw: string; items?: PageText }
export function targets(body: HTMLElement, pdf: boolean): Target[] {
  if (pdf)
    return Array.from(body.querySelectorAll<HTMLElement>('section[data-index]>div'), (node, i) => ({
      node,
      index: i + 1,
      text: '',
      raw: '',
    }))
  const names = new Map<string, number>(),
    levels: string[] = []
  const nodes = body.querySelectorAll<HTMLElement>(
    '.np-md > :is(p,pre,blockquote,h3,h4,h5,h6,.md-table,.np-figure):not(.np-scroll-hint),.np-md li',
  )
  return Array.from(nodes, (node, index) => {
    const raw = (node.dataset.source ?? node.textContent).trim() || node.querySelector('img')?.getAttribute('alt') || ''
    const heading = /^H[3-6]$/.test(node.tagName)
    if (heading) {
      const level = Number(node.tagName[1]) - 3
      levels.length = level
      const key = JSON.stringify([...levels, raw])
      const n = (names.get(key) ?? 0) + 1
      names.set(key, n)
      levels.push(n === 1 ? raw : `${raw}（${n}）`)
    }
    return {
      node,
      index,
      raw,
      heading,
      section: limit(levels.filter(Boolean).join(' › '), 2000),
      text: normalized(raw),
    }
  })
}
export async function prepare(t: Target, reader?: PageReader) {
  if (t.hash !== undefined) return
  if (reader) {
    t.items = await reader(t.index)
    t.raw = t.items.map((item) => item.text).join(' ')
    t.text = normalized(t.raw)
  }
  t.hash = t.text ? await fingerprint(t.text) : ''
}
export function anchorAt(
  t: Target,
  sha: string,
  count: number,
  selection?: string,
  point?: { x: number; y: number },
): Anchor {
  const hash = t.hash || undefined
  if (!t.items)
    return { kind: 'md', sha, index: t.index, section: t.section, hash, quote: limit(t.raw, 400), selection }
  const a: Anchor = { kind: 'pdf', sha, index: t.index, count, hash, title: limit(t.raw, 80) }
  if (!point) return a
  let distance = Infinity
  for (const item of t.items) {
    const d = Math.hypot((point.x - item.x) * t.node.clientWidth, (point.y - item.y) * t.node.clientHeight)
    if (d < distance && item.text.trim()) {
      a.near = limit(item.text, 80)
      distance = d
    }
  }
  return { ...a, ...point }
}
