import { attachPreviewWide } from './previewWide'
import { must } from '../must'
import { freshness } from './board'
import { LinkNav } from './linknav'
import { obsidianNoteUrl, refreshNoteLinks, renderMarkdown, setIncidentHome } from './markdown'

/**
 * BOXP-1043: 家の Incident Board（閲覧のみ）。
 * 現行仕様: vault Projects/kohako-home/incident-board-spec.md。設計は BOXP-1022（incident-board-ui-design-1022）。
 * 正本は vault の Incidents/Incident Board.md と Incidents/Tickets/INC-N.md。家は保存も書き換えもしない。書く操作は出さない。
 */

export type IncidentGroup = 'active' | 'followup' | 'resolved'
export type IncidentRow = {
  id: string
  title: string
  lane: string
  group: IncidentGroup
  severity: string | null
  service: string | null
  status: string | null
  ticketStatus: string | null
  started: string | null
  detected: string | null
  impactResolved: string | null
  resolved: string | null
  actionsOpen: number | null
  actionsNextDue: string | null
  readError: string | null
}
type IncidentDetail = {
  id: string
  title: string
  fields: Record<string, string | null>
  currentStatus: string | null
  body: string
  sections: string[]
}

/** `#incident`（一覧）・`#incident/INC-N`（詳細）。番号の形でなければ一覧。 */
export function incidentHash(hash: string): { open: boolean; id?: string } {
  const m = /^#incident(?:\/(.*))?$/.exec(hash)
  if (!m) return { open: false }
  return m[1] && /^INC-\d{1,6}$/.test(m[1]) ? { open: true, id: m[1] } : { open: true }
}

const two = (n: number) => String(n).padStart(2, '0')
/** frontmatter の時刻。…Z の ISO は日本時間 MM/DD HH:mm、日付だけは MM/DD、ほかの形はそのまま、空は null。 */
export function incidentTime(v: string | null | undefined): string | null {
  const s = v?.trim()
  if (!s) return null
  const d = /^(\d{4})-(\d{2})-(\d{2})$/.exec(s)
  if (d) return `${d[2]}/${d[3]}`
  if (/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?Z$/.test(s)) {
    const t = new Date(Date.parse(s) + 9 * 3600000)
    return `${two(t.getUTCMonth() + 1)}/${two(t.getUTCDate())} ${two(t.getUTCHours())}:${two(t.getUTCMinutes())}`
  }
  return s
}
const isoMs = (v: string | null) =>
  v && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?Z$/.test(v.trim()) ? Date.parse(v) : null
/** 経過。1 時間未満 N 分前、24 時間未満 N 時間 M 分前、それ以上 N 日前。 */
export function ago(ms: number): string {
  const min = Math.max(0, Math.floor(ms / 60000))
  if (min < 60) return `${min} 分前`
  if (min < 1440) return `${Math.floor(min / 60)} 時間 ${min % 60} 分前`
  return `${Math.floor(min / 1440)} 日前`
}

/** 一覧の 1 行に出す時刻と再発防止（仕様「一覧」の表）。 */
export function rowLines(x: IncidentRow, now: number): string[] {
  const out: string[] = []
  if (x.group === 'resolved') {
    const r = incidentTime(x.resolved)
    if (r) out.push(`解決 ${r}`)
    return out
  }
  const startKey = x.started?.trim() ? 'started' : 'detected'
  const startRaw = startKey === 'started' ? x.started : x.detected
  const start = incidentTime(startRaw)
  if (start) {
    const ms = isoMs(startRaw)
    out.push(`${startKey === 'started' ? '開始' : '検知'} ${start}${ms === null ? '' : `（${ago(now - ms)}）`}`)
  }
  if (x.group === 'active') return out
  const ir = incidentTime(x.impactResolved)
  if (ir) out.push(`影響の解消を確認 ${ir}`)
  if (x.actionsOpen && x.actionsOpen > 0) {
    const due = incidentTime(x.actionsNextDue)
    out.push(`再発防止 残り ${x.actionsOpen} 件${due ? ` · 次の期限 ${due}` : ''}`)
  }
  return out
}

const GROUPS: [IncidentGroup, string][] = [
  ['active', '対応中'],
  ['followup', 'Follow-up'],
  ['resolved', 'Resolved'],
]
export function groupIncidents(items: IncidentRow[]) {
  return GROUPS.map(([group, label]) => ({ group, label, items: items.filter((x) => x.group === group) }))
}
export function switchCount(n: number | null): { text: string; zero: boolean } {
  return n === null ? { text: '', zero: false } : { text: String(n), zero: n === 0 }
}
export function matchesIncident(x: Pick<IncidentRow, 'id' | 'title' | 'service'>, query: string): boolean {
  const q = query.trim().toLowerCase()
  return !q || [x.id, x.title, x.service ?? ''].some((s) => s.toLowerCase().includes(q))
}
/** 切替を出すか。一覧が正常に返った時と、設定済みで一時的に読めない時（503 incidents_unavailable）だけ。 */
export function incidentEnabled(status: number, data: Record<string, unknown> | null): boolean {
  if (status === 200) return data?.state === 'ok' && Array.isArray(data.items)
  return status === 503 && data?.error === 'incidents_unavailable'
}
/** コードブロックの開閉（``` と ~~~。閉じは開きと同じ文字で同じ長さ以上）。BFF の fenceStep と同じ。 */
export function fenceStep(fence: string | null, line: string): string | null {
  const m = /^ {0,3}(`{3,}|~{3,})(.*)$/.exec(line)
  if (!m) return fence
  if (fence === null) return m[1][0] === '`' && m[2].includes('`') ? null : m[1]
  return m[1][0] === fence[0] && m[1].length >= fence.length && m[2].trim() === '' ? null : fence
}
/** スマホ（幅 720px 以下）では一覧の行から開いた時も履歴を 1 つ積む。 */
export const rowOpenPushes = (width: number) => width <= 720
const RESOLVED_FIRST = 2
const sev = (s: string | null) => (s && /^sev[1-4]$/i.test(s) ? s.toLowerCase() : 'sevx')

type Call = (path: string, init?: RequestInit) => Promise<{ status: number; data: Record<string, unknown> | null }>

export function initIncidents(opts: { call: Call; now?: () => number; close: () => void }) {
  const now = opts.now ?? Date.now
  const el = (id: string) => must(document.getElementById(id))
  const panel = el('incident'),
    list = el('incident-list'),
    fresh = el('incident-fresh'),
    staleBar = el('incident-stale'),
    search = el('incident-search') as HTMLInputElement,
    detail = el('incident-detail'),
    detailBody = el('incident-detail-body'),
    toc = el('incident-toc'),
    tocOpen = el('incident-toc-open') as HTMLButtonElement,
    backBtn = el('incident-back') as HTMLButtonElement,
    obsidianBtn = el('incident-obsidian') as HTMLAnchorElement,
    live = el('incident-live')
  attachPreviewWide(el('incident-wide') as HTMLButtonElement, panel, detailBody, 'incident-wide')
  const nav = new LinkNav(history)
  let items: IncidentRow[] | null = null,
    unreadable: string[] = [],
    active: number | null = null,
    lastOk: number | null = null,
    failed = false,
    enabled = false,
    query = '',
    allResolved = false,
    openId: string | undefined,
    seq = 0,
    poll = 0,
    tick = 0,
    shownDetail: IncidentDetail | null = null,
    // PC で一覧の行から開いた詳細（履歴は積まず、一覧の項目を置き換える）。× はこの詳細だけ閉じて一覧へ。
    rowOpened: string | undefined

  const switches = () => Array.from(document.querySelectorAll<HTMLElement>('.board-switch'))
  function switchUpdate() {
    const c = switchCount(active)
    for (const s of switches()) {
      s.hidden = !enabled
      for (const n of Array.from(s.querySelectorAll<HTMLElement>('.bs-count'))) {
        n.textContent = c.text
        n.classList.toggle('zero', c.zero)
      }
      const b = s.querySelector<HTMLElement>('[data-board-switch="incident"]')
      b?.setAttribute('aria-label', c.text ? `Incident Board、対応中 ${c.text} 件` : 'Incident Board')
    }
  }
  function freshUpdate() {
    const f = lastOk === null ? null : freshness(now() - lastOk)
    fresh.textContent = f ? f.text : items === null && failed ? '未取得' : ''
    fresh.classList.toggle('stale', !!f?.stale || (items === null && failed))
    staleBar.hidden = !(items && f?.stale)
  }

  function row(x: IncidentRow): HTMLElement {
    const li = document.createElement('li')
    const b = document.createElement('button')
    b.type = 'button'
    b.className = `irow ${sev(x.severity)} g-${x.group}`
    b.dataset.id = x.id
    if (x.id === openId) b.classList.add('selected')
    const head = document.createElement('span')
    head.className = 'irow-head'
    const tag = (cls: string, text: string) => {
      const t = document.createElement('span')
      t.className = cls
      t.textContent = text
      head.append(t)
    }
    if (x.severity) tag('isev', x.severity.toUpperCase())
    tag('bid', x.id)
    if (x.group !== 'resolved') tag('btag', x.lane)
    if (x.ticketStatus && x.status && x.ticketStatus.toLowerCase() !== x.status.toLowerCase())
      tag('btag imismatch', `票は ${x.ticketStatus}`)
    const title = document.createElement('span')
    title.className = 'irow-title'
    title.textContent = x.title
    const meta = document.createElement('span')
    meta.className = 'irow-meta'
    const lines = rowLines(x, now())
    if (x.readError) lines.push('票を読めませんでした')
    if (x.service) lines.push(x.service)
    meta.textContent = lines.join(' · ')
    b.append(head, title, meta)
    b.addEventListener('click', () => openFromRow(x.id))
    li.append(b)
    return li
  }
  function render() {
    if (!items) {
      const box = document.createElement('div')
      box.className = 'board-error'
      if (failed) {
        const p = document.createElement('p')
        p.textContent = '障害の一覧を取得できませんでした'
        const retry = document.createElement('button')
        retry.type = 'button'
        retry.className = 'secondary'
        retry.textContent = '読み直す'
        retry.addEventListener('click', () => void load())
        const ob = document.createElement('a')
        ob.className = 'note-alt'
        ob.href = obsidianNoteUrl('Incidents/Incident Board.md')
        ob.referrerPolicy = 'no-referrer'
        ob.textContent = 'Obsidianで開く'
        box.append(p, retry, ' ', ob)
      } else {
        box.textContent = '読み込み中…'
      }
      list.replaceChildren(box)
      return
    }
    const shown = items.filter((x) => matchesIncident(x, query))
    const nodes: HTMLElement[] = []
    for (const g of groupIncidents(shown)) {
      const sec = document.createElement('section')
      sec.className = `igroup g-${g.group}`
      const h = document.createElement('h3')
      h.textContent = `${g.label}`
      const n = document.createElement('span')
      n.className = 'bcol-count'
      n.textContent = `${g.items.length} 件`
      h.append(' ', n)
      sec.append(h)
      if (g.group === 'active' && g.items.length === 0) {
        const p = document.createElement('p')
        p.className = 'iempty'
        p.textContent = query.trim() ? '当てはまる障害はありません' : '対応中の障害はありません'
        sec.append(p)
      }
      const ul = document.createElement('ul')
      ul.className = 'ilist'
      const limit = g.group === 'resolved' && !allResolved && !query.trim() ? RESOLVED_FIRST : g.items.length
      ul.append(...g.items.slice(0, limit).map(row))
      if (g.items.length) sec.append(ul)
      if (g.items.length > limit) {
        const more = document.createElement('button')
        more.type = 'button'
        more.className = 'ghost bcol-more'
        more.textContent = `さらに ${g.items.length - limit} 件表示`
        more.addEventListener('click', () => {
          allResolved = true
          render()
        })
        sec.append(more)
      }
      nodes.push(sec)
    }
    if (unreadable.length) {
      const sec = document.createElement('section')
      sec.className = 'igroup'
      const h = document.createElement('h3')
      h.textContent = '読めない行'
      sec.append(h)
      for (const line of unreadable) {
        const c = document.createElement('code')
        c.className = 'iunreadable'
        c.textContent = line
        sec.append(c)
      }
      nodes.push(sec)
    }
    const focused = (document.activeElement as HTMLElement | null)?.closest?.('.irow') as HTMLElement | null
    const focusId = focused && list.contains(focused) ? focused.dataset.id : undefined
    list.replaceChildren(...nodes)
    if (focusId)
      list.querySelector<HTMLElement>(`.irow[data-id="${CSS.escape(focusId)}"]`)?.focus({ preventScroll: true })
  }

  async function load() {
    try {
      const r = await opts.call('incidents')
      const d = r.data as { state?: string; items?: IncidentRow[]; active?: number; unreadable?: string[] } | null
      const was = enabled
      enabled = incidentEnabled(r.status, r.data)
      if (setIncidentHome(enabled) || was !== enabled) refreshNoteLinks(document)
      if (r.status === 200 && d?.state === 'ok' && Array.isArray(d.items)) {
        const changed = items !== null && JSON.stringify(items) !== JSON.stringify(d.items)
        items = d.items
        unreadable = Array.isArray(d.unreadable) ? d.unreadable : []
        active = typeof d.active === 'number' ? d.active : null
        lastOk = now()
        failed = false
        if (changed) live.textContent = '障害の一覧が更新されました'
        if (shownDetail && shownDetail.id === openId) headText(shownDetail)
      } else failed = true
    } catch {
      failed = true
    }
    switchUpdate()
    if (!panel.hidden) render()
    freshUpdate()
  }

  function headUpdate() {
    const back = nav.backText()
    backBtn.hidden = !back
    backBtn.textContent = back ?? ''
    if (openId) {
      obsidianBtn.href = obsidianNoteUrl(`Incidents/Tickets/${openId}.md`)
      obsidianBtn.title = `Obsidianで開く: Incidents/Tickets/${openId}.md`
    }
    obsidianBtn.hidden = !openId
  }
  function selectRow() {
    for (const b of Array.from(list.querySelectorAll<HTMLElement>('.irow')))
      b.classList.toggle('selected', b.dataset.id === openId)
  }
  const dl = (pairs: [string, string | null][]) => {
    const d = document.createElement('dl')
    d.className = 'itimes'
    for (const [k, v] of pairs) {
      const dt = document.createElement('dt'),
        dd = document.createElement('dd')
      dt.textContent = k
      dd.textContent = v ?? '―'
      d.append(dt, dd)
    }
    return d
  }
  const headLine = (t: IncidentDetail) => {
    const lane = items?.find((x) => x.id === t.id)?.lane ?? t.fields.status ?? '―'
    return [t.id, lane, t.fields.severity?.toUpperCase(), t.fields.service].filter(Boolean).join(' · ')
  }
  function headText(t: IncidentDetail) {
    const head = detailBody.querySelector<HTMLElement>('.ihead')
    if (head) head.textContent = headLine(t)
  }
  function renderDetail(t: IncidentDetail) {
    const nodes: HTMLElement[] = []
    shownDetail = t
    const head = document.createElement('p')
    head.className = 'bt-id ihead'
    head.textContent = headLine(t)
    const h = document.createElement('h2')
    h.className = 'bt-title'
    h.textContent = t.title
    nodes.push(head, h)
    if (t.currentStatus) {
      const box = document.createElement('section')
      box.className = 'icurrent'
      const ch = document.createElement('h3')
      ch.textContent = 'Current Status'
      const md = document.createElement('div')
      md.className = 'md'
      md.append(renderMarkdown(t.currentStatus))
      box.append(ch, md)
      nodes.push(box)
    }
    const f = t.fields
    nodes.push(
      dl([
        ['開始', incidentTime(f.started)],
        ['検知', incidentTime(f.detected)],
        ['緩和', incidentTime(f.mitigated)],
        ['影響の解消を確認', incidentTime(f.impact_resolved)],
        ['解決', incidentTime(f.resolved)],
        ['担当', f.assignee ?? f.commander],
      ]),
    )
    // 本文は ## の節ごとに分けて出す（節へ飛ぶため）。
    const parts: { name: string | null; lines: string[] }[] = [{ name: null, lines: [] }]
    let fence: string | null = null
    for (const line of t.body.split('\n')) {
      const was = fence
      fence = fenceStep(fence, line)
      const m = was === null && fence === null && /^## (.+)$/.exec(line)
      if (m) parts.push({ name: m[1].trim(), lines: [] })
      else parts[parts.length - 1].lines.push(line)
    }
    const tocItems: HTMLElement[] = []
    parts.forEach((p, i) => {
      const text = p.lines.join('\n').trim()
      if (!p.name && !text) return
      const s = document.createElement('section')
      s.className = 'bt-section'
      s.id = `incident-sec-${i}`
      if (p.name) {
        const sh = document.createElement('h3')
        sh.textContent = p.name
        s.append(sh)
        const li = document.createElement('li')
        const b = document.createElement('button')
        b.type = 'button'
        b.className = 'ghost'
        const count = p.name === 'Notes' ? p.lines.filter((l) => /^- /.test(l)).length : 0
        b.textContent = count ? `${p.name}（${count}）` : p.name
        b.addEventListener('click', () => {
          s.scrollIntoView({ block: 'start' })
          if (rowOpenPushes(innerWidth)) setToc(false)
        })
        li.append(b)
        tocItems.push(li)
      }
      const md = document.createElement('div')
      md.className = 'md'
      md.append(renderMarkdown(text || '（空）'))
      // 本文のチェックボックスは絵だけ（押せない）。
      for (const c of Array.from(md.querySelectorAll<HTMLInputElement>('input[type="checkbox"]'))) c.disabled = true
      s.append(md)
      nodes.push(s)
    })
    const th = document.createElement('li')
    th.className = 'itoc-head'
    th.textContent = 'この障害の節'
    toc.replaceChildren(th, ...tocItems)
    tocOpen.hidden = tocItems.length === 0
    detailBody.replaceChildren(...nodes)
  }
  function setToc(on: boolean) {
    detail.classList.toggle('toc-open', on)
    tocOpen.setAttribute('aria-expanded', String(on))
  }
  function message(text: string, retry = false) {
    const box = document.createElement('div')
    box.className = 'board-error'
    const p = document.createElement('p')
    p.textContent = text
    box.append(p)
    if (retry && openId) {
      const id = openId
      const b = document.createElement('button')
      b.type = 'button'
      b.className = 'secondary'
      b.textContent = '読み直す'
      b.addEventListener('click', () => void openDetail(id))
      box.append(b, ' ')
    }
    if (openId) {
      const ob = document.createElement('a')
      ob.className = 'note-alt'
      ob.href = obsidianNoteUrl(`Incidents/Tickets/${openId}.md`)
      ob.referrerPolicy = 'no-referrer'
      ob.textContent = 'Obsidianで開く'
      box.append(ob)
    }
    toc.replaceChildren()
    tocOpen.hidden = true
    detailBody.replaceChildren(box)
  }
  async function openDetail(id: string, scrollTo?: number) {
    openId = id
    headUpdate()
    selectRow()
    detail.hidden = false
    panel.classList.add('with-detail')
    setToc(false)
    const s = ++seq
    shownDetail = null
    message('読み込み中…')
    const r = await opts.call(`incidents/${encodeURIComponent(id)}`).catch(() => ({ status: 0, data: null }))
    if (s !== seq) return
    const t = (r.data as { incident?: IncidentDetail } | null)?.incident
    if (r.status === 200 && t) {
      renderDetail(t)
      detailBody.scrollTop = scrollTo ?? 0
    } else if (r.status === 404) message('障害の記録が見つかりませんでした')
    else message('障害の記録を取得できませんでした', true)
    headUpdate()
  }
  function closeDetail() {
    openId = undefined
    rowOpened = undefined
    seq++
    detail.hidden = true
    panel.classList.remove('with-detail')
    selectRow()
    headUpdate()
  }

  const place = () => {
    const top = document.querySelector('.top')?.getBoundingClientRect().bottom ?? 56
    document.documentElement.style.setProperty('--board-top', `${Math.round(top + 8)}px`)
  }
  function show() {
    if (!panel.hidden) return
    place()
    panel.hidden = false
    render()
    void load()
    window.clearInterval(poll)
    window.clearInterval(tick)
    poll = window.setInterval(() => void load(), 15000)
    tick = window.setInterval(freshUpdate, 1000)
    // 直接開いた時（再読み込み・ブックマーク）も Esc を受けられるよう、どこにもフォーカスが無ければ面へ移す。
    if (!document.activeElement || document.activeElement === document.body) panel.focus({ preventScroll: true })
  }
  function hide() {
    if (panel.hidden) return
    panel.hidden = true
    window.clearInterval(poll)
    window.clearInterval(tick)
    closeDetail()
  }
  /** URL の # の後に合わせる（盤の sync・popstate から呼ばれる）。 */
  function sync(scrollTo?: number) {
    const h = incidentHash(location.hash)
    if (!h.open) return hide()
    show()
    if (h.id && h.id !== openId) void openDetail(h.id, scrollTo)
    else if (h.id && scrollTo !== undefined) {
      detailBody.scrollTop = scrollTo
      headUpdate()
    } else if (!h.id && openId) closeDetail()
    else headUpdate()
  }
  function openFromRow(id: string) {
    if (id === openId) return
    if (rowOpenPushes(innerWidth)) nav.follow(`#incident/${id}`, { kind: 'incidents' }, { drawer: null, scroll: 0 })
    else {
      history.replaceState(history.state, '', `#incident/${id}`)
      rowOpened = id
    }
    sync()
    detail.focus({ preventScroll: true })
  }
  // × と Esc: リンクから積んでいたら積んだ分を全部戻る。そうでなければ詳細を閉じて一覧。
  function closePane() {
    const id = openId
    const fromRow = !!id && rowOpened === id
    rowOpened = undefined
    if (!fromRow && nav.closeAll()) return
    history.replaceState(history.state, '', '#incident')
    closeDetail()
    if (id) list.querySelector<HTMLElement>(`.irow[data-id="${CSS.escape(id)}"]`)?.focus()
  }

  for (const s of switches())
    for (const b of Array.from(s.querySelectorAll<HTMLButtonElement>('[data-board-switch]')))
      b.addEventListener('click', () => {
        const to = b.dataset.boardSwitch === 'incident' ? '#incident' : '#board'
        if (location.hash === to) return
        history.replaceState(history.state, '', to)
        window.dispatchEvent(new HashChangeEvent('hashchange'))
      })
  el('incident-close').addEventListener('click', () => opts.close())
  el('incident-detail-close').addEventListener('click', closePane)
  el('incident-reload').addEventListener('click', () => {
    void load()
    if (openId) void openDetail(openId, detailBody.scrollTop)
  })
  backBtn.addEventListener('click', () => nav.back())
  tocOpen.addEventListener('click', () => setToc(!detail.classList.contains('toc-open')))
  search.addEventListener('input', () => {
    query = search.value
    render()
  })
  panel.addEventListener('keydown', (e) => {
    if (e.key !== 'Escape') return
    e.preventDefault()
    if (detail.classList.contains('toc-open')) setToc(false)
    else if (openId) closePane()
    else opts.close()
  })
  switchUpdate()
  return {
    sync,
    hide,
    load,
    isOpen: () => !panel.hidden,
    openId: () => openId,
    detailScroll: () => detailBody.scrollTop,
    contains: (n: Node | null) => !!n && panel.contains(n),
    focus: () => panel.focus({ preventScroll: true }),
  }
}
export type Incidents = ReturnType<typeof initIncidents>
