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
import './review.css'

type Call = (path: string, init: RequestInit) => Promise<{ status: number; data: Record<string, unknown> | null }>
const states = { draft: '下書き', resolved: '解決', withdrawn: '取り下げ' }
type Row = { id: number; rev: number; state: keyof typeof states; text: string; anchor: Anchor }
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
  side.append(head, status, edit, filters, list, elem('small', '保存しても、コハコにも担当にも渡りません。'))
  panel.append(side)
  let rows: Row[] = [],
    filter = '未解決',
    editing: Row | undefined,
    anchor: Anchor | undefined,
    picking = false,
    busy = false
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
    const located = rows.map((row) => ({ row, p: locate(row.anchor, sha, parts) }))
    located.sort((a, b) => (a.p.index ?? -1) - (b.p.index ?? -1) || (a.p.y ?? 0) - (b.p.y ?? 0) || a.row.id - b.row.id)
    for (const { row, p } of located) {
      if (filter !== 'すべて' && row.state !== 'draft') continue
      const card = elem('article', '', 'rv-card')
      const id = `C-${row.id}`
      const t = parts.find((t) => t.index === p.index)
      const a = row.anchor
      card.append(elem('strong', `${id}　${place(a, p)}`), elem('span', states[row.state], 'btag'))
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
      else actions.append(change('開き直す', 'draft'))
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
      rows = next
      draw()
      status.textContent = message
    } catch {
      if (mine === generation) status.textContent = `${message} コメントを読み込めません。読み直してください。`
    }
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
  function escapePanel() {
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
    escape: escapePanel,
    destroy() {
      controller.abort()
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
