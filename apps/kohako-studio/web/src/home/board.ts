import { must } from '../must'
import { noteLinkElement, renderMarkdown } from './markdown'

/**
 * BOXP-982 段 1: 家の盤（閲覧のみ）。
 * 現行仕様: vault Projects/kohako-home/kanban-board-spec.md。画面は BOXP-973、文言は BOXP-974（W 番号）。
 * 盤は BFF が vault の Markdown をファイルのとおりに解析したものを読むだけで、家は盤を保存も書き換えもしない。
 */

export type BoardTicket = {
  type: 'ticket'
  id: string
  title: string
  priority: string | null
  assignee: string | null
  repos: string[]
  wait: { until?: string; tickets?: string[]; text?: string } | null
  doneAt: string | null
  duplicate: boolean
  done: boolean
  line: string
  lineNo: number
}
export type BoardItem =
  | BoardTicket
  | { type: 'text'; text: string; done: boolean; line: string; lineNo: number }
  | { type: 'unreadable'; line: string; lineNo: number }
export type BoardColumn = {
  name: string
  kind: 'rules' | 'lane' | 'archive' | 'unknown'
  count: number
  items: BoardItem[]
}
export type Board = { version: string; blocked: number; columns: BoardColumn[] }
export type Filter = 'all' | 'mine' | 'ai'

/** 本人の担当名（vault の決まり）。 */
export const OWNER = 'boxp'
const PAGE = 30
const STALE_MS = 60000

export function freshness(ageMs: number | null): { stale: boolean; text: string } {
  if (ageMs === null) return { stale: true, text: '古い情報（時刻不明）' }
  if (ageMs < 5000) return { stale: false, text: 'たった今確認' }
  if (ageMs <= STALE_MS) return { stale: false, text: `確認 ${Math.floor(ageMs / 1000)} 秒前` }
  const min = Math.floor(ageMs / 60000)
  return { stale: true, text: min < 60 ? `古い情報（${min}分前）` : `古い情報（${Math.floor(min / 60)}時間前）` }
}

export const boardEntryLabel = (blocked: number | null) => (blocked ? `盤、Blocked ${blocked} 件` : '盤')

export function boardHash(hash: string): { open: boolean; ticket?: string } {
  const m = /^#board(?:\/(.*))?$/.exec(hash)
  if (!m) return { open: false }
  return m[1] && /^BOXP-\d{1,6}$/.test(m[1]) ? { open: true, ticket: m[1] } : { open: true }
}

export const assigneeKind = (a: string | null) => (!a ? 'none' : a === OWNER ? 'owner' : 'ai')

export function priorityBadge(p: string | null): string | null {
  if (p === 'high') return '高'
  if (p === 'urgent' || p === 'critical') return '最優先'
  return null
}

const two = (n: number) => String(n).padStart(2, '0')
export function statusLine(
  column: string,
  item: BoardTicket,
  timeZone?: string,
): { kind: 'waiting' | 'reply' | 'working'; text: string } | null {
  if (column === 'Waiting' && item.wait) {
    if (item.wait.until) {
      const d = new Date(item.wait.until)
      if (!Number.isNaN(d.getTime())) {
        const parts = Object.fromEntries(
          new Intl.DateTimeFormat('en-US', {
            timeZone,
            month: 'numeric',
            day: 'numeric',
            hour: 'numeric',
            minute: 'numeric',
            hourCycle: 'h23',
          })
            .formatToParts(d)
            .map((p) => [p.type, p.value]),
        )
        return {
          kind: 'waiting',
          text: `${parts.month}/${parts.day} ${two(Number(parts.hour))}:${two(Number(parts.minute))} に再開`,
        }
      }
    }
    const tickets = item.wait.tickets ?? []
    if (tickets.length === 1) return { kind: 'waiting', text: `${tickets[0]} の完了待ち` }
    if (tickets.length > 1) return { kind: 'waiting', text: `${tickets[0]} ほか ${tickets.length - 1} 件の完了待ち` }
    return null
  }
  if (column === 'Blocked' && item.assignee === OWNER) return { kind: 'reply', text: 'あなたの返事待ち' }
  if (column === 'In Progress' && assigneeKind(item.assignee) === 'ai') return { kind: 'working', text: '作業中' }
  return null
}

export const initiallyCollapsed = (c: Pick<BoardColumn, 'name' | 'kind'>) =>
  c.kind === 'rules' || c.kind === 'archive' || (c.kind === 'lane' && c.name === 'Done')

export const moreLabel = (rest: number) => (rest >= PAGE ? `さらに ${PAGE} 枚表示` : `残り ${rest} 枚を表示`)

export function matchesFilter(item: BoardItem, filter: Filter, query: string): boolean {
  if (item.type === 'unreadable') return filter === 'all' && !query.trim()
  if (filter !== 'all') {
    if (item.type !== 'ticket') return false
    const kind = assigneeKind(item.assignee)
    if (filter === 'mine' ? kind !== 'owner' : kind !== 'ai') return false
  }
  const q = query.trim().toLowerCase()
  if (!q) return true
  const hay = item.type === 'ticket' ? [item.id, item.title, item.assignee ?? '', ...item.repos].join(' ') : item.text
  return hay.toLowerCase().includes(q)
}

const DOT: Record<string, string> = {
  Draft: '#9a8fb0',
  Backlog: '#a892cf',
  Ready: '#38b6c9',
  'In Progress': '#6b4fa0',
  Waiting: '#b88a2e',
  Blocked: '#d1486a',
  Done: '#6fa58a',
}
const columnLabel = (c: Pick<BoardColumn, 'name' | 'kind'>) => (c.kind === 'rules' ? 'Task Board（決まり）' : c.name)

type Call = (path: string) => Promise<{ status: number; data: Record<string, unknown> | null }>

export function initBoard(opts: { call: Call; openInbox: () => void; now?: () => number }) {
  const now = opts.now ?? Date.now
  const el = (id: string) => must(document.getElementById(id))
  const panel = el('board'),
    entry = el('board-open'),
    badge = el('board-badge'),
    cols = el('board-columns'),
    fresh = el('board-fresh'),
    staleBar = el('board-stale'),
    live = el('board-live'),
    search = el('board-search') as HTMLInputElement,
    pane = el('board-ticket'),
    paneBody = el('board-ticket-body')
  let board: Board | null = null,
    lastOk: number | null = null,
    failed = false,
    filter: Filter = 'all',
    query = '',
    openId: string | undefined,
    poll = 0,
    tick = 0,
    ticketSeq = 0,
    scrolled = false
  const expanded = new Map<string, boolean>(),
    shown = new Map<string, number>()
  const colKey = (c: BoardColumn, i: number) => `${i}:${c.name}`

  function badgeUpdate() {
    const n = board?.blocked ?? null
    badge.textContent = n ? String(n) : ''
    entry.setAttribute('aria-label', boardEntryLabel(n))
  }
  function freshUpdate() {
    const f = lastOk === null ? null : freshness(now() - lastOk)
    fresh.textContent = f ? f.text : ''
    fresh.classList.toggle('stale', !!f?.stale)
    staleBar.hidden = !(board && f?.stale)
  }

  function cardEl(col: BoardColumn, item: BoardItem): HTMLElement {
    const li = document.createElement('li')
    if (item.type === 'unreadable') {
      li.className = 'bcard unreadable'
      const tag = document.createElement('span')
      tag.className = 'btag'
      tag.textContent = '読めない行'
      tag.title = '書式を読み取れなかった行です。内容を消さずに表示しています'
      const code = document.createElement('code')
      code.textContent = item.line
      li.append(tag, code)
      return li
    }
    if (item.type === 'text') {
      li.className = 'bcard textcard'
      li.textContent = item.text
      return li
    }
    const btn = document.createElement('button')
    btn.type = 'button'
    btn.className = `bcard ticket prio-${item.priority ?? 'none'}${item.done ? ' done' : ''}${item.id === openId ? ' selected' : ''}`
    btn.dataset.id = item.id
    const head = document.createElement('span')
    head.className = 'bcard-head'
    const id = document.createElement('span')
    id.className = 'bid'
    id.textContent = item.id
    head.append(id)
    const pb = priorityBadge(item.priority)
    if (pb) {
      const b = document.createElement('span')
      b.className = `btag prio${pb === '最優先' ? ' urgent' : ''}`
      b.textContent = pb
      head.append(b)
    }
    if (item.duplicate) {
      const b = document.createElement('span')
      b.className = 'btag dup'
      b.textContent = '重複'
      head.append(b)
    }
    const title = document.createElement('span')
    title.className = 'btitle'
    title.textContent = item.title
    btn.append(head, title)
    const st = statusLine(col.name, item)
    if (st) {
      const s = document.createElement('span')
      s.className = `bstatus ${st.kind}`
      s.textContent = st.text
      btn.append(s)
    }
    const tags = document.createElement('span')
    tags.className = 'btags'
    const who = assigneeKind(item.assignee)
    const a = document.createElement('span')
    a.className = `btag who-${who}`
    a.textContent = who === 'none' ? '担当なし' : who === 'ai' ? `✦ ${item.assignee}` : (item.assignee ?? '')
    tags.append(a)
    for (const r of item.repos) {
      const t = document.createElement('span')
      t.className = 'btag repo'
      t.textContent = r
      tags.append(t)
    }
    btn.append(tags)
    const spoken = [item.id, pb ? `優先度 ${pb}` : '', item.title, `担当 ${a.textContent}`, st?.text ?? '']
    btn.setAttribute('aria-label', spoken.filter(Boolean).join('、'))
    btn.addEventListener('click', () => openTicket(item.id))
    li.append(btn)
    return li
  }

  function render() {
    if (!board) {
      cols.replaceChildren()
      if (failed) {
        const box = document.createElement('div')
        box.className = 'board-error'
        box.setAttribute('role', 'alert')
        const p = document.createElement('p')
        p.textContent = '盤を取得できませんでした'
        const hint = document.createElement('p')
        hint.className = 'muted'
        hint.textContent = '時間をおいて「読み直す」をお試しください。'
        const again = document.createElement('button')
        again.type = 'button'
        again.textContent = '読み直す'
        again.addEventListener('click', () => void load())
        box.append(p, hint, again)
        cols.append(box)
      }
      return
    }
    const filtering = filter !== 'all' || !!query.trim()
    const nodes = board.columns.map((c, i) => {
      const key = colKey(c, i)
      const open = expanded.get(key) ?? !initiallyCollapsed(c)
      const sec = document.createElement('section')
      sec.className = `bcol kind-${c.kind}${open ? '' : ' collapsed'}`
      sec.dataset.column = c.name
      sec.style.setProperty('--dot', DOT[c.name] ?? '#c9bedb')
      const visible = c.items.filter((it) => matchesFilter(it, filter, query))
      const head = document.createElement('button')
      head.type = 'button'
      head.className = 'bcol-head'
      head.setAttribute('aria-expanded', String(open))
      const name = document.createElement('span')
      name.className = 'bcol-name'
      name.textContent = columnLabel(c)
      const count = document.createElement('span')
      count.className = 'bcol-count'
      count.textContent = filtering
        ? `${visible.filter((x) => x.type !== 'unreadable').length} / ${c.count}`
        : String(c.count)
      head.append(name, count)
      head.setAttribute(
        'aria-label',
        open
          ? `${columnLabel(c)}、${c.count} 枚`
          : `${c.kind === 'rules' ? 'Task Board 決まり' : c.name}、${c.count} ${c.kind === 'rules' ? '件' : '枚'}、折りたたんでいます`,
      )
      head.addEventListener('click', () => {
        expanded.set(key, !open)
        render()
      })
      sec.append(head)
      if (!open) return sec
      if (c.kind === 'lane' && c.name === 'Ready') {
        const note = document.createElement('p')
        note.className = 'bcol-note'
        note.textContent = '上から順が着手の目安'
        sec.append(note)
      }
      const list = document.createElement('ol')
      list.className = 'bcol-list'
      const limit = shown.get(key) ?? PAGE
      const paged = c.kind === 'archive' || (c.kind === 'lane' && c.name === 'Done')
      const items = paged ? visible.slice(0, limit) : visible
      for (const it of items) list.append(cardEl(c, it))
      sec.append(list)
      if (!visible.length) {
        const empty = document.createElement('p')
        empty.className = 'bcol-empty'
        empty.textContent = c.items.length ? '合うカードはありません' : 'カードはありません'
        sec.append(empty)
      }
      if (paged && visible.length > items.length) {
        const more = document.createElement('button')
        more.type = 'button'
        more.className = 'secondary bcol-more'
        more.textContent = moreLabel(visible.length - items.length)
        more.addEventListener('click', () => {
          shown.set(key, limit + PAGE)
          render()
        })
        sec.append(more)
      }
      return sec
    })
    const keep = cols.scrollLeft
    cols.replaceChildren(...nodes)
    cols.scrollLeft = keep
    if (!scrolled) {
      scrolled = true
      // 開いた時は Blocked が見える位置にする（スマホでは最初の列が Blocked）。
      const blocked = cols.querySelector<HTMLElement>('[data-column="Blocked"]')
      if (blocked)
        cols.scrollLeft = Math.max(
          0,
          blocked.offsetLeft - (matchMedia('(max-width: 720px)').matches ? 12 : cols.clientWidth / 2),
        )
    }
  }

  async function load() {
    try {
      const r = await opts.call('board')
      const data = r.data as { state?: string; board?: Board; error?: string } | null
      // 読み取り口が未設定（段 1 の配備前）なら入口を出さない。
      entry.hidden = r.status === 503 && data?.error === 'board_disabled'
      if (r.status === 200 && data?.state === 'ok' && data.board) {
        const changed = !!board && board.version !== data.board.version
        board = data.board
        lastOk = now()
        failed = false
        if (changed) live.textContent = '盤が更新されました'
        render()
      } else {
        failed = true
        if (!board) render()
      }
    } catch {
      failed = true
      if (!board) render()
    }
    badgeUpdate()
    freshUpdate()
  }

  function section(name: string, body: string, locked: boolean) {
    const s = document.createElement('section')
    s.className = 'bt-section'
    const h = document.createElement('h3')
    h.textContent = name
    if (locked) {
      const lock = document.createElement('span')
      lock.className = 'btag lock'
      lock.textContent = '閲覧のみ'
      lock.title = 'この項目は盤から変更できません'
      h.append(lock)
    }
    const content = document.createElement('div')
    content.className = 'md'
    content.append(renderMarkdown(body || '（空）'))
    s.append(h, content)
    return s
  }

  async function openTicket(id: string, fromHash = false) {
    openId = id
    if (!fromHash && location.hash !== `#board/${id}`) history.replaceState(history.state, '', `#board/${id}`)
    for (const b of Array.from(cols.querySelectorAll<HTMLElement>('.bcard.ticket')))
      b.classList.toggle('selected', b.dataset.id === id)
    pane.hidden = false
    panel.classList.add('with-ticket')
    const seq = ++ticketSeq
    paneBody.replaceChildren()
    const loading = document.createElement('p')
    loading.className = 'muted'
    loading.textContent = '読み込み中…'
    paneBody.append(loading)
    const r = await opts.call(`board/tickets/${encodeURIComponent(id)}`).catch(() => ({ status: 0, data: null }))
    if (seq !== ticketSeq) return
    const t = (
      r.data as {
        ticket?: {
          id: string
          title: string
          fields: Record<string, string>
          sections: { name: string; body: string; locked: boolean }[]
        }
      } | null
    )?.ticket
    paneBody.replaceChildren()
    if (r.status !== 200 || !t) {
      const p = document.createElement('p')
      p.setAttribute('role', 'alert')
      p.textContent = r.status === 404 ? '票が見つかりませんでした' : '票を取得できませんでした'
      paneBody.append(p)
      return
    }
    const col = board?.columns.find(
      (c) => c.kind !== 'archive' && c.items.some((x) => x.type === 'ticket' && x.id === id),
    )
    const head = document.createElement('p')
    head.className = 'bt-id'
    head.textContent = `${t.id}${col ? ` · ${col.name}` : ''}`
    const h = document.createElement('h2')
    h.className = 'bt-title'
    h.textContent = t.title
    paneBody.append(head, h)
    if (col?.name === 'Blocked' && t.fields.assignee === OWNER) {
      const ask = document.createElement('div')
      ask.className = 'bt-ask'
      const p = document.createElement('span')
      p.textContent = 'あなたの返事待ちです'
      const go = document.createElement('button')
      go.type = 'button'
      go.textContent = '通知を開いて答える'
      go.title = '受信箱の通知から判断・承認を回答します'
      go.addEventListener('click', () => opts.openInbox())
      ask.append(p, go)
      paneBody.append(ask)
    }
    const dl = document.createElement('dl')
    dl.className = 'bt-fields'
    const field = (k: string, v: string) => {
      const dt = document.createElement('dt')
      dt.textContent = k
      const dd = document.createElement('dd')
      dd.textContent = v
      dl.append(dt, dd)
    }
    field('列', col?.name ?? '―')
    field('優先度', t.fields.priority ?? '―')
    field('担当', t.fields.assignee ?? '担当なし')
    field('repo', t.fields.repo ?? '―')
    paneBody.append(dl)
    const link = noteLinkElement(document, `Tickets/${t.id}`, `Tickets/${t.id}`)
    if (link) paneBody.append(link)
    for (const s of t.sections) paneBody.append(section(s.name, s.body, s.locked))
  }
  function closeTicket() {
    openId = undefined
    ticketSeq++
    pane.hidden = true
    panel.classList.remove('with-ticket')
    for (const b of Array.from(cols.querySelectorAll('.bcard.selected'))) b.classList.remove('selected')
    if (location.hash.startsWith('#board/')) history.replaceState(history.state, '', '#board')
  }

  const place = () => {
    const top = document.querySelector('.top')?.getBoundingClientRect().bottom ?? 56
    document.documentElement.style.setProperty('--board-top', `${Math.round(top + 8)}px`)
  }
  window.addEventListener('resize', () => {
    if (!panel.hidden) place()
  })
  function open(ticket?: string) {
    if (panel.hidden) {
      place()
      panel.hidden = false
      document.body.classList.add('board-open')
      entry.setAttribute('aria-expanded', 'true')
      scrolled = false
      void load()
      window.clearInterval(poll)
      window.clearInterval(tick)
      poll = window.setInterval(() => void load(), 15000)
      tick = window.setInterval(freshUpdate, 1000)
    }
    if (ticket) void openTicket(ticket, true)
    else if (openId) closeTicket()
  }
  function close() {
    if (panel.hidden) return
    panel.hidden = true
    document.body.classList.remove('board-open')
    entry.setAttribute('aria-expanded', 'false')
    window.clearInterval(poll)
    window.clearInterval(tick)
    closeTicket()
    if (location.hash.startsWith('#board')) history.replaceState(history.state, '', location.pathname + location.search)
    entry.focus()
  }
  const sync = () => {
    const h = boardHash(location.hash)
    if (h.open) open(h.ticket)
    else close()
  }

  entry.addEventListener('click', () => {
    if (!panel.hidden) return close()
    history.replaceState(history.state, '', '#board')
    open()
  })
  el('board-close').addEventListener('click', close)
  el('board-ticket-close').addEventListener('click', closeTicket)
  el('board-reload').addEventListener('click', () => void load())
  for (const b of Array.from(panel.querySelectorAll<HTMLButtonElement>('[data-filter]')))
    b.addEventListener('click', () => {
      filter = b.dataset.filter as Filter
      for (const x of Array.from(panel.querySelectorAll<HTMLButtonElement>('[data-filter]')))
        x.setAttribute('aria-pressed', String(x === b))
      render()
    })
  search.addEventListener('input', () => {
    query = search.value
    render()
  })
  panel.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') {
      e.preventDefault()
      if (!pane.hidden) closeTicket()
      else close()
    } else if (e.key === '/' && document.activeElement !== search) {
      e.preventDefault()
      search.focus()
    }
  })
  window.addEventListener('hashchange', sync)
  sync()
  // 入口の Blocked の件数は、盤を閉じていても 1 分ごとに確かめる。
  if (panel.hidden) void load()
  window.setInterval(() => {
    if (panel.hidden) void load()
  }, 60000)
  return { open, close, refresh: load }
}
