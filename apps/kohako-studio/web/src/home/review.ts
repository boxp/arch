import type { Board } from './board'
import {
  type Anchor,
  type PageReader,
  type Position,
  type Target,
  anchorAt,
  locate,
  prepare,
  targets,
} from './review-position'
import { parseRequestRows, requestError, requestSelection, type RequestRow } from './review-request'
import './review.css'

type Call = (path: string, init: RequestInit) => Promise<{ status: number; data: Record<string, unknown> | null }>
const states = { draft: '下書き', requested: '依頼中', resolved: '解決', withdrawn: '取り下げ' }
type Row = {
  id: number
  rev: number
  state: keyof typeof states
  text: string
  anchor: Anchor
  request?: number
  consult?: number
}
function elem<K extends keyof HTMLElementTagNameMap>(tag: K, text = '', cls = '') {
  const e = document.createElement(tag)
  e.className = cls
  e.textContent = text
  return e
}
function button(label: string, action: () => void, cls = 'secondary') {
  const b = elem('button', label, cls)
  b.type = 'button'
  b.onclick = action
  return b
}
export function place(a: Anchor, p?: Position) {
  if (a.kind === 'md')
    return a.index === undefined ? 'ノート全体' : `${a.section || '本文'}・${a.selection ? '選択文' : '段落など'}`
  const n = p?.index ?? a.index
  return `${(n !== a.index ? `${a.index} → ` : '') + n} ページ${(p ?? a).x === undefined ? '' : '・印の所'}`
}
export function hasPin(pdf: boolean, p: Position) {
  return !pdf || (p.x !== undefined && p.y !== undefined)
}

export function jumpTo(body: HTMLElement, target: HTMLElement, pin?: HTMLElement) {
  const destination = pin ?? target
  body.scrollTop += destination.getBoundingClientRect().top - body.getBoundingClientRect().top - 24
  pin?.focus({ preventScroll: true })
}

const labels = {
  M1: '',
  M2: '位置を引き継ぎました',
  M3: '位置を引き継ぎました',
  M4: '元の文は見つかりません。節の頭に付けています',
  M5: '場所が見つかりません',
  P1: '',
  P2: '同じ内容のページが見つかりました',
  P3: 'ページを引き継ぎました。印は外しています',
  P4: '元のページは書き換わりました（直された可能性）',
  P5: '場所が見つかりません',
}
const quote = (a: Anchor) => a.selection || a.quote || [a.title, a.near].filter(Boolean).join(' ／ ')
function parse(text: string, pdf: boolean): Row[] {
  return text
    .split('\n')
    .filter((l) => l.startsWith('{'))
    .map((l) => {
      const r = JSON.parse(l) as Row
      if (
        !Number.isSafeInteger(r.id) ||
        !Number.isSafeInteger(r.rev) ||
        !Object.hasOwn(states, r.state) ||
        typeof r.text !== 'string' ||
        r.anchor?.kind !== (pdf ? 'pdf' : 'md')
      )
        throw Error()
      return r
    })
}

export function reviews(
  panel: HTMLElement,
  body: HTMLElement,
  path: string,
  sha: string,
  call: Call,
  reader?: PageReader,
) {
  const controller = new AbortController()
  const { signal } = controller
  const pdf = !!reader
  const parts = targets(body, pdf)
  const tools = panel.querySelector('.np-tools')
  const side = elem('section', '', 'nc-panel rv-panel')
  side.hidden = true
  side.setAttribute('aria-label', '資料のコメント')
  const open = button('コメント', () => show())
  const select = button('コメントする', () => {
    if (selected) void choose(selected.t, selected.text)
  })
  select.hidden = true
  select.onpointerdown = (e) => e.preventDefault()
  tools?.prepend(open, select)
  const status = elem('p', '', 'rv-info')
  status.setAttribute('role', 'status')
  const list = elem('div', '', 'rv-list')
  const deliveries = elem('div', '', 'rv-deliveries')
  const requestButton = button('まとめて頼む…', () => requestDialog())
  const head = elem('div', '', 'nc-head')
  const edit = elem('div', '', 'rv-editor')
  const input = elem('textarea')
  input.placeholder = 'コメントを入力（1〜2,000字）'
  input.setAttribute('aria-label', 'コメント本文')
  const filters = elem('div', '', 'rv-actions')
  const chat = panel.querySelector<HTMLButtonElement>('.nc-open')
  const chatClose = panel.querySelector<HTMLButtonElement>('.nc-close')
  const add = button('付ける', () => {
    picking = true
    editor()
  })
  const cancel = button('やめる', () => {
    if (discard()) reset()
  })
  const save = button(
    '下書きに保存',
    () => {
      if (anchor) void write({ op: editing ? 'review-edit' : 'review-add', text: input.value, anchor }, editing)
    },
    'rv-save',
  )
  const toChat = button('相談', () => chat?.click())
  head.append(
    elem('strong', 'コメント'),
    toChat,
    button('読み直す', () => void refresh()),
    button('欄を閉じる', hide),
  )
  side.append(
    head,
    status,
    deliveries,
    edit,
    filters,
    list,
    requestButton,
    elem('small', '保存しても、コハコにも担当にも渡りません。'),
  )
  panel.append(side)
  let rows: Row[] = [],
    requests: RequestRow[] = [],
    filter = '未解決',
    editing: Row | undefined,
    anchor: Anchor | undefined,
    picking = false,
    busy = false
  const lanes = new Map<string, string>()
  let dialog: HTMLElement | undefined
  let selected: { t: Target; text: string } | undefined
  let generation = 0,
    choice = 0
  const attempts = new Map<string, string>()
  const dirty = () => (editing ? input.value !== editing.text || anchor !== editing.anchor : !!input.value)
  function discard() {
    return !busy && (!dirty() || window.confirm('保存していないコメントがあります。破棄しますか？'))
  }
  function show() {
    if (signal.aborted) return
    if (!panel.querySelector('#nc-panel')?.hasAttribute('hidden')) chatClose?.click()
    side.hidden = false
    panel.classList.add('review-open', 'consult-open')
    toChat.hidden = !chat || chat.hidden
  }
  function hide() {
    side.hidden = true
    panel.classList.remove('review-open')
    if (panel.querySelector('#nc-panel')?.hasAttribute('hidden')) panel.classList.remove('consult-open')
  }
  function reset() {
    choice++
    save.disabled = false
    editing = anchor = undefined
    picking = false
    input.value = ''
    editor()
  }
  function editor() {
    body.querySelector('.rv-point')?.remove()
    if (
      !picking &&
      anchor?.kind === 'pdf' &&
      anchor.sha === sha &&
      anchor.index &&
      anchor.x !== undefined &&
      anchor.y !== undefined
    ) {
      const dot = elem('span', '', 'rv-point')
      dot.style.left = `${String(anchor.x * 100)}%`
      dot.style.top = `${String(anchor.y * 100)}%`
      parts[anchor.index - 1]?.node.append(dot)
    }
    panel.classList.toggle('rv-picking', picking)
    edit.replaceChildren()
    if (!anchor || picking) {
      edit.append(picking ? elem('p', '付ける所を押してください') : add)
      if (!pdf)
        edit.append(
          button('ノート全体', () => {
            anchor = { kind: 'md', sha }
            picking = false
            editor()
          }),
        )
      if (picking) edit.append(cancel)
      return
    }
    edit.append(
      elem('strong', place(anchor)),
      elem('p', quote(anchor), 'rv-quote'),
      input,
      save,
      button('場所を選び直す', () => {
        picking = true
        editor()
      }),
    )
    if (pdf && anchor.x !== undefined)
      edit.append(
        button('ページ全体にする', () => {
          if (!anchor) return
          const { x: _, y: __, near: ___, ...page } = anchor
          anchor = page
          editor()
        }),
      )
    edit.append(cancel)
    side.scrollTop = 0
    input.focus({ preventScroll: true })
  }
  async function choose(t: Target, selection?: string, point?: { x: number; y: number }) {
    if (busy) return
    show()
    if (selection && Array.from(selection).length > 400) {
      status.textContent = '選択文は400字以内にしてください。'
      return
    }
    const mine = ++choice
    save.disabled = true
    try {
      await prepare(t, reader)
      if (signal.aborted || mine !== choice) return
      anchor = anchorAt(t, sha, parts.length, selection, point)
      picking = false
      document.getSelection()?.removeAllRanges()
      editor()
    } catch {
      status.textContent = '位置を読み取れませんでした。'
    } finally {
      if (mine === choice) save.disabled = false
    }
  }
  function marker(t: Target, label: string, action: () => void, cls: string) {
    const b = button('', action, cls)
    b.dataset.label = label
    b.setAttribute('aria-label', label)
    t.node.append(b)
    return b
  }
  for (const t of parts) {
    t.node.classList.add('rv-target')
    if (pdf) {
      const b = button('＋ このページにコメント', () => void choose(t), 'secondary rv-add-page')
      t.node.previousElementSibling?.append(b)
    } else marker(t, '＋', () => void choose(t), 'rv-add')
  }
  body.addEventListener(
    'click',
    (e) => {
      if (
        side.hidden ||
        busy ||
        (!picking && !(pdf && anchor)) ||
        !(e.target instanceof Element) ||
        e.target.closest('button')
      )
        return
      const node = e.target.closest('.rv-target')
      const t = parts.find((p) => p.node === node)
      if (!t) return
      e.preventDefault()
      e.stopPropagation()
      const rect = t.node.getBoundingClientRect()
      void choose(
        t,
        undefined,
        pdf ? { x: (e.clientX - rect.left) / rect.width, y: (e.clientY - rect.top) / rect.height } : undefined,
      )
    },
    { capture: true, signal },
  )
  if (!pdf)
    document.addEventListener(
      'selectionchange',
      () => {
        const s = document.getSelection()
        const range = s?.rangeCount ? s.getRangeAt(0) : undefined
        const t =
          range &&
          parts
            .slice()
            .reverse()
            .find((p) => p.node.contains(range.startContainer) && p.node.contains(range.endContainer))
        const text = s?.toString().trim()
        selected = t && text ? { t, text } : undefined
        select.hidden = !selected
      },
      { signal },
    )
  function draw() {
    list.replaceChildren()
    body.querySelectorAll('.rv-pin').forEach((e) => {
      e.remove()
    })
    filters.replaceChildren()
    for (const name of ['未解決', '下書き', 'すべて']) {
      const b = button(name, () => {
        filter = name
        draw()
      })
      b.setAttribute('aria-pressed', String(name === filter))
      filters.append(b)
    }
    deliveries.replaceChildren()
    for (const { id, sha: version, ticket, phase } of requests) {
      if (phase === 'cancelled' || !rows.some((r) => r.request === id || r.consult === id)) continue
      if (version && version !== sha)
        deliveries.append(elem('p', `依頼 R-${id} の後に、この資料は新しい版になりました。`, 'rv-info'))
      if (ticket && lanes.has(ticket))
        deliveries.append(elem('p', `R-${id} の ${ticket} は ${lanes.get(ticket)}`, 'rv-info'))
    }
    for (const r of requests.filter((r) => r.phase === 'pending' || r.phase === 'sending')) {
      const box = elem('section', '', 'rv-card')
      box.append(
        elem(
          'p',
          r.phase === 'pending'
            ? `依頼 R-${r.id} は記録しましたが、コハコへ届いていません。`
            : `依頼 R-${r.id} の到達を確認してください。`,
        ),
      )
      box.append(button('全文を確認', () => savedDialog(r)))
      if (r.phase === 'sending') box.append(button('到達を照合', () => void delivery('recover', r)))
      deliveries.append(box)
    }
    const drafts = rows.filter((r) => r.state === 'draft').length
    requestButton.textContent = drafts ? `下書き ${drafts} 件をまとめて頼む…` : 'まとめて頼む…'
    const located = rows.map((row) => ({ row, p: locate(row.anchor, sha, parts) }))
    located.sort((a, b) => (a.p.index ?? -1) - (b.p.index ?? -1) || (a.p.y ?? 0) - (b.p.y ?? 0) || a.row.id - b.row.id)
    for (const { row, p } of located) {
      if (filter === '下書き' && row.state !== 'draft') continue
      if (filter === '未解決' && row.state !== 'draft' && row.state !== 'requested') continue
      const card = elem('article', '', 'rv-card')
      const id = `C-${row.id}`
      const t = parts.find((t) => t.index === p.index)
      const a = row.anchor
      card.append(elem('strong', `${id}　${place(a, p)}`), elem('span', states[row.state], 'btag'))
      if (row.request) card.append(elem('small', `依頼中 R-${row.request}`))
      if (row.consult) card.append(elem('small', `相談 R-${row.consult}`))
      if (labels[p.rule]) card.append(elem('p', labels[p.rule], 'rv-info'))
      if (quote(a)) card.append(elem('p', quote(a), 'rv-quote'))
      card.append(elem('p', row.text, 'rv-text'))
      const actions = elem('div', '', 'rv-actions')
      const change = (label: string, state: Row['state']) =>
        button(label, () => {
          if (editing?.id !== row.id || discard()) void write({ op: 'review-state', state }, row)
        })
      if (t) {
        const pin = hasPin(pdf, p)
          ? marker(
              t,
              id,
              () => {
                show()
                card.scrollIntoView({ block: 'nearest' })
                card.focus({ preventScroll: true })
              },
              'rv-pin',
            )
          : undefined
        if (pdf && pin && p.x !== undefined && p.y !== undefined) {
          pin.style.left = `${p.x * 100}%`
          pin.style.top = `${p.y * 100}%`
        }
        actions.append(
          button(p.rule === 'P4' ? `今の ${p.index} ページを見る` : 'その所へ', () => {
            jumpTo(body, t.node, pin)
          }),
        )
      }
      if (row.state === 'draft')
        actions.append(
          button('直す', () => {
            if (!discard()) return
            reset()
            editing = row
            anchor = a
            input.value = row.text
            editor()
          }),
          change('解決にする', 'resolved'),
          change('取り下げる', 'withdrawn'),
        )
      else if (row.state === 'requested')
        actions.append(
          change('解決にする', 'resolved'),
          change('取り下げる', 'withdrawn'),
          button('もう一度頼む', () => requestDialog(row)),
        )
      else actions.append(change('開き直す', 'draft'))
      card.dataset.comment = String(row.id)
      card.tabIndex = -1
      card.append(actions)
      list.append(card)
    }
    if (!list.childElementCount) list.append(elem('p', '該当するコメントはありません。', 'muted'))
  }
  function post(route: string, data: unknown) {
    return call(route, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify(data),
      signal,
    })
  }
  async function refresh(message = '') {
    const mine = ++generation
    try {
      const r = await post('notes', { path: `Reviews/${path}.review.md` })
      if (signal.aborted || mine !== generation) return
      const text = (r.data?.note as { text?: unknown })?.text
      if (r.status !== 404 && (r.status !== 200 || typeof text !== 'string')) throw Error()
      const next = typeof text === 'string' ? parse(text, pdf) : []
      if (next.some((r) => r.anchor.sha !== sha)) {
        for (const t of parts) {
          if (signal.aborted || mine !== generation) return
          await prepare(t, reader)
        }
      }
      if (signal.aborted || mine !== generation) return
      requestButton.disabled = false
      rows = next
      requests = typeof text === 'string' ? parseRequestRows(text) : []
      lanes.clear()
      draw()
      if (requests.some((r) => r.ticket && r.phase !== 'cancelled')) void loadLanes(mine)
      focusComment()
      status.textContent = message
    } catch {
      if (mine === generation) {
        rows = []
        requests = []
        draw()
        requestButton.disabled = true
        status.textContent = `${message} コメントを読み込めません。読み直してください。`
      }
    }
  }
  async function loadLanes(mine: number) {
    try {
      const result = await call('board', { method: 'GET', signal })
      if (signal.aborted || mine !== generation || result.status !== 200) return
      const board = result.data?.board as Board | undefined
      for (const column of board?.columns ?? []) {
        if (column.kind !== 'lane') continue
        for (const item of column.items)
          if (item.type === 'ticket' && !item.duplicate)
            lanes.set(item.id, column.name === 'Done' ? '完了' : column.name)
      }
      draw()
    } catch {
      /* 盤の取得が失敗してもコメントの操作を妨げない。 */
    }
  }
  function focusComment() {
    const target = /[?]comment=C-([1-9]\d*)$/.exec(location.hash)?.[1]
    if (!target) return
    const row = rows.find((r) => String(r.id) === target)
    if (!row) return
    filter = 'すべて'
    draw()
    show()
    const card = list.querySelector<HTMLElement>(`[data-comment="${target}"]`)
    card?.scrollIntoView({ block: 'nearest' })
    card?.focus({ preventScroll: true })
  }
  async function write(data: Record<string, unknown>, row?: Row) {
    if (busy) return
    if (data.text !== undefined && (!input.value.trim() || Array.from(input.value).length > 2000)) {
      status.textContent = '本文は1〜2,000字で入力してください。'
      return
    }
    const payload = { ...data, path, id: row?.id, rev: row?.rev }
    const key = JSON.stringify(payload)
    const op_id = attempts.get(key) ?? crypto.randomUUID()
    attempts.set(key, op_id)
    busy = true
    side.inert = true
    side.scrollTop = 0
    status.textContent = '保存中…'
    try {
      const { data: r } = await post('board/apply', { ...payload, op_id })
      if (signal.aborted) return
      if (!r?.result) throw Error()
      attempts.delete(key)
      if (r.result === 'applied') {
        if (editing && editing.id === row?.id && data.op === 'review-state') reset()
        if (data.op !== 'review-state') reset()
        await refresh('保存しました。')
      } else if (r.result === 'conflict')
        await refresh('先に更新されていました。最新の内容を確認してから直してください。')
      else
        status.textContent =
          r.result === 'held'
            ? '保存を保留しました。コメントノートの競合や容量を確認してください。'
            : '保存できませんでした。入力を確認してください。'
    } catch {
      status.textContent = '保存結果を確認できません。読み直すか、同じ内容で再試行してください。'
    } finally {
      busy = false
      side.inert = false
    }
  }
  function closeDialog() {
    dialog?.remove()
    dialog = undefined
  }
  function modal(title: string) {
    closeDialog()
    const overlay = elem('div', '', 'rv-overlay')
    const box = elem('section', '', 'rv-dialog')
    box.setAttribute('role', 'dialog')
    box.setAttribute('aria-modal', 'true')
    box.setAttribute('aria-label', title)
    box.append(elem('h2', title))
    overlay.append(box)
    overlay.onclick = (e) => {
      if (e.target === overlay && !busy) closeDialog()
    }
    panel.append(overlay)
    box.tabIndex = -1
    box.focus({ preventScroll: true })
    dialog = overlay
    return box
  }
  async function delivery(op: 'retry' | 'cancel' | 'recover', r: RequestRow) {
    if (busy) return
    busy = true
    closeDialog()
    status.textContent = '確認中…'
    try {
      const response = await post('board/review', { op, path, id: r.id, digest: r.digest })
      await refresh(
        response.status === 200 && response.data?.result === 'applied'
          ? '依頼の状態を更新しました。'
          : requestError(1, response.data?.error),
      )
    } catch {
      await refresh('結果を確認できません。依頼の状態を確認してください。')
    } finally {
      busy = false
    }
  }
  function savedDialog(r: RequestRow) {
    const box = modal(`依頼 R-${r.id} の全文`)
    box.append(elem('pre', r.text, 'rv-request-text'))
    if (r.phase === 'pending')
      box.append(
        button('この内容でもう一度送る', () => void delivery('retry', r), 'rv-save'),
        button('依頼を取り消す', () => void delivery('cancel', r)),
      )
    else if (r.phase === 'sending') box.append(button('到達を照合', () => void delivery('recover', r)))
    box.append(button('閉じる', closeDialog))
  }
  function requestDialog(initial?: Row) {
    if (busy) return
    const box = modal('まとめて頼む')
    const form = elem('div', '', 'rv-request-form')
    const error = elem('p', '', 'rv-info')
    error.setAttribute('role', 'status')
    const mode = elem('select')
    mode.setAttribute('aria-label', '宛先')
    for (const [value, label] of [
      ['consult', 'コハコに相談する'],
      ['fix', '担当に修正を頼む'],
    ]) {
      const option = elem('option', label)
      option.value = value
      mode.append(option)
    }
    const selected = new Set(requestSelection(rows).map((r) => r.id))
    if (initial) selected.add(initial.id)
    const choices = elem('fieldset')
    choices.append(elem('legend', '入れるコメント'))
    for (const r of rows.filter((r) => r.state === 'draft' || r.state === 'requested')) {
      const label = elem('label')
      const check = elem('input')
      check.type = 'checkbox'
      check.checked = selected.has(r.id)
      check.onchange = () => {
        if (check.checked) selected.add(r.id)
        else selected.delete(r.id)
      }
      label.append(check, document.createTextNode(` C-${r.id} ${states[r.state]}：${r.text}`))
      choices.append(label)
    }
    const ticket = elem('input')
    ticket.placeholder = '票番号（任意）'
    ticket.setAttribute('aria-label', '票番号')
    const origin = history.state as { reviewTicket?: unknown } | null
    if (typeof origin?.reviewTicket === 'string') ticket.value = origin.reviewTicket
    const message = elem('textarea')

    message.placeholder = 'ひとこと（任意）'
    message.setAttribute('aria-label', 'ひとこと')
    const next = button('渡る文を確認', () => void preview(), 'rv-save')
    form.append(
      mode,
      choices,
      ticket,
      message,
      elem('p', '相談だけでは票を動かしません。ひとことや後の会話で明示すれば、コハコに差し戻しを頼めます。'),
      error,
      next,
      button('やめる', closeDialog),
    )
    box.append(form)
    async function preview() {
      if (busy) return
      const items = rows.filter((r) => selected.has(r.id)).map(({ id, rev }) => ({ id, rev }))
      if (items.length < 1 || items.length > 30) {
        error.textContent = requestError(items.length, '')
        return
      }
      if ([...message.value].length > 500) {
        error.textContent = 'ひとことは500字までです。'
        return
      }
      if (ticket.value && !/^BOXP-[1-9]\d{0,5}$/.test(ticket.value)) {
        error.textContent = '票番号を BOXP-1235 の形で入力するか、空欄にしてください。'
        return
      }
      const selection = { path, sha, items, mode: mode.value, ticket: ticket.value, message: message.value }
      busy = true
      form.inert = true
      next.disabled = true
      error.textContent = '確認中…'
      try {
        const response = await post('board/review', { ...selection, op: 'preview' })
        const data = response.data
        if (
          response.status !== 200 ||
          !data ||
          typeof data.id !== 'number' ||
          typeof data.digest !== 'string' ||
          typeof data.text !== 'string'
        ) {
          error.textContent = requestError(items.length, data?.error)
          await refresh()
          return
        }
        if (new TextEncoder().encode(data.text).length > 48000) {
          error.textContent = requestError(items.length, 'too_large')
          return
        }
        form.hidden = true
        const confirmation = elem('div')
        confirmation.append(elem('h3', 'コハコへ渡る文'), elem('pre', data.text, 'rv-request-text'))
        const send = button('この内容で頼む', () => void submit(), 'rv-save')
        confirmation.append(
          send,
          button('選択に戻る', () => {
            confirmation.remove()
            form.hidden = false
          }),
          button('やめる', closeDialog),
        )
        box.append(confirmation)
        send.focus({ preventScroll: true })
        async function submit() {
          if (busy) return
          busy = true
          send.disabled = true
          try {
            const result = await post('board/review', { ...selection, op: 'send', id: data?.id, digest: data?.digest })
            closeDialog()
            await refresh(
              result.status === 200 && result.data?.result === 'applied'
                ? 'コハコの会話に届きました。担当への依頼結果は会話で確認してください。'
                : requestError(items.length, result.data?.error),
            )
          } catch {
            closeDialog()
            await refresh('結果を確認できません。依頼の状態を確認してください。')
          } finally {
            busy = false
          }
        }
      } catch {
        error.textContent = '確認できません。読み直してください。'
        await refresh()
      } finally {
        busy = false
        form.inert = false
        next.disabled = false
      }
    }
  }
  function escapePanel() {
    if (dialog) {
      closeDialog()
      return true
    }
    if (side.hidden) return false
    if (anchor || picking) {
      if (discard()) reset()
    } else hide()
    return true
  }
  panel.addEventListener(
    'click',
    (e) => {
      if (e.target === chat && !side.hidden) hide()
    },
    { capture: true, signal },
  )
  document.getElementById('nc-sel')?.addEventListener('click', hide, { signal })
  window.addEventListener(
    'keydown',
    (e) => {
      if (e.key !== 'Escape' || !dialog) return
      e.preventDefault()
      e.stopPropagation()
      closeDialog()
    },
    { capture: true, signal },
  )
  window.addEventListener(
    'beforeunload',
    (e) => {
      if (dirty() || busy) {
        e.preventDefault()
        e.returnValue = true
      }
    },
    { signal },
  )
  editor()
  void refresh()
  return {
    discard,
    focusComment,
    escape: escapePanel,
    destroy() {
      controller.abort()
      closeDialog()
      hide()
      panel.classList.remove('rv-picking')
      side.remove()
      open.remove()
      select.remove()
      body.querySelectorAll('.rv-add,.rv-add-page,.rv-pin,.rv-point').forEach((e) => {
        e.remove()
      })
    },
  }
}
