/**
 * BOXP-1441: ノートのプレビューの <figure>。生の HTML は実行せず、決まった形にちょうど合う段落だけを部品にする。
 * 現行仕様: vault Projects/kohako-home/note-preview-spec.md「図・動画・音声と vault 外の素材」。
 */
export type FigureMedia = { tag: 'img' | 'video' | 'audio'; src: string; alt: string; muted: boolean; loop: boolean }
export type Figure = { media: FigureMedia[]; caption?: string }

const ATTRIBUTES = new Set([
  ...['src', 'alt', 'title', 'width', 'height', 'loading'],
  ...['controls', 'muted', 'loop', 'playsinline', 'preload'],
])
const ENTITIES: Record<string, string> = { amp: '&', lt: '<', gt: '>', quot: '"', '#39': "'", apos: "'", nbsp: ' ' }
const decode = (s: string) => s.replace(/&(amp|lt|gt|quot|#39|apos|nbsp);/g, (_, name: string) => ENTITIES[name])
const VALUE = `"[^"]*"|'[^']*'`
const ATTRS = String.raw`(?:\s+[a-zA-Z][\w:-]*(?:=(?:${VALUE}))?)*`
const MEDIA = String.raw`<img${ATTRS}\s*/?>|<video${ATTRS}\s*>\s*</video>|<audio${ATTRS}\s*>\s*</audio>`
const FIGURE = new RegExp(
  String.raw`^\s*<figure>\s*((?:(?:${MEDIA})\s*)+)(?:<figcaption>([^<]*)</figcaption>\s*)?</figure>\s*$`,
)

/** 段落の文から figure を読む。1 つでも決まりから外れたら undefined（呼び手は文字のまま出す）。 */
export function parseFigure(text: string): Figure | undefined {
  const m = FIGURE.exec(text)
  if (!m) return undefined
  const media: FigureMedia[] = []
  for (const [element] of m[1].matchAll(new RegExp(MEDIA, 'g'))) {
    const tag = /^<(img|video|audio)/.exec(element)?.[1] as FigureMedia['tag']
    const attributes = new Map<string, string>()
    const head = element.slice(tag.length + 1)
    for (const a of head.matchAll(new RegExp(String.raw`\s([a-zA-Z][\w:-]*)(?:=(${VALUE}))?`, 'g'))) {
      const name = a[1].toLowerCase()
      if (!ATTRIBUTES.has(name) || attributes.has(name)) return undefined
      attributes.set(name, decode((a[2] ?? '""').slice(1, -1)))
    }
    media.push({
      tag,
      src: attributes.get('src') ?? '',
      alt: attributes.get('alt') || attributes.get('title') || '',
      muted: attributes.has('muted'),
      loop: attributes.has('loop'),
    })
  }
  const caption = decode(m[2] ?? '').trim()
  return { media, ...(caption ? { caption } : {}) }
}

const FORMATS = {
  img: /\.(?:png|jpe?g|gif|webp)$/i,
  video: /\.(?:webm|mp4)$/i,
  audio: /\.(?:wav|mp3|ogg|m4a)$/i,
}
/** ノートのフォルダーから見た参照を vault 相対に解く。外部・絶対パス・根より上・隠し要素・対象外の形式は undefined。 */
export function mediaPath(src: string, base: string, tag: FigureMedia['tag']): string | undefined {
  let target: string
  try {
    target = decodeURIComponent(src)
  } catch {
    return undefined
  }
  if (!target || target.startsWith('/') || /^[a-z][a-z0-9+.-]*:/i.test(target)) return undefined
  const out = base.split('/').slice(0, -1)
  for (const part of target.split('/')) {
    if (part === '.') continue
    if (part === '..') {
      if (!out.length) return undefined
      out.pop()
    } else if (!part || part.startsWith('.')) return undefined
    else out.push(part)
  }
  const path = out.join('/')
  // biome-ignore lint/suspicious/noControlCharactersInRegex: vault 相対パスにバックスラッシュと C0 制御文字を含むものを拒否する
  return path.length <= 1500 && !/[\\\x00-\x1f\x7f]/.test(path) && FORMATS[tag].test(path) ? path : undefined
}
