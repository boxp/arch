import { must } from '../must'
import { type Figure, type FigureMedia, mediaPath, parseFigure } from './figure'
import {
  IMAGE_MISSING,
  MediaError,
  type MediaLoader,
  mediaNotice,
  UNPLAYABLE,
  UNREACHABLE,
  UNSHOWABLE,
} from './notemedia'
export type Inline = {
  type: 'text' | 'code' | 'bold' | 'italic' | 'strike' | 'link' | 'image' | 'note'
  text: string
  url?: string
  path?: string
  /** 埋め込み画像（BOXP-1045）: 試す順の取得先。url は最初の 1 つ。 */
  urls?: string[]
  /** 埋め込み画像の幅（px、`![[a.png|300]]`）。 */
  width?: number
  // 太字・取り消し線・斜体の中にリンクや票 ID があるときだけ持つ（中身は 1 段だけ解釈する）。
  children?: Inline[]
}
export type Block = {
  type: 'paragraph' | 'heading' | 'list' | 'quote' | 'code' | 'rule' | 'table' | 'figure'
  /** コードブロックの言語（図にする mermaid だけ）。 */
  lang?: string
  figure?: Figure
  text?: string
  /** 表（プレビューだけ）: 1 行目が見出し。 */
  rows?: string[][]
  level?: number
  ordered?: boolean
  items?: string[]
  indents?: number[]
  inline?: Inline[]
}
const safeUrl = (url: string) => {
  try {
    const u = new URL(url)
    return ['http:', 'https:', 'mailto:'].includes(u.protocol) ? u.href : undefined
  } catch {
    return undefined
  }
}
// BOXP-581: vault 内ノートを端末の Obsidian アプリで開くリンク。BOXP vault の open 操作だけを許し、
// vault 相対パスを検査して正規化し直す（任意スキームや他 vault・他操作は従来どおりリンクにしない）。
export const OBSIDIAN_VAULT = 'BOXP'
const encodePathParam = (path: string) =>
  encodeURIComponent(path).replace(/[!'()*]/g, (c) => `%${c.charCodeAt(0).toString(16).toUpperCase()}`)
export function obsidianNoteUrl(path: string): string {
  return `obsidian://open?vault=${OBSIDIAN_VAULT}&file=${encodePathParam(path)}`
}
export function obsidianNotePath(raw: string): string | undefined {
  const m = /^obsidian:\/\/open\/?\?([^#]*)$/i.exec(raw)
  if (!m) return undefined
  try {
    const params = new Map<string, string>()
    for (const part of m[1].split('&')) {
      const eq = part.indexOf('=')
      if (eq < 1) return undefined
      const key = part.slice(0, eq),
        value = decodeURIComponent(part.slice(eq + 1))
      if (!['vault', 'file'].includes(key) || params.has(key)) return undefined
      params.set(key, value)
    }
    const path = params.get('file')
    if (
      params.get('vault') !== OBSIDIAN_VAULT ||
      !path ||
      path.length > 1500 ||
      // biome-ignore lint/suspicious/noControlCharactersInRegex: vault 相対パスにバックスラッシュと C0 制御文字を含むものを拒否する
      /[\\\x00-\x1f\x7f]/.test(path) ||
      path.split('/').some((p) => !p.trim() || p.startsWith('.'))
    )
      return undefined
    return path
  } catch {
    return undefined
  }
}
// BOXP-1017 段 2: 名前を押すと家の中（票は盤の票の欄、ノートはプレビュー）、横の独立したボタンでもう一方へ。
// 設定「ノートを開く先」は端末ごと（home＝家の中で見る・既定／obsidian）。GitHub の行き先は、その種類の家の機能
// （票・盤なら盤、それ以外はノート）が使えない間だけ、段 2 以前の今の形として横に残す（閲覧手段を先に消さない）。
// 現行仕様: vault Projects/kohako-home/note-link-spec.md「ノートのリンクも家の中で開く（BOXP-1017 段 2）」。
export type NoteOpen = 'home' | 'obsidian'
// BOXP-879: 非公開 boxp/obsidian-vault の main で見る行き先。. の無い最後の部分にだけ .md を足す（他の拡張子は推測しない）。
const GITHUB_VAULT = 'https://github.com/boxp/obsidian-vault/blob/main/'
const GITHUB_HINT =
  '非公開リポジトリのため、GitHubにログインした端末で、同期済みのノートだけ見られます（同期前・未ログインでは見られません）'
export function githubNoteUrl(path: string): string | undefined {
  const note = obsidianNotePath(obsidianNoteUrl(path))
  if (note === undefined) return undefined
  const file = note.slice(note.lastIndexOf('/') + 1).includes('.') ? note : `${note}.md`
  return GITHUB_VAULT + file.split('/').map(encodePathParam).join('/')
}
let noteOpen: NoteOpen = 'home'
/** 端末の既定（設定「ノートを開く先」）。obsidian 以外は home。以後に描くリンクに使う。 */
export function setNoteOpen(target: NoteOpen): void {
  noteOpen = target === 'obsidian' ? 'obsidian' : 'home'
}
/** 家の中の行き先（使えるかは見ない）。票・盤・PDF・.md のノート・. の無いパス（.md を足す）だけ。 */
export function homeTarget(path: string): string | undefined {
  const comment = /#C-([1-9]\d*)$/.exec(path)
  if (comment) {
    const base = homeTarget(path.slice(0, comment.index))
    return base?.startsWith('#note/') ? `${base}?comment=C-${comment[1]}` : base
  }
  const ticket = /^Tickets\/(BOXP-\d{1,6})(?:\.md)?$/.exec(path)
  if (ticket) return `#board/${ticket[1]}`
  if (/^Boards\/Task Board(?:\.md)?$/.test(path)) return '#board'
  const last = path.slice(path.lastIndexOf('/') + 1)
  if (/\.(?:md|pdf)$/i.test(last)) return `#note/${encodePathParam(path)}`
  return last.includes('.') ? undefined : `#note/${encodePathParam(`${path}.md`)}`
}
/** BOXP-1043: 障害の票・障害の盤のパスなら家の Incident Board の行き先。ほかの Incidents/ は対象外。 */
export function incidentTarget(path: string): string | undefined {
  const m = /^Incidents\/Tickets\/(INC-\d{1,6})(?:\.md)?$/.exec(path)
  if (m) return `#incident/${m[1]}`
  return /^Incidents\/Incident Board(?:\.md)?$/.test(path) ? '#incident' : undefined
}
/** `#note/…` から vault 相対パス。リンクと同じ検査を通った .md ・.pdf・対応画像だけ。 */
export function noteHash(hash: string): string | undefined {
  const m = /^#note\/([^?]+)(?:\?comment=C-[1-9]\d*)?$/s.exec(hash)
  if (!m) return undefined
  try {
    const path = obsidianNotePath(obsidianNoteUrl(decodeURIComponent(m[1])))
    return path && /\.(?:md|pdf|png|jpe?g|gif|webp)$/i.test(path) ? path : undefined
  } catch {
    return undefined
  }
}
// 盤・ノートが使える（盤の入口が出ている／notes/status が enabled）時だけ家の中の行き先を出す（押しても何も起きない部品は出さない）。
let boardHome = false,
  noteHome = false,
  incidentHome = false
/** 盤が使えるかを覚える。変わった時だけ true を返す（呼び手が表示済みのリンクを描き直す）。 */
export function setBoardHome(on: boolean): boolean {
  const changed = boardHome !== on
  boardHome = on
  return changed
}
/** ノートが使えるかを覚える。変わった時だけ true を返す。 */
export function setNoteHome(on: boolean): boolean {
  const changed = noteHome !== on
  noteHome = on
  return changed
}
/** BOXP-1043: Incident Board が使えるかを覚える。変わった時だけ true を返す。 */
export function setIncidentHome(on: boolean): boolean {
  const changed = incidentHome !== on
  incidentHome = on
  return changed
}
/** 障害のパスは Incident Board が使えればそこ、そうでなければ今までどおり（ノート）。 */
const targetOf = (path: string) => (incidentHome && incidentTarget(path)) || homeTarget(path)
/** 票・盤のパスは盤、障害は Incident Board、それ以外はノートの機能が使えるか。 */
function featureOn(path: string): boolean {
  const t = targetOf(path)
  return t?.startsWith('#incident') ? incidentHome : t && !t.startsWith('#note/') ? boardHome : noteHome
}
function usableTarget(path: string): string | undefined {
  const t = targetOf(path)
  return t && featureOn(path) ? t : undefined
}
// 部品は「名前（下線）1 つ＋独立した枠のボタン 1 つ」か「名前だけ（Obsidian）」。見える部品と押せる所を 1 対 1 にする。
function fillNoteLink(doc: Document, wrap: HTMLElement, path: string, text: string, target: NoteOpen) {
  const home = usableTarget(path),
    obsidian = obsidianNoteUrl(path),
    main = doc.createElement('a'),
    label = doc.createElement('span')
  label.textContent = text
  main.append(label)
  main.referrerPolicy = 'no-referrer'
  if (home && target === 'home') {
    main.className = `home-link ${home.startsWith('#note/') ? 'home-note' : 'home-ticket'}`
    main.href = home
    main.title = `家の中で開く: ${path}`
  } else {
    // Obsidian は新規タブにすると端末によって空タブが残るため、同じタブのままアプリへ渡す。
    main.className = 'obsidian-note'
    main.href = obsidian
    main.title = `Obsidianで開く: ${path}`
  }
  const github = featureOn(path) ? undefined : githubNoteUrl(path)
  if (!home && !github) return wrap.replaceChildren(main)
  const button = doc.createElement('a')
  button.referrerPolicy = 'no-referrer'
  if (!home) {
    // 押したときだけ新しいタブで GitHub を開く（先読み・存在確認はしない）。
    button.className = 'note-alt'
    button.href = must(github)
    button.title = `GitHubで見る: ${path}（${GITHUB_HINT}）`
    button.target = '_blank'
    button.rel = 'noopener noreferrer'
    button.textContent = 'GitHubで見る'
  } else if (target === 'home') {
    button.className = 'note-alt'
    button.href = obsidian
    button.title = `Obsidianで開く: ${path}`
    button.textContent = 'Obsidianで開く'
  } else {
    button.className = 'note-alt home-alt'
    button.href = home
    button.title = `家の中で開く: ${path}`
    button.textContent = '家で見る'
  }
  wrap.replaceChildren(main, button)
}
/** 検査済みの vault 相対パスからリンクの部品を作る。検査を通らなければ作らない。 */
export function noteLinkElement(
  doc: Document,
  path: string,
  text: string,
  target: NoteOpen = noteOpen,
): HTMLElement | undefined {
  const note = obsidianNotePath(obsidianNoteUrl(path))
  if (note === undefined) return undefined
  const wrap = doc.createElement('span')
  wrap.className = 'note-link'
  fillNoteLink(doc, wrap, note, text, target)
  return wrap
}
/** 表示済みのリンクを新しい既定（と盤・ノートが使えるか）で描き直す（Obsidian 側の href から検査済みパスを取り直す）。 */
export function refreshNoteLinks(root: ParentNode, target: NoteOpen = noteOpen, doc: Document = document): void {
  for (const wrap of Array.from(root.querySelectorAll<HTMLElement>('.note-link'))) {
    const anchors = Array.from(wrap.children) as HTMLAnchorElement[],
      obsidian = anchors.find((a) => (a.getAttribute('href') ?? '').startsWith('obsidian:')),
      path = obsidian ? obsidianNotePath(obsidian.getAttribute('href') ?? '') : undefined,
      text = anchors[0]?.children[0]?.textContent ?? ''
    if (path !== undefined) fillNoteLink(doc, wrap, path, text, target)
  }
}
export function vaultImageUrl(raw: string): string | undefined {
  if (!raw.startsWith('kohako-vault:')) return undefined
  try {
    const path = decodeURIComponent(raw.slice(13))
    if (
      !path ||
      path.length > 1500 ||
      // biome-ignore lint/suspicious/noControlCharactersInRegex: vault 相対パスにバックスラッシュと C0 制御文字を含むものを拒否する
      /[\\\x00-\x1f]/.test(path) ||
      path.split('/').some((p) => !p || p.startsWith('.')) ||
      !/\.(png|jpe?g|gif|webp)$/i.test(path)
    )
      return undefined
    return `/kohako/api/v1/vault-image?path=${encodeURIComponent(path)}`
  } catch {
    return undefined
  }
}
const noteTitle = (path: string) => must(path.split('/').pop()).replace(/\.md$/i, '')
// 文字で書かれた vault 絶対パス（空白・括弧を含んでもよい）と、vault 直下の主要フォルダから始まる相対パス
// （コード表記を含む）もノートリンクにする。docs/ などリポジトリのパスと紛らわしいフォルダは対象外。
const VAULT_ROOT = '/home/boxp/Documents/obsidian-headless/BOXP/'
const VAULT_DIRS = /^(?:Tickets|Projects|Boards|Incidents|Infrastructure)\//
// BOXP-778: Obsidian の wiki リンク [[パス|別名]]・[[パス]]。拡張子が無ければ .md を補い、#見出し は外してノート本体を開く。
// スキームらしい書き出し（javascript: など）と vault 外の絶対パスはリンクにしない（obsidianNotePath の検査も通す）。
// 最後の部分が「. + 英字始まりの英数字 1〜8 文字」で終われば拡張子付きとしてそのまま開く（v1.2 や空白を含むものは .md を補う）。
const WIKI_EXT = /\.[A-Za-z][A-Za-z0-9]{0,7}$/
function wikiNote(inner: string, base?: string, preview = false): Inline | undefined {
  const bar = inner.indexOf('|'),
    rawTarget = (bar < 0 ? inner : inner.slice(0, bar)).trim(),
    comment = /#C-[1-9]\d*$/.exec(rawTarget)?.[0] ?? '',
    target = rawTarget.replace(/#.*$/s, '').trim(),
    alias = bar < 0 ? '' : inner.slice(bar + 1).trim()
  const heading = rawTarget.slice(target.length).replace(/^#/, '').trim()
  const label = (name: string) =>
    alias || (preview && heading && !comment ? [name, heading].filter(Boolean).join(' › ') : name)
  if (preview && !target.includes('/') && !/^(?:BOXP|INC)-\d{1,6}$/.test(target))
    return { type: 'text', text: label(noteTitle(target)) || 'ノート' }
  if (!target || /^[A-Za-z][A-Za-z0-9+.-]*:/.test(target)) return undefined
  let rel = target.startsWith(VAULT_ROOT)
    ? target.slice(VAULT_ROOT.length)
    : /^BOXP-\d{1,6}$/.test(target)
      ? `Tickets/${target}`
      : /^INC-\d{1,6}$/.test(target)
        ? `Incidents/Tickets/${target}`
        : target
  if (!WIKI_EXT.test(rel)) rel += '.md'
  if (/\.pdf$/i.test(rel)) rel = pdfRelative(rel, base)
  const note = obsidianNotePath(obsidianNoteUrl(rel))
  return note
    ? { type: 'note', text: label(noteTitle(note)), url: obsidianNoteUrl(note + comment), path: note + comment }
    : undefined
}
// BOXP-1045: 票の欄とノートのプレビューの埋め込み画像（vault Projects/kohako-home/note-preview-spec.md
// 「埋め込み画像（BOXP-1045）」）。基準のノート（vault 相対パス）から vault の中の候補だけを作り、今の
// vault-image の口で順に試す。vault の外・隠しフォルダー・外部の URL は候補にしない（取りに行かない）。
export type InlineContext = { base?: string; notePreview?: boolean; media?: MediaLoader }
const EMBED_IMAGE = /\.(?:png|jpe?g|gif|webp)$/i
/** F（基準のフォルダー）から見た T を vault 相対に解く。根より上・空・. で始まる部分は undefined。 */
function resolveVault(folder: string, target: string): string | undefined {
  const out: string[] = []
  for (const part of (folder ? `${folder}/${target}` : target).split('/')) {
    if (part === '.') continue
    if (part === '..') {
      if (!out.length) return undefined
      out.pop()
    } else if (!part || part.startsWith('.')) return undefined
    else out.push(part)
  }
  const path = out.join('/')
  // biome-ignore lint/suspicious/noControlCharactersInRegex: vault 相対パスにバックスラッシュと C0 制御文字を含むものを拒否する
  return path && path.length <= 1500 && !/[\\\x00-\x1f\x7f]/.test(path) && EMBED_IMAGE.test(path) ? path : undefined
}
/** 埋め込み画像の候補（vault 相対パス、試す順・重複なし）。仕様「候補のパス」の表。 */
export function embedCandidates(target: string, base: string, kind: 'wiki' | 'md'): string[] {
  const folder = base.includes('/') ? base.slice(0, base.lastIndexOf('/')) : ''
  const raw: [string, string][] = /^\.\.?\//.test(target)
    ? [[folder, target]]
    : kind === 'wiki' && !target.includes('/')
      ? [
          [folder, target],
          [folder, `attachments/${target}`],
          ['', `attachments/${target}`],
          ['', target],
        ]
      : kind === 'wiki'
        ? [
            ['', target],
            [folder, target],
          ]
        : [
            [folder, target],
            ['', target],
          ]
  const out: string[] = []
  for (const [f, t] of raw) {
    const path = resolveVault(f, t)
    if (path && !out.includes(path)) out.push(path)
  }
  return out
}
const vaultImagePath = (path: string) => `/kohako/api/v1/vault-image?path=${encodeURIComponent(path)}`
// BOXP-1485: 資料（ノートのプレビュー）だけ 1 枚 30 MiB まで。票の欄は会話と同じ 5 MiB のまま。
const noteImagePath = (path: string) => `${vaultImagePath(path)}&for=note`
const lastPart = (path: string) => path.slice(path.lastIndexOf('/') + 1)
const unsupported = (target: string): Inline => ({
  type: 'text',
  text: `添付: ${lastPart(target)}（家では表示できない形式）`,
})
function embedImage(
  target: string,
  base: string,
  kind: 'wiki' | 'md',
  alt: string,
  notePreview?: boolean,
  width?: number,
) {
  const urls = embedCandidates(target, base, kind).map(notePreview ? noteImagePath : vaultImagePath)
  if (!urls.length) return undefined
  const image: Inline = { type: 'image', text: alt || lastPart(target), url: urls[0], urls }
  if (width) image.width = width
  return image
}
function wikiEmbed(inner: string, base: string, notePreview?: boolean): Inline {
  const bar = inner.indexOf('|'),
    target = (bar < 0 ? inner : inner.slice(0, bar)).replace(/#.*$/s, '').trim(),
    extra = bar < 0 ? '' : inner.slice(bar + 1).trim(),
    size = /^(\d{1,5})(?:x\d{1,5})?$/.exec(extra),
    written: Inline = { type: 'text', text: `![[${inner}]]` }
  if (!target || /^[A-Za-z][A-Za-z0-9+.-]*:/.test(target)) return written
  if (/\.pdf$/i.test(target)) return wikiNote(inner, base) ?? written
  if (EMBED_IMAGE.test(target))
    return (
      embedImage(target, base, 'wiki', size ? '' : extra, notePreview, size ? Number(size[1]) : undefined) ?? written
    )
  if (!WIKI_EXT.test(target) || /\.md$/i.test(target)) return wikiNote(inner) ?? written
  return unsupported(target)
}
function markdownEmbed(alt: string, raw: string, base: string, notePreview?: boolean): Inline | undefined {
  if (/^[A-Za-z][A-Za-z0-9+.-]*:/.test(raw)) return undefined
  let target: string
  try {
    target = decodeURIComponent(raw)
  } catch {
    return undefined
  }
  if (/\.pdf$/i.test(target)) {
    const path = pdfLink(raw, base)
    return path ? { type: 'note', path, text: alt || lastPart(path), url: obsidianNoteUrl(path) } : unsupported(target)
  }
  if (EMBED_IMAGE.test(target)) return embedImage(target, base, 'md', alt, notePreview)
  return WIKI_EXT.test(target) && !/\.md$/i.test(target) ? unsupported(target) : undefined
}
function pdfRelative(path: string, base?: string) {
  return base?.includes('/') && !path.includes('/') ? base.slice(0, base.lastIndexOf('/') + 1) + path : path
}
function pdfLink(url: string, base?: string) {
  try {
    const path = decodeURIComponent(url)
    if (!/\.pdf$/i.test(path) || /^[a-z][a-z0-9+.-]*:/i.test(path)) return undefined
    return obsidianNotePath(obsidianNoteUrl(pdfRelative(path, base)))
  } catch {
    return undefined
  }
}
function uriNote(path: string, alias: string, preview?: boolean): Inline {
  const hash = preview ? path.indexOf('#') : -1
  const file = hash < 0 ? path : path.slice(0, hash)
  const heading = hash < 0 ? '' : path.slice(hash + 1)
  const comment = /^C-[1-9]\d*$/.test(heading)
  const name = noteTitle(file)
  const text = alias || (heading && !comment ? [name, heading].filter(Boolean).join(' › ') : name)
  if (preview && (!file.includes('/') || file.endsWith('/') || /^[a-z][a-z0-9+.-]*:/i.test(file)))
    return { type: 'text', text: text || 'ノート' }
  const target = comment ? path : file
  return { type: 'note', text, url: obsidianNoteUrl(target), path: target }
}
export function parseInline(src: string, ctx: InlineContext = {}): Inline[] {
  const result: Inline[] = [],
    standard =
      /(!?)\[([^\]]*)\]\(([^\s)]+)\)|obsidian:\/\/open\/?\?[A-Za-z0-9\-._~%&=/+!$'()*,;:@]*[A-Za-z0-9\-_~%=+]|https:\/\/[A-Za-z0-9\-._~:/?#@!$&'*+,;=%]*[A-Za-z0-9\-_~/#=&%+]|\/home\/boxp\/Documents\/obsidian-headless\/BOXP\/[^\n`'"<>「」『』、。，［］[\]{}|\\;]+?\.(?:[mM][dD]|[pP][dD][fF])(?![A-Za-z0-9_])|(?<![A-Za-z0-9_/.-])Incidents\/(?:Tickets\/INC-\d{1,6}(?:\.md)?|Incident Board(?:\.md)?)(?![A-Za-z0-9_/-]|\.[A-Za-z0-9])|(?<![A-Za-z0-9_/.-])(?:Tickets|Projects|Boards|Incidents|Infrastructure)\/[^\s`'"<>()（）「」『』、。，．［］[\]{}|\\;]+\.(?:md|[pP][dD][fF])(?![A-Za-z0-9_])|(?<![A-Za-z0-9_/.-])(?:BOXP|INC)-\d{1,6}(?![A-Za-z0-9_-])|`([^`]+)`|\*\*([^*]+)\*\*|~~([^~]+)~~|\*([^*\s][^*]*)\*|(?<![A-Za-z0-9])_([^_]+)_(?![A-Za-z0-9])|(?:(?<=(!))|)\[\[([^[\]\n]*)\]\]/g
  // 日本語や未知のパラメーターを途中で切って、別の有効な URI として扱わない。
  const re = ctx.notePreview
    ? new RegExp(`${/obsidian:\/\/open\/?\?[^\s`'"<>「」『』、。，（）[\]|]+/.source}|${standard.source}`, 'g')
    : standard
  let pos = 0
  for (let m = re.exec(src); m; m = re.exec(src)) {
    // BOXP-1045: 基準のノートがある所（票の欄・プレビュー）だけ、直前の ! と合わせて埋め込みとして読む。
    const embed =
      m[10] !== undefined && m[9] && ctx.base && m.index > pos ? wikiEmbed(m[10], ctx.base, ctx.notePreview) : undefined
    const before = embed ? m.index - 1 : m.index
    if (before > pos) result.push({ type: 'text', text: src.slice(pos, before) })
    if (embed) result.push(embed)
    else if (m[10] !== undefined) {
      const note = wikiNote(m[10], ctx.base, ctx.notePreview)
      result.push(note ?? { type: 'text', text: ctx.notePreview ? m[10].split('|')[1]?.trim() || 'ノート' : m[0] })
    } else if (m[2] !== undefined) {
      const local = m[1] && ctx.base ? markdownEmbed(m[2], m[3], ctx.base, ctx.notePreview) : undefined
      if (local) {
        result.push(local)
        pos = re.lastIndex
        continue
      }
      const image = m[1] && vaultImageUrl(m[3]),
        label = m[1] ? `画像: ${m[2]}` : m[2],
        note = !m[1] ? (obsidianNotePath(m[3]) ?? pdfLink(m[3], ctx.base)) : undefined,
        url = safeUrl(m[3])
      result.push(
        image
          ? { type: 'image', text: m[2], url: image }
          : note
            ? uriNote(note, m[2], ctx.notePreview)
            : url
              ? { type: 'link', text: label, url }
              : { type: 'text', text: label },
      )
    } else if (m[0].startsWith('obsidian:')) {
      const note = obsidianNotePath(m[0])
      result.push(note ? uriNote(note, '', ctx.notePreview) : { type: 'text', text: ctx.notePreview ? 'ノート' : m[0] })
    } else if (m[0].startsWith('https://')) {
      const url = safeUrl(m[0])
      result.push(url ? { type: 'link', text: m[0], url } : { type: 'text', text: m[0] })
    } else if (m[4] !== undefined) {
      const content = m[4].trim(),
        rel = content.startsWith(VAULT_ROOT)
          ? content.slice(VAULT_ROOT.length)
          : VAULT_DIRS.test(content)
            ? content
            : /^BOXP-\d{1,6}$/.test(content)
              ? `Tickets/${content}.md`
              : undefined,
        note = rel && /\.(?:md|pdf)$/i.test(rel) ? obsidianNotePath(obsidianNoteUrl(rel)) : undefined
      result.push(
        note
          ? { type: 'note', text: noteTitle(note), url: obsidianNoteUrl(note), path: note }
          : { type: 'code', text: m[4] },
      )
    } else if (m[0].startsWith(VAULT_ROOT)) {
      const path = m[0].slice(VAULT_ROOT.length),
        note = obsidianNotePath(obsidianNoteUrl(path))
      result.push(
        note
          ? { type: 'note', text: noteTitle(note), url: obsidianNoteUrl(note), path: note }
          : { type: 'text', text: m[0] },
      )
    } else if (m[0].startsWith('BOXP-') || m[0].startsWith('INC-') || VAULT_DIRS.test(m[0])) {
      const path = m[0].startsWith('BOXP-')
          ? `Tickets/${m[0]}.md`
          : m[0].startsWith('INC-')
            ? `Incidents/Tickets/${m[0]}.md`
            : /^Incidents\/(?:Tickets\/INC-\d{1,6}|Incident Board)$/.test(m[0])
              ? `${m[0]}.md`
              : m[0],
        note = obsidianNotePath(obsidianNoteUrl(path))
      result.push(
        note
          ? { type: 'note', text: noteTitle(note), url: obsidianNoteUrl(note), path: note }
          : { type: 'text', text: m[0] },
      )
    } else {
      const text = m[5] ?? m[6] ?? m[7] ?? m[8],
        children = parseInline(text, ctx.notePreview ? ctx : {}).map((c) =>
          c.type === 'link' || c.type === 'note' || c.type === 'text' ? c : { type: 'text' as const, text: c.text },
        )
      result.push({
        type: m[5] ? 'bold' : m[6] ? 'strike' : 'italic',
        ...(ctx.notePreview || children.some((c) => c.type === 'link' || c.type === 'note')
          ? { text: children.map((c) => c.text).join(''), children }
          : { text }),
      })
    }
    pos = re.lastIndex
  }
  if (pos < src.length) result.push({ type: 'text', text: src.slice(pos) })
  return result
}
// BOXP-1017 段 2: プレビューだけ、`|` の行が続き 2 行目が区切り行の時に表にする（note-preview-spec「本文」）。
const TABLE_SEP = /^\s*\|?\s*:?-+:?\s*(?:\|\s*:?-+:?\s*)*\|?\s*$/
const tableRow = (s: string, notePreview?: boolean) =>
  s
    .trim()
    .replace(/^\|/, '')
    .replace(/\|$/, '')
    .split(notePreview ? /(?<!\\)\|/ : '|')
    .map((c) => (notePreview ? c.trim().replaceAll('\\|', '|') : c.trim()))
const tableStart = (lines: string[], i: number) =>
  /^\s*\|/.test(lines[i]) && i + 1 < lines.length && lines[i + 1].includes('-') && TABLE_SEP.test(lines[i + 1])
export type MarkdownOptions = { preview?: boolean } & InlineContext
export function parseMarkdown(src: string, opts: MarkdownOptions = {}): Block[] {
  const lines = src.replace(/\r\n?/g, '\n').split('\n'),
    blocks: Block[] = []
  let i = 0
  const special = (s: string, at: number) =>
    /^(?:\s*```|#{1,6}\s|\s*(?:[-*+]\s|\d+\.\s)|\s*>|\s*---\s*$)/.test(s) || (!!opts.preview && tableStart(lines, at))
  while (i < lines.length) {
    const s = lines[i]
    if (!s.trim()) {
      i++
      continue
    }
    if (opts.preview && tableStart(lines, i)) {
      const rows = [tableRow(s, opts.notePreview)]
      i += 2
      while (i < lines.length && /^\s*\|/.test(lines[i])) rows.push(tableRow(lines[i++], opts.notePreview))
      blocks.push({ type: 'table', rows })
      continue
    }
    if (/^\s*```/.test(s)) {
      const code: string[] = [],
        lang = s.trim().slice(3).trim().toLowerCase()
      i++
      while (i < lines.length && !/^\s*```/.test(lines[i])) code.push(lines[i++])
      if (i < lines.length) i++
      blocks.push({ type: 'code', text: code.join('\n'), ...(lang === 'mermaid' ? { lang } : {}) })
      continue
    }
    if (/^\s*---\s*$/.test(s)) {
      blocks.push({ type: 'rule' })
      i++
      continue
    }
    const heading = /^(#{1,6})\s+(.+)$/.exec(s)
    if (heading) {
      blocks.push({
        type: 'heading',
        level: heading[1].length,
        text: heading[2],
        inline: parseInline(heading[2], opts),
      })
      i++
      continue
    }
    const list = /^\s*([-*+]|\d+\.)\s+(.+)$/.exec(s)
    if (list) {
      const ordered = /\d/.test(list[1]),
        items: string[] = [],
        indents: number[] = []
      while (i < lines.length) {
        const m = /^\s*([-*+]|\d+\.)\s+(.+)$/.exec(lines[i])
        if (!m || /\d/.test(m[1]) !== ordered) break
        items.push(m[2])
        indents.push(must(/^\s*/.exec(lines[i]))[0].length)
        i++
      }
      blocks.push({ type: 'list', ordered, items, indents })
      continue
    }
    if (/^\s*>/.test(s)) {
      const q: string[] = []
      while (i < lines.length && /^\s*>/.test(lines[i])) q.push(lines[i++].replace(/^\s*>\s?/, ''))
      const text = q.join('\n')
      blocks.push({ type: 'quote', text, inline: parseInline(text, opts) })
      continue
    }
    const p = [s]
    i++
    while (i < lines.length && lines[i].trim() && !special(lines[i], i)) p.push(lines[i++])
    const text = p.join('\n')
    const figure = opts.notePreview && opts.base ? parseFigure(text) : undefined
    if (figure) {
      blocks.push({ type: 'figure', text, figure })
      continue
    }
    blocks.push({ type: 'paragraph', text, inline: parseInline(text, opts) })
  }
  return blocks
}
export function renderMarkdown(src: string, doc: Document = document, opts: MarkdownOptions = {}): DocumentFragment {
  const fragment = doc.createDocumentFragment()
  const inline = (parent: HTMLElement, nodes: Inline[]) => {
    for (const n of nodes) {
      if (n.type === 'image' && n.url) {
        const wrap = doc.createElement('span'),
          image = doc.createElement('img'),
          link = doc.createElement('a')
        // BOXP-1485: 資料では大きさが分かるまで仮の高さを取り、遅延読み込みが全部を一度に取りに行かないようにする。
        const settled = () => {
          wrap.className = 'vault-image'
        }
        settled()
        if (opts.notePreview) {
          wrap.className = 'vault-image np-image-wait'
          image.decoding = 'async'
          image.addEventListener('load', settled)
        }
        image.alt = n.text
        image.loading = 'lazy'
        image.referrerPolicy = 'no-referrer'
        if (n.width) image.width = n.width
        link.target = '_blank'
        link.rel = 'noopener noreferrer'
        link.append(image)
        // BOXP-1045: 候補を前から順に試し、全部出せなかった時だけ理由を出す（案内は 1 回だけ）。
        const urls = n.urls?.length ? n.urls : [n.url]
        const attempt = (index: number) => {
          image.src = urls[index]
          link.href = urls[index]
          image.addEventListener(
            'error',
            () => {
              if (index + 1 < urls.length) return attempt(index + 1)
              if (opts.media && n.urls?.length) return void fromMedia(0)
              image.hidden = true
              settled()
              const error = doc.createElement('span')
              error.textContent = `画像を表示できません（${n.text || '添付画像'}）。ファイルの移動・削除、対応形式、認証を確認してください。`
              wrap.append(error)
            },
            { once: true },
          )
        }
        // BOXP-1441: vault に無い画像は、同じ場所を素材置き場で探す。
        const fromMedia = async (index: number) => {
          const loader = must(opts.media),
            paths = urls.map((url) => must(new URLSearchParams(url.slice(url.indexOf('?'))).get('path')))
          image.hidden = true
          try {
            const url = await loader.load(paths[index])
            image.addEventListener(
              'error',
              () => {
                image.hidden = true
                settled()
                wrap.append(mediaNotice(doc, lastPart(paths[index]), new MediaError(UNSHOWABLE)))
              },
              { once: true },
            )
            image.src = url
            link.href = url
            image.hidden = false
          } catch (e) {
            const error = e as MediaError
            if (!error.retry && index + 1 < paths.length) return fromMedia(index + 1)
            settled()
            const shown = error.missing ? new MediaError(IMAGE_MISSING) : error
            wrap.append(mediaNotice(doc, lastPart(paths[index]), shown, () => void fromMedia(index)))
          }
        }
        attempt(0)
        wrap.append(link)
        parent.append(wrap)
        continue
      }
      // 本文ではアプリや GitHub にフォールバックしない。短名から vault 直下を推測しない。
      if (opts.notePreview && n.type === 'note' && n.path) {
        const home = n.path.includes('/') ? usableTarget(n.path) : undefined
        const link = home ? doc.createElement('a') : undefined
        if (link && home) {
          link.className = home.startsWith('#note/') ? 'home-link home-note' : 'home-link home-ticket'
          link.href = home
          link.referrerPolicy = 'no-referrer'
        }
        const node = link ?? doc.createElement('span')
        node.textContent = n.text
        parent.append(node)
        continue
      }
      const note = n.type === 'note' && n.url && n.path ? noteLinkElement(doc, n.path, n.text) : undefined
      if (note) {
        parent.append(note)
        continue
      }
      const tag =
          n.type === 'link'
            ? 'a'
            : n.type === 'code'
              ? 'code'
              : n.type === 'bold'
                ? 'strong'
                : n.type === 'italic'
                  ? 'em'
                  : n.type === 'strike'
                    ? 'del'
                    : 'span',
        node = doc.createElement(tag)
      if (n.type === 'link' && n.url) {
        const a = node as HTMLAnchorElement
        a.href = n.url
        a.target = '_blank'
        a.rel = 'noopener noreferrer'
        a.referrerPolicy = 'no-referrer'
      }
      if (n.children) {
        inline(node, n.children)
        parent.append(node)
        continue
      }
      const parts = n.text.split('\n')
      parts.forEach((part, index) => {
        if (index) node.append(doc.createElement('br'))
        const text = doc.createElement('span')
        text.textContent = part
        node.append(text)
      })
      parent.append(node)
    }
  }
  // BOXP-1441: figure の 1 点。画像は今の埋め込みと同じ順、動画・音声は素材置き場だけ。自動では再生しない。
  const figureMedia = (parent: HTMLElement, item: FigureMedia) => {
    const base = must(opts.base),
      path = mediaPath(item.src, base, item.tag),
      name = lastPart(item.src) || item.tag
    if (!path) {
      parent.append(mediaNotice(doc, name, new MediaError(UNREACHABLE)))
      return
    }
    if (item.tag === 'img') {
      const image = embedImage(decodeURIComponent(item.src), base, 'md', item.alt, opts.notePreview)
      if (image) inline(parent, [image])
      return
    }
    const player = doc.createElement(item.tag)
    player.controls = true
    player.preload = 'metadata'
    player.muted = item.muted
    player.loop = item.loop
    if (item.alt) player.setAttribute('aria-label', item.alt)
    if (player.tagName === 'VIDEO') player.setAttribute('playsinline', '')
    const load = async () => {
      player.hidden = false
      try {
        const url = await must(opts.media).load(path)
        player.addEventListener(
          'error',
          () => {
            player.hidden = true
            player.after(mediaNotice(doc, name, new MediaError(UNPLAYABLE)))
          },
          { once: true },
        )
        player.src = url
      } catch (e) {
        player.hidden = true
        player.after(mediaNotice(doc, name, e as MediaError, () => void load()))
      }
    }
    parent.append(player)
    opts.media?.near(player, () => void load())
  }
  for (const block of parseMarkdown(src, opts)) {
    if (block.type === 'figure' && block.figure) {
      const figure = doc.createElement('figure')
      figure.className = 'np-figure'
      // コメントの位置と指紋は、文字で出していた時と同じ元の文から作る（note-preview-spec「変えないもの」）。
      figure.dataset.source = parseInline(block.text ?? '', opts)
        .map((n) => (n.type === 'image' ? '' : n.text.replaceAll('\n', '')))
        .join('')
      for (const item of block.figure.media) figureMedia(figure, item)
      if (block.figure.caption) {
        const caption = doc.createElement('figcaption')
        caption.textContent = block.figure.caption
        figure.append(caption)
      }
      fragment.append(figure)
      continue
    }
    if (block.type === 'rule') {
      fragment.append(doc.createElement('hr'))
      continue
    }
    if (block.type === 'table') {
      // 表は表の中だけ横に送る（.md-table が送りの枠）。
      const wrap = doc.createElement('div'),
        table = doc.createElement('table'),
        head = doc.createElement('thead'),
        body = doc.createElement('tbody')
      wrap.className = 'md-table'
      ;(block.rows ?? []).forEach((cells, r) => {
        const tr = doc.createElement('tr')
        for (const cell of cells) {
          const td = doc.createElement(r ? 'td' : 'th')
          inline(td, parseInline(cell, opts))
          tr.append(td)
        }
        ;(r ? body : head).append(tr)
      })
      table.append(head, body)
      wrap.append(table)
      fragment.append(wrap)
      continue
    }
    const tag =
        block.type === 'heading'
          ? `h${Math.min(6, (block.level ?? 1) + 2)}`
          : block.type === 'list'
            ? block.ordered
              ? 'ol'
              : 'ul'
            : block.type === 'quote'
              ? 'blockquote'
              : block.type === 'code'
                ? 'pre'
                : 'p',
      node = doc.createElement(tag)
    if (block.type === 'code') {
      const code = doc.createElement('code')
      code.textContent = block.text ?? ''
      if (opts.notePreview && block.lang === 'mermaid') node.className = 'np-diagram'
      node.append(code)
    } else if (block.type === 'list') {
      let last: HTMLLIElement | undefined, nested: HTMLOListElement | HTMLUListElement | undefined
      ;(block.items ?? []).forEach((item, index) => {
        const li = doc.createElement('li'),
          check = opts.preview ? /^\[([ xX])\]\s+(.*)$/s.exec(item) : null
        // プレビューのチェックボックスは印付きの文字だけ（押せない）。
        inline(
          li,
          check
            ? [{ type: 'text', text: check[1] === ' ' ? '☐ ' : '☑ ' }, ...parseInline(check[2], opts)]
            : parseInline(item, opts),
        )
        if ((block.indents?.[index] ?? 0) > (block.indents?.[0] ?? 0) && last) {
          if (!nested) {
            nested = doc.createElement(block.ordered ? 'ol' : 'ul')
            last.append(nested)
          }
          nested.append(li)
        } else {
          node.append(li)
          last = li
          nested = undefined
        }
      })
    } else inline(node, block.inline ?? [])
    fragment.append(node)
  }
  return fragment
}
export function plainText(src: string): string {
  return parseMarkdown(src)
    .map((b) =>
      b.type === 'rule'
        ? ''
        : b.type === 'code'
          ? (b.text ?? '')
          : b.type === 'list'
            ? (b.items ?? [])
                .map((s) =>
                  parseInline(s)
                    .map((n) => n.text)
                    .join(''),
                )
                .join('\n')
            : (b.inline ?? []).map((n) => n.text).join(''),
    )
    .filter(Boolean)
    .join('\n')
}
