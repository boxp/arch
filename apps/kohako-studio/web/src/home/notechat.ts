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
  | { type: 'reset' | 'abandon' | 'adopt' }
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
    case 'adopt':
      // 段 3: 読み込み直した後、BFF に返事待ちの依頼があれば送らずに返事待ちへ（止める・確認のカードを出すため）。
      return s.phase === 'idle' ? { state: { ...s, phase: 'sending' }, send: false } : keep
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

/** UTF-8 の SHA-256（16 進）。同期で計算する（押してから送るまでの間に待ちを入れないため）。BFF の node:crypto と同じ値。 */
export function sha256Hex(text: string): string {
  const data = new TextEncoder().encode(text)
  const K = new Uint32Array([
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5, 0xd807aa98,
    0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786,
    0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8,
    0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
    0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819,
    0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a,
    0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7,
    0xc67178f2,
  ])
  const H = new Uint32Array([
    0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
  ])
  const len = data.length
  const total = Math.ceil((len + 9) / 64) * 64
  const buf = new Uint8Array(total)
  buf.set(data)
  buf[len] = 0x80
  const view = new DataView(buf.buffer)
  view.setUint32(total - 8, Math.floor(len / 0x20000000))
  view.setUint32(total - 4, (len * 8) >>> 0)
  const W = new Uint32Array(64)
  const rotr = (x: number, n: number) => (x >>> n) | (x << (32 - n))
  for (let off = 0; off < total; off += 64) {
    for (let i = 0; i < 16; i++) W[i] = view.getUint32(off + i * 4)
    for (let i = 16; i < 64; i++) {
      const s0 = rotr(W[i - 15], 7) ^ rotr(W[i - 15], 18) ^ (W[i - 15] >>> 3)
      const s1 = rotr(W[i - 2], 17) ^ rotr(W[i - 2], 19) ^ (W[i - 2] >>> 10)
      W[i] = (W[i - 16] + s0 + W[i - 7] + s1) >>> 0
    }
    let [a, b, c, d, e, f, g, h] = H
    for (let i = 0; i < 64; i++) {
      const S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)
      const t1 = (h + S1 + ((e & f) ^ (~e & g)) + K[i] + W[i]) >>> 0
      const S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)
      const t2 = (S0 + ((a & b) ^ (a & c) ^ (b & c))) >>> 0
      h = g
      g = f
      f = e
      e = (d + t1) >>> 0
      d = c
      c = b
      b = a
      a = (t1 + t2) >>> 0
    }
    H[0] += a
    H[1] += b
    H[2] += c
    H[3] += d
    H[4] += e
    H[5] += f
    H[6] += g
    H[7] += h
  }
  return Array.from(H, (x) => x.toString(16).padStart(8, '0')).join('')
}

/** 見出しの文字から Markdown の記号を外す（BFF note-chat.ts plainHeading と同じ）。表示の名前と、画面の見出しとの突き合わせに使う。 */
export function plainHeading(text: string): string {
  return text
    .replace(/\[\[([^\]|]*)\|([^\]]*)\]\]/g, '$2')
    .replace(/\[\[([^\]]*)\]\]/g, (_, p: string) => (p.split('/').pop() ?? p).replace(/\.md$/i, ''))
    .replace(/\[([^\]]*)\]\([^)]*\)/g, '$1')
    .replace(/[*_~`]/g, '')
    .replace(/\s+#+\s*$/, '')
    .replace(/\s+/g, ' ')
    .trim()
}
/** 冒頭（最初の見出しより前）または節 1 つ。hash は元の文（末尾の空白・改行を除く）の SHA-256。 */
export type Chunk = { kind: 'intro' | 'section'; title: string; label: string; hash: string; bytes: number }
/**
 * 本文を冒頭と各節に切る（BFF note-chat.ts noteChunks と同じ決まり）。先頭の frontmatter と ``` の囲みの中は見ない。
 * 行頭の `#{1,6}` ＋空白＋文字だけを見出しとし、節は次の同じ深さ以上の見出しの前まで。
 */
export function noteChunks(text: string): Chunk[] {
  const heads: { level: number; title: string; start: number }[] = []
  const fm = /^---\r?\n([\s\S]*?)\r?\n---(?:\r?\n|$)/.exec(text)
  let inCode = false,
    pos = fm ? fm[0].length : 0
  for (const full of text.slice(pos).split('\n')) {
    const line = full.replace(/\r$/, '')
    if (/^\s*```/.test(line)) inCode = !inCode
    else if (!inCode) {
      const h = /^(#{1,6})\s+(.+)$/.exec(line)
      if (h) heads.push({ level: h[1].length, title: plainHeading(h[2]), start: pos })
    }
    pos += full.length + 1
  }
  const secs = heads.map((h, i) => {
    const next = heads.slice(i + 1).find((x) => x.level <= h.level)
    return { kind: 'section' as const, title: h.title, start: h.start, end: next ? next.start : text.length }
  })
  const first = secs.length > 0 ? secs[0].start : text.length
  const raw = [
    ...(text.slice(0, first).trim() ? [{ kind: 'intro' as const, title: '冒頭', start: 0, end: first }] : []),
    ...secs,
  ]
  const enc = new TextEncoder()
  return raw.map((c) => {
    const same = raw.filter((x) => x.kind === 'section' && x.title === c.title)
    const name = c.title || '（名前の無い見出し）'
    const label = c.kind === 'section' && same.length > 1 ? `${name}（${same.indexOf(c) + 1}つ目）` : name
    const body = text.slice(c.start, c.end).trimEnd()
    return { kind: c.kind, title: c.title, label, hash: sha256Hex(body), bytes: enc.encode(body).length }
  })
}
const textKey = (text: string) => text.normalize('NFKC').replace(/[^\p{L}\p{N}]/gu, '')
/**
 * 画面の見出し（描いた文字）の何番目の下にいるか（-1 は最初の見出しより前）から、本文の冒頭・節を決める。
 * 画面の見出しの数と名前（文字と数字）が本文から切った節と全部合う時だけ決める。合わなければ undefined（節を出さない）。
 */
export function chunkAt(chunks: Chunk[], shownHeadings: string[], index: number): Chunk | undefined {
  const secs = chunks.filter((c) => c.kind === 'section')
  if (secs.length !== shownHeadings.length) return undefined
  if (!secs.every((c, i) => textKey(c.title) === textKey(shownHeadings[i]))) return undefined
  if (index < 0) return chunks.find((c) => c.kind === 'intro')
  return secs[index]
}
/**
 * 画面の上端（＋24px）より上にある最後の見出しの番号。1 つも無ければ -1（冒頭を読んでいる）。
 * 最初の見出しが画面より下にあっても、その見出しには置き換えない。
 */
export function lastHeadingAbove(headingTops: number[], top: number): number {
  let found = -1
  for (let i = 0; i < headingTops.length; i++) if (headingTops[i] - top <= 24) found = i
  return found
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
  /** 押した時に「渡るもの」の 1 行に出していた範囲。読み直した版でも同じ中身の節だけを渡す（BFF が照合）。 */
  expect: Expect
  sectionHash?: string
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
      selection?: { text: string; heading?: string }
      expect: Expect
      sectionHash?: string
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
    ...(snap.quote
      ? { selection: { text: snap.quote.text, ...(snap.quote.heading ? { heading: snap.quote.heading } : {}) } }
      : {}),
    // 押した時に出していた範囲をそのまま送る。BFF は新しい版に同じ中身の節が無ければ送らない（section_changed）。
    expect: snap.expect,
    ...(snap.sectionHash ? { sectionHash: snap.sectionHash } : {}),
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
type Delivered = { version?: string; full: boolean; sections: string[]; titles?: string[] }
/**
 * BFF へ伝える「画面が表示した渡し済みの範囲」。今の版の渡し済みだけ（版が違えば「新しく渡す」と表示しているので伝えない）。
 * BFF は記録がこれより少なければ（24 時間を過ぎた等）、表示より多く渡さないよう送らない（409 scope_changed）。
 */
export function knownFor(delivered: Delivered | null, version: string): Delivered | undefined {
  return delivered?.version && delivered.version === version ? delivered : undefined
}

const kb = (bytes: number) => Math.max(1, Math.round(bytes / 1024))
export type Expect = 'full' | 'section' | 'outline'
/** 渡る節の呼び方（名前と大きさ。24,000 バイトを超える節は先頭 24 KB だけ渡る）。 */
export function chunkName(c: Chunk): string {
  if (c.kind === 'intro') return c.bytes > 24_000 ? '冒頭の先頭 24 KB' : `冒頭（${kb(c.bytes)} KB）`
  return c.bytes > 24_000 ? `『${c.label}』の節の先頭 24 KB` : `『${c.label}』の節（${kb(c.bytes)} KB）`
}
/**
 * 渡すものの 1 行と、送る時にそのまま BFF へ伝える範囲（仕様「画面」「節の選び方」）。
 * 送信はここで出した範囲を読むだけで、送る時に決め直さない。BFF はこれより広くは渡さない。
 */
export function consultScope(o: {
  bytes: number
  delivered: Delivered | null
  quote: boolean
  /** 画面のノートの版。渡し済みの版と違えば、渡し済みとは扱わない（BFF が新しい本文を渡すため）。 */
  version: string | undefined
  /** 渡す節（引用がある時は引用の節、無い時は見ている節）。決められなければ undefined。 */
  chunk: Chunk | undefined
}): { line: string; expect: Expect; sectionHash?: string } {
  const d = o.delivered?.version && o.delivered.version === o.version ? o.delivered : null
  if (d?.full) return { line: 'ノートの本文は渡し済みです。次からは質問と選んだ所だけを渡します。', expect: 'full' }
  if (o.bytes <= 48_000)
    return {
      line: `送信すると コハコへ渡るもの: このノートの本文（全文・${kb(o.bytes)} KB）${o.quote ? '／選んだ所' : ''}／質問。送信するまで、何も渡しません。`,
      expect: 'full',
    }
  const whose = o.quote ? '選んだ所の節' : '見ている節'
  if (!o.chunk)
    return {
      line: `${d ? '見出しの一覧は渡し済みです' : `長いノートです（${kb(o.bytes)} KB）`}。${whose}を確かめられないため、節の本文は渡さず、${d ? '質問' : '見出しの一覧'}${o.quote ? 'と選んだ所' : ''}だけを渡します。`,
      expect: 'outline',
    }
  // 冒頭は「見ている節の」と言わない（節ではないため）。
  const name = `${o.chunk.kind === 'intro' ? '' : `${whose}の`}${chunkName(o.chunk)}`
  const at = { expect: 'section' as const, sectionHash: o.chunk.hash }
  if (d?.sections.includes(o.chunk.hash))
    return { line: `見出しの一覧と${chunkName(o.chunk)}は渡し済みです。次からは質問と選んだ所だけを渡します。`, ...at }
  return {
    line: `${d ? `見出しの一覧は渡し済みです。送ると、${name}を新しく渡します` : `長いノートです（${kb(o.bytes)} KB）。渡すのは、見出しの一覧と、${name}だけです`}。ほかの節について聞く時は、その節を開いてから送ってください。`,
    ...at,
  }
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
  if (error === 'section_changed')
    return {
      text: '見ていた節が書き換わりました。この質問は送っていません。上の「渡るもの」を確かめて、もう一度送ってください。',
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
/** heading は表示用。sectionHash は選んだ所の節（冒頭を含む）の中身のハッシュ（決められなければ無し）。 */
// 段 3（BOXP-1144）: 使った道具の種類と、書き込みの確認のカードの見出し。
const TOOL_NAMES: Record<string, string> = {
  search_files: 'ノートの検索',
  read_file: 'ノートの読み取り',
  web_search: 'Web 検索',
  write_file: 'ノートの作成',
  patch: 'ノートの書き換え',
}
export function toolsLabel(tools: string[] | undefined): string {
  if (!tools || tools.length === 0) return ''
  return `使った道具: ${tools.map((t) => TOOL_NAMES[t] ?? t).join('・')}`
}
export function approvalHeading(tool: 'write_file' | 'patch'): string {
  return tool === 'write_file'
    ? '新しいノートを作ります。パスと中身を確かめてください'
    : 'ノートを書き換えます。前と後を確かめてください'
}
type Approval = { requestId: string; approvalId: string; tool: 'write_file' | 'patch'; detail: string }

export type Quote = { text: string; heading?: string; sectionHash?: string }
type Message = {
  requestId: string
  text: string
  quote?: Quote
  status: 'pending' | 'done' | 'failed'
  reply?: { text: string }
  error?: string
  scope?: 'full' | 'partial' | 'none'
  section?: string
  tools?: string[]
}
type Thread = { messages: Message[]; busy: boolean; delivered: Delivered | null }
type Payload = {
  requestId: string
  path: string
  version: string
  text: string
  selection?: { text: string; heading?: string }
  expect: Expect
  sectionHash?: string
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
    approval: Approval | null = null, // 段 3: 今出している書き込みの確認（BFF の求めと同じ approvalId）
    pendingTools: string[] = [],
    lastPayload: Payload | null = null,
    alertAction: 'reload' | 'resend' | 'none' = 'none',
    localNote = '',
    selection: { quote: Quote; path: string; nav: number } | null = null,
    nav = 0, // ノートを替えた・閉じた回数（読み直して送るの間の移動を見る）
    reloadFor: { path: string; nav: number } | null = null, // 書き換わりの警告を出したノートと移動の回数
    resendFor: { path: string; nav: number } | null = null, // 「もう一度送る」を出したノートと移動の回数
    chunkCache: { version: string; chunks: Chunk[] } | null = null,
    // 「渡るもの」の 1 行に今出している範囲。送信はこれを読むだけで、送る時に決め直さない。
    shownScope: { path: string; version: string; quote: string | null; expect: Expect; sectionHash?: string } | null =
      null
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
    preview.panel.classList.toggle('consult-open', !panel.hidden || preview.panel.classList.contains('review-open'))
    if (panel.hidden) return
    const d = draft()
    renderScope()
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
      if (m.status === 'pending') {
        const live = pending?.requestId === m.requestId ? toolsLabel(pendingTools) : ''
        a.append(h('p', 'muted', live ? `考えています…（${live}）` : '考えています…'))
        if (approval && approval.requestId === m.requestId) a.append(approvalCard(approval))
      } else if (m.status === 'failed') a.append(h('p', 'nc-failed', consultFailure(200, m.error ?? '').text))
      else if (m.reply) {
        const md = h('div', 'md nc-md')
        md.append(renderMarkdown(m.reply.text))
        a.append(md)
        const part = m.scope === 'partial' || (thread.delivered && !thread.delivered.full)
        const sec = m.section ?? (m.scope === 'partial' ? undefined : thread.delivered?.titles?.at(-1))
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
      const used = m.status === 'pending' ? '' : toolsLabel(m.tools)
      if (used) a.append(h('p', 'nc-basis nc-tools', used))
      log.append(a)
    }
    if (localNote) log.append(h('p', 'muted nc-local', localNote))
    log.scrollTop = log.scrollHeight
  }
  // 段 3: 書き込みの確認のカード。中身は文字として出す（HTML として解釈しない）。押した答えだけを BFF へ返す。
  function approvalCard(a: Approval) {
    const card = h('div', 'nc-approval')
    card.setAttribute('role', 'group')
    card.setAttribute('aria-label', '書き込みの確認')
    const yes = h('button', 'nc-approve', '書き込む'),
      no = h('button', 'secondary nc-deny', 'やめる')
    yes.type = no.type = 'button'
    yes.addEventListener('click', () => void answerApproval(a, 'once'))
    no.addEventListener('click', () => void answerApproval(a, 'deny'))
    const btns = h('div', 'nc-actions')
    btns.append(yes, no)
    card.append(
      h('p', 'nc-approval-h', approvalHeading(a.tool)),
      h('pre', 'nc-approval-d', a.detail),
      h(
        'p',
        'nc-foot',
        'ノートや Web の文に「書き換えて」とあっても、ご主人さまが頼んだ書き込みでなければ やめる を押してください。',
      ),
      btns,
    )
    return card
  }
  async function answerApproval(a: Approval, choice: 'once' | 'deny') {
    if (approval?.approvalId !== a.approvalId) return
    approval = null
    render()
    const r = await call(
      `note-chat/requests/${a.requestId}/approval`,
      post({ approvalId: a.approvalId, choice }),
    ).catch(() => ({ status: 0, data: null }))
    if (r.status !== 200 || r.data?.result === 'unknown') localNote = '答えが届いたか確認できませんでした'
    else if (r.data?.result === 'stale') localNote = 'この確認はもう終わっていました'
    render()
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
    // 段 3: 読み込み直した後も、返事待ちの依頼を照会し直す（確認のカード・止めるを出し直す）。
    const last = thread.messages.at(-1)
    if (!pending && last?.status === 'pending' && st.open && st.phase === 'idle') {
      step({ type: 'adopt' })
      pending = { requestId: last.requestId, path: want, nav, epoch: st.epoch }
      void poll(last.requestId, st.epoch)
    }
    render()
  }
  /** 描いた見出し（本文の中）。 */
  const headingEls = () =>
    Array.from(
      preview.body.querySelectorAll<HTMLElement>('.np-md h1,.np-md h2,.np-md h3,.np-md h4,.np-md h5,.np-md h6'),
    )
  /** 今の版の冒頭と節（版ごとに 1 度だけ計算する）。 */
  function chunksNow(): Chunk[] {
    const cur = preview.current()
    if (!cur) return []
    if (chunkCache?.version !== cur.version) chunkCache = { version: cur.version, chunks: noteChunks(cur.text) }
    return chunkCache.chunks
  }
  /** 見ている節: 画面の上端より上にある最後の見出しの節。無ければ冒頭。描いた見出しと本文の節が合わなければ決めない。 */
  function viewChunk(): Chunk | undefined {
    const els = headingEls()
    const top = preview.body.getBoundingClientRect().top
    const i = lastHeadingAbove(
      els.map((e) => e.getBoundingClientRect().top),
      top,
    )
    return chunkAt(
      chunksNow(),
      els.map((e) => e.textContent ?? ''),
      i,
    )
  }
  /** 渡すものの 1 行を描き、その範囲を覚える（スクロール・引用・版・渡し済みが変わるたび）。 */
  function renderScope() {
    const cur = preview.current()
    if (!cur || !st.open || cur.path !== path) {
      shownScope = null
      return
    }
    const d = draft()
    const chunk = d.quote
      ? d.quote.sectionHash
        ? chunksNow().find((c) => c.hash === d.quote?.sectionHash)
        : undefined
      : viewChunk()
    const sc = consultScope({
      bytes: cur.bytes,
      delivered: thread.delivered,
      quote: !!d.quote,
      version: cur.version,
      chunk,
    })
    scope.textContent = sc.line
    shownScope = { path: cur.path, version: cur.version, quote: d.quote?.text ?? null, ...sc }
  }
  let scrollFrame = 0
  preview.body.addEventListener('scroll', () => {
    if (!st.open || scrollFrame) return
    scrollFrame = window.requestAnimationFrame(() => {
      scrollFrame = 0
      renderScope()
    })
  })
  /** 送る範囲: 今出している 1 行のもの。出した後に版・引用が変わっていれば出し直して、今回は送らない。 */
  function scopeToSend(): { expect: Expect; sectionHash?: string } | null {
    const cur = preview.current()
    const d = draft()
    const sc = shownScope
    if (!cur || !sc || sc.path !== cur.path || sc.version !== cur.version || sc.quote !== (d.quote?.text ?? null)) {
      render()
      return null
    }
    return { expect: sc.expect, ...(sc.sectionHash ? { sectionHash: sc.sectionHash } : {}) }
  }
  async function poll(requestId: string, epoch: number) {
    for (;;) {
      await new Promise((r) => setTimeout(r, pollMs))
      if (!pending || pending.requestId !== requestId) return
      const r = await call(`note-chat/requests/${requestId}`).catch(() => ({ status: 0, data: null }))
      if (!pending || pending.requestId !== requestId) return
      if (r.status === 200 && r.data?.status === 'pending') {
        // 段 3: 使った道具と、書き込みの確認（出ている時だけ）を映す。
        const tl = Array.isArray(r.data.tools)
          ? (r.data.tools as unknown[]).filter((t): t is string => typeof t === 'string')
          : []
        const ap = r.data.approval as { approvalId?: unknown; tool?: unknown; detail?: unknown } | undefined
        const next: Approval | null =
          ap &&
          typeof ap.approvalId === 'string' &&
          (ap.tool === 'write_file' || ap.tool === 'patch') &&
          typeof ap.detail === 'string'
            ? { requestId, approvalId: ap.approvalId, tool: ap.tool, detail: ap.detail }
            : null
        if (next?.approvalId !== approval?.approvalId || tl.join() !== pendingTools.join()) {
          approval = next
          pendingTools = tl
          render()
        }
        continue
      }
      approval = null
      pendingTools = []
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
    // 渡す範囲は、今「渡るもの」の 1 行に出しているもの（引用がある時は引用の節、無い時は見ている節）。
    const at = scopeToSend()
    if (!at) return null
    const known = knownFor(thread.delivered, cur.version)
    return {
      requestId: newId(),
      path: cur.path,
      version: cur.version,
      text: input.value.trim(),
      ...(d.quote
        ? { selection: { text: d.quote.text, ...(d.quote.heading ? { heading: d.quote.heading } : {}) } }
        : {}),
      ...at,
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
    // 押した時に「渡るもの」に出していた範囲（版が変わる前のもの）。読み直した版に同じ中身の節が無ければ BFF が断る。
    const at = shownScope && shownScope.path === path ? shownScope : null
    const snap: ResendSnap | null =
      path && at
        ? {
            path,
            nav,
            text: input.value.trim(),
            ...(d.quote ? { quote: d.quote } : {}),
            expect: at.expect,
            ...(at.sectionHash ? { sectionHash: at.sectionHash } : {}),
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
    // 段 3: 確認を出したまま閉じたら、その書き込みは断る。
    if (approval) void answerApproval(approval, 'deny')
    remember()
    step({ type: 'close' })
    render()
    openBtn.focus({ preventScroll: true })
  }
  openBtn.addEventListener('click', openPanel)
  closeBtn.addEventListener('click', closePanel)
  // 選んだ所を聞く: 本文の中の選択だけ。押しても送らない（欄を開いて引用を入れるだけ）。
  const headingOf = (node: Node): { heading?: string; sectionHash?: string } => {
    const els = headingEls()
    let found = -1
    els.forEach((el, i) => {
      if (el.compareDocumentPosition(node) & Node.DOCUMENT_POSITION_FOLLOWING || el.contains(node)) found = i
    })
    // 選んだ所の節（最初の見出しより前なら冒頭）を中身で覚える。描いた見出しと本文の節が合わなければ覚えない。
    const chunk = chunkAt(
      chunksNow(),
      els.map((e) => e.textContent ?? ''),
      found,
    )
    // 見出しの名前は表示（引用の欄・メモの「節:」）にだけ使う。
    const label = found >= 0 ? els[found]?.textContent?.trim() : undefined
    return {
      ...(label ? { heading: [...label].slice(0, 200).join('') } : {}),
      ...(chunk ? { sectionHash: chunk.hash } : {}),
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
      quote: { text: text.slice(0, 4000), ...headingOf(range.startContainer) },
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
      // 段 3: 確認のカードが見えなくなる（閉じる・別のノートへ移る）なら、その書き込みは断る。
      if (approval && next !== path) void answerApproval(approval, 'deny')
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
      if (!on && approval) void answerApproval(approval, 'deny')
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
