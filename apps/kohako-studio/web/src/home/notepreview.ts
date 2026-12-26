import { reviews } from './review'
import { attachJumpEnds } from './jumpends'
import { LinkNav } from './linknav'
import { noteHash, obsidianNoteUrl, parseMarkdown, renderMarkdown, setNoteHome, refreshNoteLinks } from './markdown'
import { drawDiagrams } from './diagram'
import { noteMedia } from './notemedia'
import { attachPreviewWide } from './previewWide'
import { downloadPreview, markdownFile, previewFile, type PreviewFile } from './previewDownload'

/**
 * BOXP-1017 段 2: vault の通常ノートを家の中で読むだけのプレビュー。
 * 現行仕様: vault Projects/kohako-home/note-preview-spec.md「家の画面（プレビュー）」。
 * パスはページの URL の `#` の後だけに置き、BFF へは POST の本文で渡す（URL に載せない）。
 * 本文は端末に保存しない（閉じたら面の中身を消す）。
 */

export type NoteDoc = { path: string; title: string; text: string; version: string; originalBase64?: string }
export type PreviewView =
  { kind: 'ok'; note: NoteDoc; fetchedAt: number } | { kind: 'error'; message: string; hint?: string; retry: boolean }

/** 先頭の frontmatter をプロパティにして本文から外す。閉じる --- が無ければ frontmatter ではない。 */
export function splitFrontmatter(text: string): { props: [string, string][]; body: string } {
  const m = /^---\r?\n([\s\S]*?)\r?\n---(?:\r?\n|$)/.exec(text)
  if (!m) return { props: [], body: text }
  const props: [string, string][] = []
  for (const line of m[1].split(/\r?\n/)) {
    if (!line.trim()) continue
    const kv = /^([^\s:][^:]*):(?:\s+(.*))?$/.exec(line)
    if (kv) props.push([kv[1].trim(), (kv[2] ?? '').trim()])
    else if (props.length) {
      const last = props[props.length - 1],
        v = line.trim().replace(/^-\s+/, '')
      last[1] = last[1] ? `${last[1]}, ${v}` : v
    }
  }
  return { props, body: text.slice(m[0].length) }
}

/** 目次（見出しが 2 つ以上ある時だけ）。 */
export function tocEntries(body: string): { level: number; text: string }[] {
  const hs = parseMarkdown(body)
    .filter((b) => b.type === 'heading')
    .map((b) => ({ level: b.level ?? 1, text: b.text ?? '' }))
  return hs.length >= 2 ? hs : []
}

/** 確認の表示（秒・分・時間）。 */
export function noteFresh(ageMs: number): string {
  if (ageMs < 5000) return 'たった今確認'
  if (ageMs < 60000) return `確認 ${Math.floor(ageMs / 1000)} 秒前`
  if (ageMs < 3600000) return `確認 ${Math.floor(ageMs / 60000)} 分前`
  return `確認 ${Math.floor(ageMs / 3600000)} 時間前`
}

const UNAVAILABLE: PreviewView = { kind: 'error', message: 'ノートを取得できませんでした', retry: true }
/** BFF の応答から面に出すもの。 */
export function previewView(status: number, data: Record<string, unknown> | null): PreviewView {
  if (status === 404)
    return {
      kind: 'error',
      message: 'ノートが見つかりませんでした',
      hint: '名前だけで書かれたリンクは、Obsidian が vault の中から探して開ける場合があります',
      retry: false,
    }
  if (status === 413) return { kind: 'error', message: '大きいノートのため家では表示できません', retry: false }
  if (status === 400) return { kind: 'error', message: 'このノートは家では開けません', retry: false }
  if (status === 401 || status === 403)
    return { kind: 'error', message: 'Cloudflare Access でログインし直してください。', retry: false }
  if (status !== 200 || data?.state !== 'ok') return UNAVAILABLE
  const n = data.note as Record<string, unknown> | undefined
  if (!n || !['path', 'title', 'text', 'version'].every((k) => typeof n[k] === 'string')) return UNAVAILABLE
  const at = typeof data.fetchedAt === 'string' ? Date.parse(data.fetchedAt) : Number.NaN
  return {
    kind: 'ok',
    note: {
      path: n.path as string,
      title: n.title as string,
      text: n.text as string,
      version: n.version as string,
      ...(typeof n.originalBase64 === 'string' ? { originalBase64: n.originalBase64 } : {}),
    },
    fetchedAt: Number.isNaN(at) ? Date.now() : at,
  }
}

type Call = (path: string, init?: RequestInit) => Promise<{ status: number; data: Record<string, unknown> | null }>

/** 面を動かす。戻り方は盤の票と同じ LinkNav（リンクから開いた時だけ積み、× は積んだ分を全部戻る）。 */
export function initNotePreview(opts: {
  call: Call
  onRead?: (path: string) => void
  onEnabled?: (scope: 'owner' | 'fixture' | undefined) => void
  /** BOXP-1046: ノートが替わった・読めた・閉じた時に知らせる（相談の欄が付いていく）。 */
  onNote?: (path: string | undefined) => void
  /** BOXP-1046: Esc で先に閉じるもの（相談の欄）があれば閉じて true。 */
  beforeEscape?: () => boolean
  /** BOXP-1046: 相談が使えるか（notes/status の chat）。 */
  onChat?: (on: boolean) => void
}) {
  const el = (id: string) => document.getElementById(id) as HTMLElement
  const panel = el('note-preview'),
    backBtn = el('note-preview-back') as HTMLButtonElement,
    obsidianBtn = el('note-preview-obsidian') as HTMLAnchorElement,
    titleEl = el('note-preview-title'),
    pathEl = el('note-preview-path'),
    freshEl = el('note-preview-fresh'),
    tocBtn = el('note-preview-toc-open') as HTMLButtonElement,
    tocList = el('note-preview-toc'),
    reloadBtn = el('note-preview-reload') as HTMLButtonElement,
    downloadBtn = el('note-preview-download') as HTMLButtonElement,
    body = el('note-preview-body')
  attachPreviewWide(el('note-preview-wide') as HTMLButtonElement, panel, body, 'preview-wide')
  // BOXP-1207: 長い本文の先頭・末尾へ移るボタン（送る所の兄弟）。
  const jump = attachJumpEnds(body, el('note-preview-jump') as HTMLButtonElement)
  const nav = new LinkNav(history)
  let review: ReturnType<typeof reviews> | undefined
  let pdf: AbortController | undefined
  /** BOXP-1441: 表示中の本文の図・動画・音声。描き直し・切替・閉じるで取得をやめ、写しを捨てる。 */
  let assets: AbortController | undefined
  let downloadable: PreviewFile | undefined
  function setDownload(file?: PreviewFile) {
    downloadable = file
    downloadBtn.hidden = !file
  }
  let openPath: string | undefined,
    seq = 0,
    shown: { version: string; fetchedAt: number; bytes: number; text: string } | null = null,
    tick = 0,
    returnFocus: HTMLElement | null = null

  const place = () => {
    const top = document.querySelector('.top')?.getBoundingClientRect().bottom ?? 56
    document.documentElement.style.setProperty('--board-top', `${Math.round(top + 8)}px`)
  }
  function head() {
    const back = nav.backText()
    backBtn.hidden = !back
    backBtn.textContent = back ?? ''
  }
  function freshUpdate() {
    freshEl.textContent = shown ? noteFresh(Math.max(0, Date.now() - shown.fetchedAt)) : ''
  }
  function message(v: Extract<PreviewView, { kind: 'error' }>) {
    const box = document.createElement('div')
    box.className = 'np-error'
    box.setAttribute('role', 'alert')
    const p = document.createElement('p')
    p.textContent = v.message
    box.append(p)
    if (v.hint) {
      const h = document.createElement('p')
      h.className = 'muted'
      h.textContent = v.hint
      box.append(h)
    }
    body.replaceChildren(box)
  }
  function draw(note: NoteDoc) {
    assets?.abort()
    assets = new AbortController()
    const media = noteMedia(assets.signal)
    const { props, body: text } = splitFrontmatter(note.text)
    const frag = document.createDocumentFragment()
    if (props.length) {
      const d = document.createElement('details'),
        s = document.createElement('summary'),
        dl = document.createElement('dl')
      d.className = 'np-props'
      s.textContent = `プロパティ ${props.length} 件`
      for (const [k, v] of props) {
        const dt = document.createElement('dt'),
          dd = document.createElement('dd')
        dt.textContent = k
        dd.textContent = v
        dl.append(dt, dd)
      }
      d.append(s, dl)
      frag.append(d)
    }
    const md = document.createElement('div')
    md.className = 'md np-md'
    md.append(renderMarkdown(text, document, { preview: true, notePreview: true, base: note.path, media }))
    frag.append(md)
    body.replaceChildren(frag)
    drawDiagrams(body, media, assets.signal)
    // 横に送れる表だけに「表は横に送れます →」を出す（送り位置を戻す前に、同じ流れで足す）。
    for (const t of Array.from(body.querySelectorAll<HTMLElement>('.md-table')))
      if (t.scrollWidth > t.clientWidth + 1) {
        const hint = document.createElement('p')
        hint.className = 'np-scroll-hint'
        hint.textContent = '表は横に送れます →'
        t.after(hint)
      }
    const toc = tocEntries(text)
    tocBtn.hidden = toc.length === 0
    tocList.replaceChildren()
    tocList.hidden = true
    tocBtn.setAttribute('aria-expanded', 'false')
    toc.forEach((t, i) => {
      const li = document.createElement('li'),
        b = document.createElement('button')
      b.type = 'button'
      b.textContent = t.text
      b.style.paddingInlineStart = `${(t.level - 1) * 12 + 8}px`
      b.addEventListener('click', () => {
        const h = body.querySelectorAll('.np-md h3,.np-md h4,.np-md h5,.np-md h6')[i] as HTMLElement | undefined
        tocList.hidden = true
        tocBtn.setAttribute('aria-expanded', 'false')
        if (h) body.scrollTop += h.getBoundingClientRect().top - body.getBoundingClientRect().top - 8
      })
      li.append(b)
      tocList.append(li)
    })
  }
  async function load(path: string, scrollTo?: number, again = false) {
    if (again && review && !review.discard()) return
    const mine = ++seq
    pdf?.abort()
    pdf = undefined
    const isImage = /\.(png|jpe?g|gif|webp)$/i.test(path)
    const isPdf = /\.pdf$/i.test(path)
    tocBtn.textContent = isPdf ? 'ページ一覧' : '目次'
    if (!again || isPdf || isImage) {
      assets?.abort()
      setDownload()
      review?.destroy()
      review = undefined
      shown = null
      freshUpdate()
      tocBtn.hidden = true
      tocList.hidden = true
      reloadBtn.hidden = true
      const p = document.createElement('p')
      p.className = 'muted'
      p.textContent = '読み込み中…'
      body.replaceChildren(p)
    }
    if (isPdf || isImage) {
      const controller = new AbortController()
      pdf = controller
      tocList.replaceChildren()
      tocBtn.setAttribute('aria-expanded', 'false')
      const fail = () => {
        if (mine !== seq) return
        controller.abort()
        setDownload()
        review?.destroy()
        review = undefined
        tocBtn.hidden = tocList.hidden = true
        tocList.replaceChildren()
        message({
          kind: 'error',
          message: isImage ? '画像を開けませんでした' : '開けない PDF です（パスワード付き・壊れている）',
          retry: true,
        })
        reloadBtn.hidden = false
      }
      const response = await fetch(isImage ? '/kohako/api/v1/notes/image' : '/kohako/api/v1/notes/pdf', {
        method: 'POST',
        cache: 'no-store',
        redirect: 'manual',
        credentials: 'same-origin',
        headers: { 'content-type': 'application/json', 'X-Kohako-Request': '1' },
        body: JSON.stringify({ path }),
        signal: controller.signal,
      }).catch(() => null)
      if (mine !== seq) return
      if (!response?.ok) {
        const status = response?.type === 'opaqueredirect' ? 401 : response?.status
        const error = previewView(status ?? 0, null)
        if (error.kind === 'error') {
          message({
            ...error,
            message:
              isImage && status === 404
                ? '画像が見つからないか、形式が違うか、5 MiB を超えているため表示できません'
                : error.message.replace('ノート', isImage ? '画像' : 'PDF'),
          })
          reloadBtn.hidden = !error.retry
        }
        return
      }
      try {
        if (isImage) {
          const blob = await response.blob()
          if (mine !== seq) return
          const img = new Image()
          img.alt = titleEl.textContent ?? path
          const url = URL.createObjectURL(blob)
          controller.signal.addEventListener('abort', () => URL.revokeObjectURL(url), { once: true })
          img.src = url
          await img.decode()
          if (mine !== seq) return
          body.replaceChildren(img)
          setDownload(previewFile(path, blob))
          body.scrollTop = scrollTo ?? 0
          reloadBtn.hidden = false
          opts.onRead?.(path)
          return
        }
        const [bytes, { drawPdf }] = await Promise.all([response.arrayBuffer(), import('./pdfpreview')])
        if (mine !== seq) return
        const original = new Blob([bytes], { type: 'application/pdf' })
        const reader = await drawPdf(bytes, body, tocList, tocBtn, controller.signal, fail)
        if (mine !== seq) return
        if (reader && !controller.signal.aborted) {
          setDownload(previewFile(path, original))
          opts.onRead?.(path)
        }
        const version = response.headers.get('x-note-version')
        if (reader && version && !controller.signal.aborted && !/^Reviews\//i.test(path))
          review = reviews(panel, body, path, version, opts.call, reader)
        body.scrollTop = scrollTo ?? 0
        reloadBtn.hidden = false
      } catch {
        fail()
      }
      return
    }
    const r = await opts
      .call('notes', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ path }),
      })
      .catch(() => ({ status: 0, data: null }))
    // 続けて別のノートを開いた・閉じた時は、前の応答で上書きしない。
    if (mine !== seq || openPath !== path) return
    const v = previewView(r.status, r.data)
    if (v.kind === 'error') {
      // 読み直しの失敗では、読めている本文を消さない。
      if (!(again && shown)) {
        shown = null
        message(v)
        tocBtn.hidden = true
      }
      reloadBtn.hidden = !v.retry && !shown
      freshUpdate()
      return
    }
    reloadBtn.hidden = false
    review?.destroy()
    review = undefined
    if (!(again && shown && shown.version === v.note.version)) {
      draw(v.note)
      if (scrollTo !== undefined) body.scrollTop = scrollTo
    }
    shown = {
      version: v.note.version,
      fetchedAt: v.fetchedAt,
      bytes: new TextEncoder().encode(v.note.text).length,
      text: v.note.text,
    }
    setDownload(markdownFile(path, v.note.text, v.note.originalBase64))
    freshUpdate()
    opts.onRead?.(path)
    opts.onNote?.(path)
    if (!/^Reviews\//i.test(path)) review = reviews(panel, body, path, v.note.version, opts.call)
  }
  function show(path: string, scrollTo?: number) {
    head()
    if (path === openPath && !panel.hidden) {
      if (scrollTo !== undefined) body.scrollTop = scrollTo
      review?.focusComment()
      return
    }
    openPath = path
    const name = path.slice(path.lastIndexOf('/') + 1).replace(/\.md$/i, '')
    titleEl.textContent = name
    pathEl.textContent = path
    obsidianBtn.href = obsidianNoteUrl(path)
    obsidianBtn.title = `Obsidianで開く: ${path}`
    if (panel.hidden) {
      returnFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null
      place()
      panel.hidden = false
      document.body.classList.add('note-open')
      window.clearInterval(tick)
      tick = window.setInterval(freshUpdate, 30000)
    }
    opts.onNote?.(/\.md$/i.test(path) ? path : undefined)
    void load(path, scrollTo)
    panel.focus({ preventScroll: true })
  }
  function hide() {
    if (panel.hidden) return
    review?.destroy()
    review = undefined
    seq++
    assets?.abort()
    pdf?.abort()
    pdf = undefined
    openPath = undefined
    shown = null
    setDownload()
    panel.hidden = true
    document.body.classList.remove('note-open')
    window.clearInterval(tick)
    // 本文を画面に残さない。
    body.replaceChildren()
    jump.reset()
    tocList.replaceChildren()
    returnFocus?.focus?.({ preventScroll: true })
    returnFocus = null
    opts.onNote?.(undefined)
  }
  /** `×`・Esc: リンクから開いていたら積んだ分を全部戻る。直接開いた時は面を閉じて部屋へ（`#…` を外す）。 */
  function closeAll() {
    if (review && !review.discard()) return
    review?.destroy()
    review = undefined
    if (nav.closeAll()) return
    history.replaceState(history.state, '', location.pathname + location.search)
    hide()
  }
  const sync = () => {
    const path = noteHash(location.hash)
    if (openPath && openPath !== path && review && !review.discard()) {
      history.pushState(history.state, '', `#note/${encodeURIComponent(openPath)}`)
      return
    }
    if (path) show(path, nav.snapshot()?.pane)
    else hide()
  }
  window.addEventListener('popstate', sync)
  window.addEventListener('hashchange', sync)
  backBtn.addEventListener('click', () => nav.back())
  el('note-preview-close').addEventListener('click', closeAll)
  downloadBtn.addEventListener('click', () => {
    if (downloadable) downloadPreview(downloadable)
  })
  reloadBtn.addEventListener('click', () => {
    if (openPath) void load(openPath, undefined, true)
  })
  tocBtn.addEventListener('click', () => {
    tocList.hidden = !tocList.hidden
    tocBtn.setAttribute('aria-expanded', String(!tocList.hidden))
  })
  panel.addEventListener('keydown', (e) => {
    if (e.key !== 'Escape') return
    e.preventDefault()
    e.stopPropagation()
    if (review?.escape()) return
    if (opts.beforeEscape?.()) return
    if (!tocList.hidden) {
      tocList.hidden = true
      tocBtn.setAttribute('aria-expanded', 'false')
    } else closeAll()
  })
  // ノートが使えるか（設定の有無だけ）。使えると分かった時・使えなくなった時は表示済みのリンクも描き直す。
  const status = async () => {
    const r = await opts.call('notes/status').catch(() => ({ status: 0, data: null }))
    if (setNoteHome(r.status === 200 && r.data?.enabled === true)) refreshNoteLinks(document)
    const scope = r.data?.files
    opts.onEnabled?.(
      r.status === 200 && r.data?.enabled === true && (scope === 'owner' || scope === 'fixture') ? scope : undefined,
    )
    opts.onChat?.(r.status === 200 && r.data?.chat === true)
  }
  void status()
  sync()
  return {
    sync,
    selectFile: (path: string, go: () => void) => {
      if (path === openPath) {
        void load(path, undefined, true)
        return
      }
      if (review && !review.discard()) return
      review?.destroy()
      review = undefined
      go()
    },
    isOpen: () => !panel.hidden,
    scrollTop: () => body.scrollTop,
    focus: () => panel.focus({ preventScroll: true }),
    refreshStatus: status,
    /** BOXP-1046: 読めているノート（パス・版・大きさ・表示中の元の文）。読めていなければ null。 */
    current: () =>
      openPath && shown ? { path: openPath, version: shown.version, bytes: shown.bytes, text: shown.text } : null,
    /** BOXP-1046: 読み直す（失敗しても読めている本文は消さない）。 */
    reload: async () => {
      if (openPath) await load(openPath, undefined, true)
    },
    body,
    panel,
  }
}
export type NotePreview = ReturnType<typeof initNotePreview>
