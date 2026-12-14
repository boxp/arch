import { LinkNav } from './linknav'
import { noteHash } from './markdown'
import { noteFresh, type NotePreview } from './notepreview'
import './files.css'

type Entry = { name: string; kind: 'folder' | 'markdown' | 'image' | 'pdf'; mtimeMs?: number }
type Row = Entry & { path: string; parent: string; level: number; more?: number }
const order = new Intl.Collator('ja', { numeric: true })
const pageSize = 200
// BFF は負の値を返さない。時刻 0 も不明より先に並べる。
function modified({ mtimeMs }: Entry) {
  return typeof mtimeMs === 'number' && Number.isSafeInteger(mtimeMs) && mtimeMs >= 0 ? mtimeMs : -1
}
export function fileRows(
  tree: Map<string, Entry[]>,
  open: Set<string>,
  query: string,
  limits = new Map<string, number>(),
) {
  const q = query.trim().toLowerCase()
  function visit(parent: string, level: number): Row[] {
    const groups: Row[][] = []
    const entries = [...(tree.get(parent) ?? [])].sort((a, b) => {
      const folders = Number(b.kind === 'folder') - Number(a.kind === 'folder')
      if (folders) return folders
      if (a.kind !== 'folder' && b.kind !== 'folder') {
        const delta = modified(b) - modified(a)
        if (delta) return delta
      }
      return order.compare(a.name, b.name)
    })
    for (const entry of entries) {
      const path = parent ? `${parent}/${entry.name}` : entry.name
      const children = open.has(path) && entry.kind === 'folder' ? visit(path, level + 1) : []
      if (!children.length && !entry.name.toLowerCase().includes(q)) continue
      groups.push([{ ...entry, path, parent, level }, ...children])
    }
    const limit = limits.get(parent) ?? pageSize
    const rows = groups.slice(0, limit).flat()
    if (groups.length > limit)
      rows.push({
        kind: 'folder',
        name: '続きの 200 件を出す',
        parent,
        path: `${parent}/`,
        level,
        more: groups.length - limit,
      })
    return rows
  }
  return visit('', 1)
}
export const remember = (paths: string[], path: string) => [path, ...paths.filter((v) => v !== path)].slice(0, 20)
export function fileUrl(path: string) {
  const ticket = /^Tickets\/(BOXP-\d{1,6})\.md$/.exec(path)
  return ticket ? `#board/${ticket[1]}` : `#note/${encodeURIComponent(path)}`
}
const key = 'kohako.files.recent.v1'
function recent(): string[] {
  try {
    const data: unknown = JSON.parse(localStorage.getItem(key) ?? '[]')
    return Array.isArray(data)
      ? data.filter((p) => typeof p === 'string' && noteHash(`#note/${encodeURIComponent(p)}`) === p).slice(0, 20)
      : []
  } catch {
    return []
  }
}

export function initFiles(
  call: (path: string, init?: RequestInit) => Promise<{ status: number; data: Record<string, unknown> | null }>,
  preview: NotePreview,
) {
  const el = (id: string) => document.getElementById(`files-${id}`) as HTMLElement
  const panel = document.getElementById('files') as HTMLElement,
    entry = el('open'),
    list = el('tree'),
    filter = el('filter') as HTMLInputElement
  const tree = new Map<string, Entry[]>(),
    open = new Set<string>(),
    limits = new Map<string, number>(),
    errors = new Map<string, string>(),
    loading = new Set<string>(),
    visited = new Set<string>()
  const nav = new LinkNav(history)
  let scope: 'owner' | 'fixture' | undefined,
    pending: string[] = [],
    generation = 0
  let selected = '',
    checked = 0,
    enabled = false,
    paths: string[] = [],
    origin: HTMLElement | undefined
  const rows = () => Array.from(list.querySelectorAll<HTMLButtonElement>('[role=treeitem]'))
  function place() {
    const rect = list.getBoundingClientRect()
    const top = document.elementFromPoint(rect.left + 10, rect.top + 12)?.closest<HTMLElement>('[role=treeitem]')
    el('place').textContent = top?.dataset.parent?.split('/').join(' / ') || 'BOXP'
  }
  list.addEventListener('scroll', place)
  function select(path: string, b: HTMLElement) {
    preview.selectFile(path, () => {
      origin = b
      selected = path
      nav.file(
        fileUrl(path),
        (resume) => {
          window.addEventListener(
            'popstate',
            () => {
              if (location.hash === '#files') resume()
            },
            { once: true, capture: true },
          )
        },
        () => window.dispatchEvent(new HashChangeEvent('hashchange')),
      )
    })
  }
  function historyRows() {
    const box = el('history')
    box.replaceChildren()
    for (const path of paths) {
      const b = document.createElement('button')
      b.dataset.path = path
      b.textContent = path
      b.onclick = () => select(path, b)
      box.append(b)
    }
    el('clear').hidden = !paths.length
    if (!paths.length) box.textContent = 'まだありません'
  }
  function save(next: string[]) {
    paths = next
    if (scope === 'owner')
      try {
        if (paths.length) localStorage.setItem(key, JSON.stringify(paths))
        else localStorage.removeItem(key)
      } catch {
        /* 保存不可の端末ではページ内だけ */
      }
    historyRows()
  }
  el('clear').onclick = () => save([])
  function mark() {
    const current = noteHash(location.hash)
    for (const b of rows()) {
      const path = b.dataset.path ?? ''
      b.classList.toggle('seen', visited.has(path))
      b.setAttribute('aria-selected', String(path === current))
    }
  }
  function render() {
    const top = list.scrollTop,
      active = document.activeElement,
      focus = list.contains(active) ? (active as HTMLElement).dataset.path : undefined
    const frag = document.createDocumentFragment()
    function status(path: string) {
      const error = errors.get(path)
      if (!error && !loading.has(path)) return
      const msg = document.createElement('div')
      msg.setAttribute('role', 'status')
      msg.textContent = error ?? '読み込み中…'
      if (error) {
        const retry = document.createElement('button')
        retry.textContent = 'もう一度'
        retry.onclick = () => void read(path)
        msg.append(retry)
      }
      frag.append(msg)
    }
    status('')
    for (const row of fileRows(tree, open, filter.value, limits)) {
      const { path, parent, level, kind, name, more } = row
      const folder = kind === 'folder' && !more
      const b = document.createElement('button')
      b.dataset.path = path
      b.dataset.parent = parent
      b.setAttribute('role', 'treeitem')
      b.setAttribute('aria-level', String(level))
      b.style.paddingLeft = `${8 + Math.min(level - 1, 6) * 14}px`
      b.title = name
      const label = document.createElement('span')
      label.textContent = more ? `${name}（残り ${more} 件）` : kind === 'markdown' ? name.replace(/\.md$/i, '') : name
      if (folder) {
        b.setAttribute('aria-expanded', String(open.has(path)))
        b.append(open.has(path) ? '▾' : '▸')
      }
      b.append(label)
      if (kind === 'image' || kind === 'pdf') {
        const tag = document.createElement('small')
        tag.textContent = kind === 'image' ? '画像' : 'PDF'
        b.append(tag)
      }
      b.onclick = () => {
        if (more) {
          limits.set(parent, (limits.get(parent) ?? pageSize) + pageSize)
          render()
          return
        }
        if (!folder) return select(path, b)
        if (open.has(path)) open.delete(path)
        else {
          open.add(path)
          if (!tree.has(path)) void read(path)
        }
        render()
      }
      frag.append(b)
      if (folder && open.has(path)) status(path)
    }
    if (!frag.childNodes.length) frag.append('該当する資料はありません')
    list.replaceChildren(frag)
    list.scrollTop = top
    mark()
    if (focus)
      rows()
        .find((b) => b.dataset.path === focus)
        ?.focus({ preventScroll: true })
    requestAnimationFrame(place)
  }
  function fresh() {
    el('fresh').textContent = checked ? noteFresh(Date.now() - checked) : ''
  }
  async function read(path: string) {
    if (loading.has(path)) return
    const mine = generation
    loading.add(path)
    errors.delete(path)
    render()
    const r = await call('notes/files', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ path }),
    }).catch(() => ({ status: 0, data: null }))
    if (mine !== generation) return
    loading.delete(path)
    if (r.status === 200 && Array.isArray(r.data?.entries)) {
      tree.set(path, r.data.entries)
      checked = Date.now()
      fresh()
    } else {
      tree.delete(path)
      errors.set(
        path,
        r.status === 401 || r.status === 403
          ? 'Cloudflare Access でログインし直してください。'
          : r.status === 413
            ? '件数が多すぎます'
            : '取得できませんでした',
      )
    }
    render()
  }
  list.onkeydown = (e) => {
    const buttons = rows(),
      i = buttons.indexOf(document.activeElement as HTMLButtonElement),
      b = buttons[i]
    if (!b) return
    const expanded = b.getAttribute('aria-expanded')
    const parent = b.dataset.parent
    let target: HTMLElement | undefined
    if (e.key === 'ArrowDown') target = buttons[i + 1]
    else if (e.key === 'ArrowUp') target = buttons[i - 1]
    else if (e.key === 'ArrowRight') {
      if (expanded === 'false') b.click()
      else if (expanded === 'true' && buttons[i + 1]?.dataset.parent === b.dataset.path) target = buttons[i + 1]
    } else if (e.key === 'ArrowLeft') {
      if (expanded === 'true') b.click()
      else target = buttons.find((v) => v.dataset.path === parent)
    } else return
    e.preventDefault()
    target?.focus()
  }
  filter.oninput = () => {
    limits.clear()
    render()
  }
  el('fold').onclick = () => {
    open.clear()
    render()
  }
  el('reload').onclick = () => {
    const expanded = [...open].filter((path) => {
      let parent = path
      while (parent.includes('/')) {
        parent = parent.slice(0, parent.lastIndexOf('/'))
        if (!open.has(parent)) return false
      }
      return true
    })
    void read('')
    for (const path of expanded) void read(path)
  }
  function sync() {
    const root = location.hash === '#files'
    const visible = enabled && (root || (history.state?.files && !!noteHash(location.hash)))
    const opening = panel.hidden && visible
    panel.hidden = !visible
    entry.setAttribute('aria-expanded', String(!!visible))
    if (!visible) return
    if (opening) {
      document.documentElement.style.setProperty(
        '--board-top',
        `${Math.round(document.querySelector('.top')?.getBoundingClientRect().bottom ?? 56) + 8}px`,
      )
      if (!tree.has('')) void read('')
      if (root) filter.focus()
    }
    mark()
    if (root && selected) {
      const target = origin?.isConnected
        ? origin
        : [...rows(), ...el('history').querySelectorAll<HTMLElement>('button')].find((b) => b.dataset.path === selected)
      const row = target ?? filter
      row.focus({ preventScroll: true })
      // 初回の履歴復帰でブラウザーが popstate 後にフォーカスを外す場合がある。
      requestAnimationFrame(() => {
        if (location.hash === '#files' && document.activeElement === document.body && row.isConnected)
          row.focus({ preventScroll: true })
      })
      selected = ''
    }
  }
  function toggle() {
    if (preview.isOpen() || nav.depth()) {
      nav.closeAll()
      return
    }
    const closing = !panel.hidden
    history.replaceState(null, '', closing ? location.pathname + location.search : '#files')
    if (!closing) {
      visited.clear()
      for (const id of ['inbox', 'history', 'settings']) {
        const drawer = document.getElementById(id)
        if (drawer) drawer.hidden = true
      }
    }
    window.dispatchEvent(new HashChangeEvent('hashchange'))
    if (closing) entry.focus()
  }
  entry.onclick = el('close').onclick = toggle
  panel.onkeydown = (e) => {
    if (e.key === 'Escape') {
      e.stopPropagation()
      toggle()
    }
  }
  document.getElementById('board-open')?.addEventListener('click', sync)
  window.addEventListener('resize', () => {
    if (!panel.hidden)
      document.documentElement.style.setProperty(
        '--board-top',
        `${Math.round(document.querySelector('.top')?.getBoundingClientRect().bottom ?? 56) + 8}px`,
      )
  })
  window.addEventListener('hashchange', sync)
  window.addEventListener('popstate', sync)
  window.setInterval(fresh, 30000)
  return {
    enable(value: typeof scope) {
      if (scope !== value) {
        generation++
        tree.clear()
        loading.clear()
        errors.clear()
        visited.clear()
        open.clear()
        limits.clear()
        filter.value = ''
        list.replaceChildren()
        selected = ''
        origin = undefined
        scope = value
        paths = scope === 'owner' ? recent() : []
        historyRows()
      }
      enabled = !!scope
      entry.hidden = !enabled
      if (enabled && pending.length) save([...new Set([...pending, ...paths])].slice(0, 20))
      pending = []
      sync()
    },
    read(path: string) {
      if (!enabled) {
        pending = remember(pending, path)
        return
      }
      visited.add(path)
      save(remember(paths, path))
      mark()
    },
  }
}
