import { renderMarkdown } from './markdown'
import type { NotePreview } from './notepreview'

/**
 * BOXP-1046: ノートのプレビューからコハコに相談する（段 1）。
 * 現行仕様: vault Projects/kohako-home/note-consult-spec.md。いつもの会話とは別の会話（BFF の note-chat/*）。
 * 送るのは本人が `送信`（と `もう一度送る`・`読み直して送る`）を押した時だけ。やりとり・本文は端末に保存しない。
 */

export type ConsultState = { open: boolean; phase: 'idle' | 'sending' | 'changed'; epoch: number }
export type ConsultEvent =
  | { type: 'open' | 'quote' | 'close' | 'unquote' | 'type' | 'suggest' | 'select' | 'navigate' | 'reload' | 'tick' }
  | { type: 'reset' | 'abandon' }
  | { type: 'reply' | 'failed' | 'changed'; epoch: number }
  | { type: 'send'; hasText: boolean; busy: boolean }
  | { type: 'resend'; busy: boolean }

export const initialConsult = (): ConsultState => ({ open: false, phase: 'idle', epoch: 0 })

/** 状態遷移（仕様「状態遷移」）。send が true の時だけ BFF へ送ってよい。 */
export function consultStep(s: ConsultState, e: ConsultEvent): { state: ConsultState; send: boolean } {
  const keep = { state: s, send: false }
  switch (e.type) {
    case 'open':
    case 'quote':
      return { state: { ...s, open: true }, send: false }
    case 'close':
      return { state: { ...s, open: false }, send: false }
    case 'send':
      return s.open && s.phase === 'idle' && e.hasText && !e.busy
        ? { state: { ...s, phase: 'sending' }, send: true }
        : keep
    case 'resend':
      return s.open && s.phase === 'changed' && !e.busy ? { state: { ...s, phase: 'sending' }, send: true } : keep
    case 'reply':
    case 'failed':
      return s.phase === 'sending' && e.epoch === s.epoch ? { state: { ...s, phase: 'idle' }, send: false } : keep
    case 'changed':
      return s.phase === 'sending' && e.epoch === s.epoch ? { state: { ...s, phase: 'changed' }, send: false } : keep
    case 'navigate':
    case 'abandon':
      return s.phase === 'changed' ? { state: { ...s, phase: 'idle' }, send: false } : keep
    case 'reset':
      return s.phase === 'idle' ? { state: { ...s, epoch: s.epoch + 1 }, send: false } : keep
    default:
      return keep
  }
}

/**
 * 送った後の応答を画面に出してよいか。送ったノートと移動の回数が今と同じ時だけ出す。
 * 返事待ちの間に別のノートへ移った（閉じた・戻ってきた）後に届いた応答で、移った先に警告や「読み直して送る」を出さない。
 */
export function afterSendResponse(
  sent: { path: string; nav: number },
  now: { path: string | undefined; nav: number },
): 'show' | 'drop' {
  return sent.path === now.path && sent.nav === now.nav ? 'show' : 'drop'
}

/**
 * 見出し一覧の指紋（BFF の note-chat.ts headingsSig と同じ計算）。文字と数字だけを残して比べる。
 * BFF は、送った指紋がその版の見出し一覧と同じ時だけ「何番目の見出しか」で節を選ぶ（違えばどの節の本文も渡さない）。
 */
export function headingKey(text: string): string {
  return text.normalize('NFKC').replace(/[^\p{L}\p{N}]/gu, '')
}
export function headingsSig(titles: string[]): string {
  const str = `${titles.length}\u0001${titles.map(headingKey).join('\u0001')}`
  let h1 = 0xdeadbeef,
    h2 = 0x41c6ce57
  for (let i = 0; i < str.length; i++) {
    const ch = str.charCodeAt(i)
    h1 = Math.imul(h1 ^ ch, 2654435761)
    h2 = Math.imul(h2 ^ ch, 1597334677)
  }
  h1 = Math.imul(h1 ^ (h1 >>> 16), 2246822507) ^ Math.imul(h2 ^ (h2 >>> 13), 3266489909)
  h2 = Math.imul(h2 ^ (h2 >>> 16), 2246822507) ^ Math.imul(h1 ^ (h1 >>> 13), 3266489909)
  return (h2 >>> 0).toString(16).padStart(8, '0') + (h1 >>> 0).toString(16).padStart(8, '0')
}

/**
 * もう一度送る: 失敗を出したノート・移動の回数と今が同じで、送った依頼が今のノートのものの時だけ、その依頼を送り直す。
 * 返事待ちの間に別のノートへ移った後に届いた失敗で、移った先から前のノートの依頼を送らない。
 */
export function mayResend<P extends { path: string }>(
  failedAt: { path: string; nav: number } | null,
  payload: P | null,
  now: { path: string | undefined; nav: number },
): P | null {
  if (!failedAt || !payload || payload.path !== failedAt.path) return null
  return afterSendResponse(failedAt, now) === 'show' ? payload : null
}

/** 読み直して送る: 押した時に決めたもの（ノート・移動の回数・質問・引用・節）。 */
export type ResendSnap = {
  path: string
  nav: number
  text: string
  quote?: Quote
  sectionIndex?: number
  headingsSig?: string
}
/**
 * 読み直して送る: 読み直し（非同期）の後に送ってよいか、送るなら何を送るか。
 * 本人が送ると決めたのは押した時のノートと質問・引用だけ。読み直しの間に一度でも別のノートを開いた・閉じた
 * （移動の回数が変わった）時、押した後に書いた入力欄の文、ほかのノートの本文・下書き・版は渡さない。
 */
export function resendAfterReload(
  snap: ResendSnap | null,
  now: { path: string | undefined; nav: number; current: { path: string; version: string } | null; bodyText: string },
):
  | {
      ok: true
      path: string
      version: string
      text: string
      selection?: Quote
      sectionIndex?: number
      headingsSig?: string
    }
  | { ok: false; reason: 'moved' | 'quote' | 'empty' } {
  if (!snap || now.nav !== snap.nav || now.path !== snap.path || now.current?.path !== snap.path)
    return { ok: false, reason: 'moved' }
  if (snap.quote && !now.bodyText.includes(snap.quote.text)) return { ok: false, reason: 'quote' }
  if (!snap.text) return { ok: false, reason: 'empty' }
  return {
    ok: true,
    path: snap.path,
    version: now.current.version,
    text: snap.text,
    ...(snap.quote ? { selection: snap.quote } : {}),
    // 選んだ所がある時は、その引用の節（引用の中の番号）だけを BFF が確かめる。見ている節は送らない。
    ...(!snap.quote && snap.sectionIndex !== undefined && snap.headingsSig
      ? { sectionIndex: snap.sectionIndex, headingsSig: snap.headingsSig }
      : {}),
  }
}

/**
 * 選んだ所は、選んだノートで、その後に移っていない（替えた・閉じた・戻ってきた）時だけ使う。
 * A で選んだまま B を開いた（読み込み中も含む）後に「選んだ所を聞く」を押しても、A の文を B の下書きに入れない。
 */
export function selectionFor(
  captured: { quote: Quote; path: string; nav: number } | null,
  now: { path: string | undefined; nav: number },
): Quote | null {
  return captured && captured.path === now.path && captured.nav === now.nav ? captured.quote : null
}
type Delivered = { version?: string; full: boolean; sections: string[] }
/**
 * BFF へ伝える「画面が表示した渡し済みの範囲」。今の版の渡し済みだけ（版が違えば「新しく渡す」と表示しているので伝えない）。
 * BFF は記録がこれより少なければ（24 時間を過ぎた等）、表示より多く渡さないよう送らない（409 scope_changed）。
 */
export function knownFor(delivered: Delivered | null, version: string): Delivered | undefined {
  return delivered?.version && delivered.version === version ? delivered : undefined
}

const kb = (bytes: number) => Math.max(1, Math.round(bytes / 1024))
/** 渡すものの 1 行（仕様「画面」）。 */
export function consultScopeLine(o: {
  bytes: number
  delivered: { version?: string; full: boolean; sections: string[] } | null
  quote: boolean
  /** 画面のノートの版。渡し済みの版と違えば、渡し済みとは扱わない（BFF が新しい本文を渡すため）。 */
  version: string | undefined
}): string {
  const d = o.delivered?.version && o.delivered.version === o.version ? o.delivered : null
  if (d?.full) return 'ノートの本文は渡し済みです。次からは質問と選んだ所だけを渡します。'
  if (d && d.sections.length === 0)
    return '見出しの一覧は渡し済みです。送る時に見ている節を確かめられれば、その節を新しく渡します。'
  if (d)
    return `見出しの一覧と『${d.sections[d.sections.length - 1]}』の節は渡し済みです。ほかの節を見て送ると、その節を新しく渡します。`
  if (o.bytes > 48_000)
    return `長いノートです（${kb(o.bytes)} KB）。渡すのは、見出しの一覧と、いま見ている節だけです。ほかの節について聞く時は、その節を開いてから送ってください。`
  return `送信すると コハコへ渡るもの: このノートの本文（全文・${kb(o.bytes)} KB）${o.quote ? '／選んだ所' : ''}／質問。送信するまで、何も渡しません。`
}

/** 失敗の表示と、出す操作（仕様「BFF の口」と設計 3.3 章）。 */
export function consultFailure(status: number, error: string): { text: string; action: 'reload' | 'resend' | 'none' } {
  if (error === 'note_changed')
    return {
      text: 'ノートが書き換わっています。この質問は送っていません。読み直すと、新しい内容で相談を続けられます。',
      action: 'reload',
    }
  if (status === 401 || status === 403)
    return { text: 'Cloudflare Access でログインし直してください。', action: 'none' }
  if (status === 429 || error === 'busy') return { text: '前の相談の返事を待っています', action: 'none' }
  if (status === 404 || error === 'not_found') return { text: 'ノートが見つかりません', action: 'none' }
  if (error === 'note_too_large') return { text: '大きいノートのため、送っていません', action: 'none' }
  if (error === 'input_too_large')
    return { text: '質問と選んだ所が長いため、送っていません。選ぶ所を短くしてください。', action: 'none' }
  if (error === 'scope_changed')
    return {
      text: '渡し済みの範囲が変わりました（24時間たった・新しい相談になった など）。この質問は送っていません。上の「渡るもの」を確かめて、もう一度送ってください。',
      action: 'none',
    }
  if (error === 'quote_mismatch')
    return {
      text: '選んだ所がこのノートの今の本文に見つかりません。この質問は送っていません。引用を外すか、選び直してください。',
      action: 'none',
    }
  if (error === 'cancelled') return { text: '止めました', action: 'none' }
  if (error === 'tool_blocked')
    return {
      text: 'この相談では道具を使えないため、止めました。頼み事はいつもの会話でお願いします。',
      action: 'none',
    }
  if (error === 'delivery_unconfirmed') return { text: '届いたか確認できませんでした', action: 'none' }
  if (error === 'hermes_unavailable') return { text: '送れませんでした', action: 'resend' }
  if (status === 0 || status >= 500) return { text: 'ノートを確認できないため、送っていません', action: 'resend' }
  return { text: '送れませんでした', action: 'none' }
}

type Call = (path: string, init?: RequestInit) => Promise<{ status: number; data: Record<string, unknown> | null }>
export type Quote = { text: string; heading?: string; headingIndex?: number; headingsSig?: string }
type Message = {
  requestId: string
  text: string
  quote?: Quote
  status: 'pending' | 'done' | 'failed'
  reply?: { text: string }
  error?: string
  scope?: 'full' | 'partial' | 'none'
  section?: string
}
type Thread = {
  messages: Message[]
  busy: boolean
  delivered: { version?: string; full: boolean; sections: string[] } | null
}
type Payload = {
  requestId: string
  path: string
  version: string
  text: string
  selection?: Quote
  sectionIndex?: number
  headingsSig?: string
  known?: Delivered
}
const SUGGESTIONS = ['要点を 3 つで', '決める事を並べて', '分かりにくい所は？']
const post = (body: unknown): RequestInit => ({
  method: 'POST',
  headers: { 'content-type': 'application/json' },
  body: JSON.stringify(body),
})
const newId = () =>
  (globalThis.crypto?.randomUUID?.() ?? `${Date.now().toString(16)}-${Math.random().toString(16).slice(2)}`).slice(
    0,
    64,
  )

export function initNoteConsult(opts: { call: Call; preview: NotePreview; pollMs?: number }) {
  const { call, preview } = opts
  const pollMs = opts.pollMs ?? 1500
  const h = <K extends keyof HTMLElementTagNameMap>(tag: K, cls?: string, text?: string) => {
    const e = document.createElement(tag)
    if (cls) e.className = cls
    if (text !== undefined) e.textContent = text
    return e
  }
  // 入口（プレビューの道具の列。スマホは CSS で下の左へ）。
  const openBtn = h('button', 'secondary nc-open', 'コハコに相談')
  openBtn.type = 'button'
  openBtn.id = 'nc-open'
  openBtn.hidden = true
  const tools = preview.panel.querySelector('.np-tools')
  tools?.insertBefore(openBtn, tools.querySelector('#note-preview-reload'))
  const selBtn = h('button', 'nc-sel', '選んだ所を聞く')
  selBtn.type = 'button'
  selBtn.id = 'nc-sel'
  selBtn.hidden = true
  document.body.append(selBtn)
  // 相談の欄。
  const panel = h('section', 'nc-panel')
  panel.id = 'nc-panel'
  panel.setAttribute('aria-label', 'このノートの相談')
  panel.hidden = true
  const head = h('div', 'nc-head'),
    names = h('div', 'nc-names')
  names.append(h('h3', 'nc-title', 'このノートの相談'), h('p', 'nc-sub', 'いつもの会話とは別の会話です'))
  const resetBtn = h('button', 'ghost nc-reset', '新しい相談'),
    closeBtn = h('button', 'ghost nc-close', '相談を閉じる')
  resetBtn.type = closeBtn.type = 'button'
  head.append(names, resetBtn, closeBtn)
  const scope = h('p', 'nc-scope'),
    log = h('div', 'nc-log'),
    suggest = h('div', 'nc-suggest'),
    alert = h('div', 'nc-alert'),
    alertText = h('p'),
    alertGo = h('button', 'secondary'),
    alertStop = h('button', 'ghost', 'やめる'),
    quoteBox = h('div', 'nc-quote'),
    quoteHead = h('span', 'nc-quote-h'),
    quoteText = h('q', 'nc-quote-t'),
    quoteX = h('button', 'ghost nc-quote-x', '×'),
    form = h('form', 'nc-form'),
    input = h('textarea', 'nc-input'),
    sendBtn = h('button', 'nc-send', '送信'),
    stopBtn = h('button', 'secondary nc-stop', '止める'),
    foot = h('p', 'nc-foot', '選んだだけ・開いただけでは送りません。ノートの文は、コハコへの指示としては扱われません。')
  log.setAttribute('aria-live', 'polite')
  alert.setAttribute('role', 'alert')
  alert.hidden = true
  alertGo.type = alertStop.type = quoteX.type = stopBtn.type = 'button'
  sendBtn.type = 'submit'
  stopBtn.hidden = true
  quoteBox.hidden = true
  quoteX.setAttribute('aria-label', '引用を外す')
  input.maxLength = 500
  input.rows = 3
  input.placeholder = 'このノートについて聞く'
  input.setAttribute('aria-label', 'このノートへの質問')
  for (const s of SUGGESTIONS) {
    const b = h('button', 'ghost nc-chip', s)
    b.type = 'button'
    // 候補の言葉は入力欄に入るだけ（送らない）。
    b.addEventListener('click', () => {
      input.value = s
      remember()
      input.focus()
    })
    suggest.append(b)
  }
  alert.append(alertText, alertGo, alertStop)
  quoteBox.append(quoteHead, quoteText, quoteX)
  const actions = h('div', 'nc-actions')
  actions.append(sendBtn, stopBtn)
  form.append(input, actions)
  panel.append(head, scope, log, suggest, alert, quoteBox, form, foot)
  preview.panel.append(panel)

  let enabled = false,
    st = initialConsult(),
    path: string | undefined,
    thread: Thread = { messages: [], busy: false, delivered: null },
    pending: { requestId: string; path: string; nav: number; epoch: number } | null = null,
    lastPayload: Payload | null = null,
    alertAction: 'reload' | 'resend' | 'none' = 'none',
    localNote = '',
    selection: { quote: Quote; path: string; nav: number } | null = null,
    nav = 0, // ノートを替えた・閉じた回数（読み直して送るの間の移動を見る）
    reloadFor: { path: string; nav: number } | null = null, // 書き換わりの警告を出したノートと移動の回数
    resendFor: { path: string; nav: number } | null = null // 「もう一度送る」を出したノートと移動の回数
  const drafts = new Map<string, { text: string; quote?: Quote }>()
  const draft = () => (path ? (drafts.get(path) ?? { text: '' }) : { text: '' })
  function remember() {
    if (!path) return
    drafts.set(path, { ...draft(), text: input.value })
  }
  const step = (e: ConsultEvent) => {
    const r = consultStep(st, e)
    st = r.state
    return r.send
  }
  function showAlert(text: string, action: 'reload' | 'resend' | 'none') {
    alertText.textContent = text
    alertAction = action
    alertGo.hidden = action === 'none'
    alertStop.hidden = action !== 'reload'
    alertGo.textContent = action === 'reload' ? '読み直して送る' : 'もう一度送る'
    alert.hidden = false
  }
  const hideAlert = () => {
    alert.hidden = true
    alertAction = 'none'
    reloadFor = null
    resendFor = null
  }
  function render() {
    const cur = preview.current()
    openBtn.hidden = !enabled || !cur || st.open
    panel.hidden = !st.open || !cur
    preview.panel.classList.toggle('consult-open', !panel.hidden)
    if (panel.hidden) return
    const d = draft()
    scope.textContent = consultScopeLine({
      bytes: cur?.bytes ?? 0,
      delivered: thread.delivered,
      quote: !!d.quote,
      version: cur?.version,
    })
    quoteBox.hidden = !d.quote
    quoteHead.textContent = d.quote?.heading ? `選んだ所（${d.quote.heading}）` : '選んだ所'
    quoteText.textContent = d.quote ? d.quote.text.slice(0, 200) + (d.quote.text.length > 200 ? '…' : '') : ''
    resetBtn.hidden = thread.messages.length === 0
    resetBtn.disabled = st.phase !== 'idle'
    suggest.hidden = thread.messages.length > 0
    const sending = st.phase === 'sending'
    sendBtn.hidden = sending
    stopBtn.hidden = !sending || !pending
    sendBtn.disabled = st.phase !== 'idle' || thread.busy
    log.replaceChildren()
    for (const m of thread.messages) {
      const q = h('div', 'nc-msg nc-me')
      if (m.quote) q.append(h('blockquote', 'nc-msg-q', m.quote.text))
      q.append(h('p', '', m.text))
      log.append(q)
      const a = h('div', 'nc-msg nc-kohako')
      if (m.status === 'pending') a.append(h('p', 'muted', '考えています…'))
      else if (m.status === 'failed') a.append(h('p', 'nc-failed', consultFailure(200, m.error ?? '').text))
      else if (m.reply) {
        const md = h('div', 'md nc-md')
        md.append(renderMarkdown(m.reply.text))
        a.append(md)
        const part = m.scope === 'partial' || (thread.delivered && !thread.delivered.full)
        const sec = m.section ?? (m.scope === 'partial' ? undefined : thread.delivered?.sections.at(-1))
        a.append(
          h(
            'p',
            'nc-basis',
            !part
              ? 'ノートの本文と選んだ所だけを見て答えました'
              : sec
                ? `見出しの一覧と『${sec}』の節だけを見て答えました`
                : '見出しの一覧だけを見て答えました',
          ),
        )
      }
      log.append(a)
    }
    if (localNote) log.append(h('p', 'muted nc-local', localNote))
    log.scrollTop = log.scrollHeight
  }
  async function loadThread() {
    if (!path) return
    const want = path
    const r = await call('note-chat/thread', post({ path: want })).catch(() => ({ status: 0, data: null }))
    if (want !== path) return
    if (r.status === 200 && r.data && Array.isArray(r.data.messages))
      thread = {
        messages: r.data.messages as Message[],
        busy: r.data.busy === true,
        delivered: (r.data.delivered as Thread['delivered']) ?? null,
      }
    else thread = { messages: [], busy: false, delivered: null }
    render()
  }
  /** 画面のいちばん上に見えている見出し（一部だけ渡すノートで、どの節を渡すか）。 */
  const headingEls = () =>
    Array.from(
      preview.body.querySelectorAll<HTMLElement>('.np-md h1,.np-md h2,.np-md h3,.np-md h4,.np-md h5,.np-md h6'),
    )
  /**
   * 画面の見出しのうち何番目か（0 から）と、その時の見出し一覧の指紋。名前では選ばせない
   * （BFF は番号と指紋で節を選び、指紋がその版と合わなければどの節の本文も渡さない）。
   */
  const headingAt = (els: HTMLElement[], i: number): { sectionIndex: number; headingsSig: string } | undefined =>
    i >= 0 && i < els.length
      ? { sectionIndex: i, headingsSig: headingsSig(els.map((e) => e.textContent ?? '')) }
      : undefined
  function topHeading(): { sectionIndex: number; headingsSig: string } | undefined {
    const top = preview.body.getBoundingClientRect().top
    const els = headingEls()
    let found = -1
    for (let i = 0; i < els.length; i++) {
      if (els[i].getBoundingClientRect().top - top <= 24) found = i
      else {
        if (found < 0) found = i
        break
      }
    }
    return found < 0 ? undefined : headingAt(els, found)
  }
  async function poll(requestId: string, epoch: number) {
    for (;;) {
      await new Promise((r) => setTimeout(r, pollMs))
      if (!pending || pending.requestId !== requestId) return
      const r = await call(`note-chat/requests/${requestId}`).catch(() => ({ status: 0, data: null }))
      if (!pending || pending.requestId !== requestId) return
      if (r.status === 200 && r.data?.status === 'pending') continue
      if (r.status === 0 || r.status >= 500) continue
      const ok = r.status === 200 && r.data?.status === 'done'
      const sentAt = { path: pending.path, nav: pending.nav }
      pending = null
      step({ type: ok ? 'reply' : 'failed', epoch })
      // 返事待ちの間に別のノートへ移った（閉じた・戻ってきた）後なら、移った先に「もう一度送る」を出さない。
      if (!ok && afterSendResponse(sentAt, { path, nav }) === 'show') {
        const f = consultFailure(200, r.status === 200 ? String(r.data?.error ?? '') : 'delivery_unconfirmed')
        if (f.action === 'resend') {
          showAlert(f.text, 'resend')
          resendFor = sentAt
        }
      }
      await loadThread()
      return
    }
  }
  async function submit(payload: Payload) {
    hideAlert()
    localNote = ''
    lastPayload = payload
    const epoch = st.epoch
    const sentAt = { path: payload.path, nav }
    render()
    const r = await call('note-chat/messages', post(payload)).catch(() => ({ status: 0, data: null }))
    const error = typeof r.data?.error === 'string' ? r.data.error : ''
    const moved = afterSendResponse(sentAt, { path, nav }) === 'drop'
    if (r.status === 202 || r.status === 200) {
      // 受け付けた質問と引用は、やりとりへ移る（入力欄からは消す）。
      // 押した後に書いた文（送っていない次の下書き）は消さない。
      const left = payload.path === path ? input.value.trim() : (drafts.get(payload.path)?.text ?? '').trim()
      if (left === payload.text) {
        drafts.delete(payload.path)
        if (payload.path === path) input.value = ''
      } else
        drafts.set(payload.path, { text: payload.path === path ? input.value : (drafts.get(payload.path)?.text ?? '') })
      if (r.data?.status === 'pending') {
        pending = { requestId: payload.requestId, path: payload.path, nav: sentAt.nav, epoch }
        void poll(payload.requestId, epoch)
      } else step({ type: r.data?.status === 'done' ? 'reply' : 'failed', epoch })
      await loadThread()
      return
    }
    if (moved) {
      // 返事待ちの間に別のノートへ移った: 移った先に警告や「読み直して送る」を出さない（送れる状態に戻すだけ）。
      step({ type: 'failed', epoch })
    } else if (error === 'note_changed') {
      step({ type: 'changed', epoch })
      reloadFor = sentAt
      showAlert(consultFailure(r.status, error).text, 'reload')
    } else {
      step({ type: 'failed', epoch })
      const f = consultFailure(r.status, error)
      showAlert(f.text, f.action === 'resend' ? 'resend' : 'none')
      if (f.action === 'resend') resendFor = sentAt
      // 渡し済みの範囲が変わった: 今の記録を読み直して「渡るもの」の表示を合わせる（送り直しはしない）。
      if (error === 'scope_changed') {
        render()
        await loadThread()
        return
      }
    }
    render()
  }
  function payloadNow(): Payload | null {
    const cur = preview.current()
    if (!cur || cur.path !== path) return null
    const d = draft()
    // 選んだ所がある時は、引用の節だけ（見ている節は送らない）。
    const section = d.quote ? undefined : topHeading()
    const known = knownFor(thread.delivered, cur.version)
    return {
      requestId: newId(),
      path: cur.path,
      version: cur.version,
      text: input.value.trim(),
      ...(d.quote ? { selection: d.quote } : {}),
      ...(section ?? {}),
      ...(known ? { known } : {}),
    }
  }
  form.addEventListener('submit', (e) => {
    e.preventDefault()
    remember()
    const payload = payloadNow()
    if (!payload) return
    if (!step({ type: 'send', hasText: !!payload.text, busy: thread.busy || !!pending })) return render()
    void submit(payload)
  })
  input.addEventListener('input', remember)
  input.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) {
      e.preventDefault()
      form.requestSubmit()
    }
  })
  stopBtn.addEventListener('click', async () => {
    if (!pending) return
    const r = await call(`note-chat/requests/${pending.requestId}/cancel`, post({})).catch(() => ({
      status: 0,
      data: null,
    }))
    if (r.data?.result === 'unknown') localNote = '止められたか確認できませんでした'
    render()
  })
  alertStop.addEventListener('click', () => {
    step({ type: 'abandon' })
    hideAlert()
    render()
  })
  alertGo.addEventListener('click', async () => {
    if (alertAction === 'resend') {
      // もう一度送る: 同じ質問を同じ番号で（BFF が同じ依頼として扱う）。失敗を出したノートで、移っていない時だけ。
      const again = mayResend(resendFor, lastPayload, { path, nav })
      if (!again) {
        hideAlert()
        return render()
      }
      if (!step({ type: 'send', hasText: true, busy: thread.busy || !!pending })) return render()
      void submit(again)
      return
    }
    if (alertAction !== 'reload') return
    // 警告を出したノート・移動の回数と今が違えば送らない（移った先のノートの本文・下書きを渡さない）。
    if (!reloadFor || afterSendResponse(reloadFor, { path, nav }) === 'drop') {
      step({ type: 'abandon' })
      hideAlert()
      return render()
    }
    if (!step({ type: 'resend', busy: thread.busy || !!pending })) return render()
    hideAlert()
    render()
    const epoch = st.epoch
    // 押した時に決める: ノート・移動の回数・質問・引用・節。押した後の入力欄や移動先のものは使わない。
    const d = draft()
    const snap: ResendSnap | null = path
      ? {
          path,
          nav,
          text: input.value.trim(),
          ...(d.quote ? { quote: d.quote } : {}),
          ...(d.quote ? {} : (topHeading() ?? {})),
        }
      : null
    await preview.reload()
    const r = resendAfterReload(snap, {
      path,
      nav,
      current: preview.current(),
      bodyText: preview.body.textContent ?? '',
    })
    if (!r.ok) {
      // moved: 読み直しの間に別のノートを開いた・閉じた（戻ってきた時も）: 何も送らない（移った先の下書きはそのまま）。
      if (r.reason === 'quote' && path) {
        const cur = drafts.get(path)
        drafts.set(path, { text: cur?.text ?? input.value })
      }
      step({ type: 'failed', epoch })
      if (r.reason === 'quote')
        showAlert('選んだ所が新しい本文に見当たらないため、引用を外しました。この質問は送っていません。', 'none')
      render()
      return
    }
    const { ok: _ok, ...rest } = r
    const known = knownFor(thread.delivered, rest.version)
    void submit({ requestId: newId(), ...rest, ...(known ? { known } : {}) })
  })
  quoteX.addEventListener('click', () => {
    if (path) drafts.set(path, { text: input.value })
    step({ type: 'unquote' })
    render()
  })
  resetBtn.addEventListener('click', async () => {
    if (!path || st.phase !== 'idle') return
    const r = await call('note-chat/reset', post({ path })).catch(() => ({ status: 0, data: null }))
    if (r.status !== 200) {
      showAlert(consultFailure(r.status, String(r.data?.error ?? '')).text, 'none')
      return render()
    }
    step({ type: 'reset' })
    hideAlert()
    localNote = ''
    await loadThread()
  })
  function openPanel() {
    if (!enabled || !preview.current()) return
    step({ type: 'open' })
    input.value = draft().text
    render()
    void loadThread()
    input.focus({ preventScroll: true })
  }
  function closePanel() {
    if (!st.open) return
    remember()
    step({ type: 'close' })
    render()
    openBtn.focus({ preventScroll: true })
  }
  openBtn.addEventListener('click', openPanel)
  closeBtn.addEventListener('click', closePanel)
  // 選んだ所を聞く: 本文の中の選択だけ。押しても送らない（欄を開いて引用を入れるだけ）。
  const headingOf = (node: Node): { heading?: string; headingIndex: number; headingsSig: string } | undefined => {
    const els = headingEls()
    let found = -1
    els.forEach((el, i) => {
      if (el.compareDocumentPosition(node) & Node.DOCUMENT_POSITION_FOLLOWING || el.contains(node)) found = i
    })
    const at = found < 0 ? undefined : headingAt(els, found)
    if (!at) return undefined
    // 見出しの名前は表示（引用の欄・メモの「節:」）にだけ使う。
    const label = els[found]?.textContent?.trim()
    return {
      ...(label ? { heading: [...label].slice(0, 200).join('') } : {}),
      headingIndex: at.sectionIndex,
      headingsSig: at.headingsSig,
    }
  }
  const phone = () => window.matchMedia('(max-width:720px)').matches
  function onSelection() {
    const sel = document.getSelection()
    const md = preview.body.querySelector('.np-md')
    const text = sel && !sel.isCollapsed ? sel.toString().trim() : ''
    if (
      !enabled ||
      !text ||
      !md ||
      !sel?.anchorNode ||
      !sel.focusNode ||
      !md.contains(sel.anchorNode) ||
      !md.contains(sel.focusNode) ||
      !preview.current()
    ) {
      selection = null
      selBtn.hidden = true
      return
    }
    const range = sel.getRangeAt(0)
    const cur = preview.current()
    if (!path || cur?.path !== path) {
      selection = null
      selBtn.hidden = true
      return
    }
    selection = {
      quote: { text: text.slice(0, 4000), ...(headingOf(range.startContainer) ?? {}) },
      path,
      nav,
    }
    selBtn.hidden = false
    if (phone()) {
      selBtn.style.left = ''
      selBtn.style.top = ''
    } else {
      const rect = range.getBoundingClientRect()
      selBtn.style.left = `${Math.max(8, Math.min(window.innerWidth - 160, rect.left))}px`
      selBtn.style.top = `${Math.max(8, rect.top - 46)}px`
    }
  }
  let selTimer = 0
  document.addEventListener('selectionchange', () => {
    window.clearTimeout(selTimer)
    selTimer = window.setTimeout(onSelection, 120)
  })
  // 押した時に選択が外れないよう、押し下げでは何もしない。
  selBtn.addEventListener('pointerdown', (e) => e.preventDefault())
  selBtn.addEventListener('click', () => {
    // 選んだノートで、その後に移っていない時だけ（A の文を B の下書きに入れない）。
    const quote = selectionFor(selection, { path, nav })
    selection = null
    selBtn.hidden = true
    if (!quote || !path) return
    drafts.set(path, { text: st.open ? input.value : draft().text, quote })
    step({ type: 'quote' })
    selBtn.hidden = true
    document.getSelection()?.removeAllRanges()
    input.value = draft().text
    render()
    void loadThread()
    input.focus({ preventScroll: true })
  })
  panel.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') {
      e.preventDefault()
      e.stopPropagation()
      closePanel()
    }
  })

  return {
    /** ノートが替わった・読めた・閉じた（プレビューから）。何も送らない。 */
    note(next: string | undefined) {
      if (next === undefined) {
        remember()
        if (st.open) step({ type: 'close' })
        if (path !== undefined) nav++
        path = undefined
        step({ type: 'navigate' })
        selection = null
        selBtn.hidden = true
        hideAlert()
        render()
        return
      }
      if (next !== path) {
        remember()
        nav++
        path = next
        // 前のノートで選んだ所は捨てる（新しいノートの下書きに入れない）。
        selection = null
        selBtn.hidden = true
        hideAlert()
        localNote = ''
        thread = { messages: [], busy: !!pending, delivered: null }
        step({ type: 'navigate' })
        input.value = draft().text
        if (st.open) void loadThread()
      }
      render()
    },
    setEnabled(on: boolean) {
      enabled = on
      if (!on && st.open) step({ type: 'close' })
      render()
    },
    /** Esc: 欄が開いていれば欄だけ閉じる。 */
    escape(): boolean {
      if (!st.open) return false
      closePanel()
      return true
    },
    state: () => st,
  }
}
export type NoteConsult = ReturnType<typeof initNoteConsult>
