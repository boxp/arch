// 画面の状態と操作。端末とネットワークには触らない（main.mjs がつなぐ）。
import { createBoard } from './board.mjs'
import { createEditor } from './editor.mjs'
import { KAOMOJI } from './face.mjs'
import { qrLines } from './qr.mjs'
import { createSender } from './sender.mjs'
import { clip, sanitize, width, wrap } from './text.mjs'

/** かなの確定直後の Enter を送信にしない時間。IS01 で Enter を押し続けた時の連打（約 33ms ごと）も止まる。 */
export const COMMIT_GUARD_MS = 400
const CONFIRM_MS = 3000
const INPUT_ROWS = 5
const HAPPY_MS = 10_000
/** 絵を出す画面の大きさ。scale 1 は 72 桁 × 36 行、2 は 36 桁 × 18 行。 */
const PANELS = [
  { cols: 150, rows: 42, scale: 1, width: 72 },
  { cols: 96, rows: 24, scale: 2, width: 36 },
]
// biome-ignore lint/suspicious/noControlCharactersInRegex: 色の指定
const ESC = /\x1b\[[0-9;]*m/g

const clock = new Intl.DateTimeFormat('ja-JP', { timeZone: 'Asia/Tokyo', month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' })

const ERRORS = {
  busy: 'ほかの返事の途中なので、送っていません。下書きに戻しました。',
  expired: '期限までに届かなかったので、送っていません。下書きに戻しました。',
  too_large: '長すぎて送れません。下書きに戻しました。',
  rejected: '家が受け付けませんでした。送っていません。下書きに戻しました。',
}
const ENDINGS = {
  cancelled: '（止めました）',
  hermes_unavailable: '（コハコにつながらず、届いていません）',
  delivery_unconfirmed: '（コハコに届いたか確認できませんでした）',
  gone: '（結果を確認できません。家の画面で確かめてください）',
}
const ending = (e) =>
  `${ENDINGS[e.error] ?? (e.status === 'unknown' ? '（結果を確認できませんでした）' : '（返事を作れませんでした）')}${e.retryable ? ' ^R で同じ発言のまま確かめ直せます' : ''}`

export function createApp({ api, login: access, now = Date.now, serverNow = now, sleep, newId, limit = 500, label = '', faces = null, makeSpeech = null, onChange = () => {}, onQuit = () => {} }) {
  const editor = createEditor()
  let items = [], rev, offline = false, login = false, hint = '', fromBottom = 0, seen = 0, page = 10, cols = 60
  let guardUntil = 0, confirm = null, pick = -1, refreshing = null

  const sender = createSender({
    api, now, serverNow, sleep, newId,
    onChange,
    onReturned: (text, reason) => {
      // 待つ間に書いた続きがあれば、消さずに後ろへ残す。
      const typed = editor.text
      editor.text = typed ? `${text}\n${typed}` : text
      hint = ERRORS[reason]
    },
  })
  const board = createBoard({ get: api.get, now, onChange })
  const speech = makeSpeech?.(() => {
    if (speech?.message) hint = speech.message
    onChange()
  })
  // 声で読むのは、ここから送った発言の返事だけ。
  const mine = new Set()
  let repliedAt = Number.NEGATIVE_INFINITY, picture = !!faces?.depth
  const settle = (done) =>
    done?.then(() => {
      const { last } = sender.state
      if (last?.reply && mine.has(last.requestId)) {
        repliedAt = now()
        speech?.reply(last.requestId, last.reply.text)
      }
      return refresh()
    }).then(onChange)

  /** 家にある履歴を読み直す。ほかの画面で進行中の依頼があれば、その返事も追う。 */
  function refresh() {
    refreshing ??= (async () => {
      const { status, body } = await api.transcript(rev)
      login = status === 401 || status === 403
      offline = status !== 200 && !login
      if (status !== 200) return
      if (!body.unchanged && Array.isArray(body.items)) {
        items = body.items
        rev = body.rev
      }
      if (body.active && !sender.busy) settle(sender.follow(body.active.requestId))
    })().finally(() => {
      refreshing = null
      onChange()
    })
    return refreshing
  }

  /** 本人のログインを始める（検証用では無い）。通ったら履歴を読み、送りかけの発言も sender が同じ番号で送り直す。 */
  const signIn = () =>
    void access?.start().then((ok) => {
      if (ok) {
        login = false
        sender.loggedIn()
        void refresh()
      }
    })
  const signingIn = () => ['preparing', 'waiting', 'failed'].includes(access?.state.phase)

  function submit() {
    const text = editor.text
    if (!text.trim()) return
    if (now() < guardUntil) {
      guardUntil = now() + COMMIT_GUARD_MS
      hint = '確定の直後なので送っていません。もう一度 Enter で送信。'
      return
    }
    if (sender.busy) {
      hint = '返事の途中です。終わってから Enter で送れます。'
      return
    }
    const size = limit === 500 ? text.length : [...text].length
    if (size > limit) {
      hint = `長すぎて送れません（${size} / ${limit} 文字）。`
      return
    }
    editor.text = ''
    pick = -1
    fromBottom = 0
    guardUntil = now() + COMMIT_GUARD_MS
    const sending = sender.send(text)
    mine.add(sender.state.requestId)
    settle(sending)
  }

  /** 2 度押しで実行する操作。小さなキーの押し間違いで終わらせない。 */
  function twice(id, message, run) {
    if (confirm?.id === id && now() < confirm.until) {
      confirm = null
      hint = ''
      run()
    } else {
      confirm = { id, until: now() + CONFIRM_MS }
      hint = message
    }
  }

  function interrupt() {
    const { phase } = sender.state
    if (phase === 'tracking')
      return twice('stop', 'もう一度 ^C で返事を止めます。', () => {
        void sender.cancel().then((ok) => {
          hint = ok ? '' : '止められたか確認できません。'
          onChange()
        })
      })
    quit()
  }
  function quit() {
    const { phase } = sender.state
    const warn = phase !== 'idle' && phase !== 'tracking' ? '送ったか確認中です。' : editor.text.trim() ? '下書きは消えます。' : ''
    twice('quit', `${warn}もう一度押すと終わります。`, onQuit)
  }

  const choices = () => {
    const last = items.at(-1)
    return last?.current === false ? [] : (last?.reply?.choices ?? [])
  }
  function choose() {
    const list = choices().map((c) => (c.label ? `${c.value}：${c.label}` : c.value))
    if (!list.length || (editor.text && !list.includes(editor.text))) return
    pick = (pick + 1) % list.length
    editor.text = list[pick]
  }

  const scroll = (n) => {
    fromBottom = Math.max(0, fromBottom + n)
  }
  const KEYS = {
    enter: submit,
    newline: () => editor.insert('\n'),
    tab: choose,
    backspace: () => editor.backspace(),
    delete: () => editor.delete(),
    left: () => editor.left(),
    right: () => editor.right(),
    up: () => editor.vertical(-1, cols) || scroll(2),
    down: () => editor.vertical(1, cols) || scroll(-2),
    pageup: () => scroll(page),
    pagedown: () => scroll(-page),
    home: () => editor.home(),
    end: () => editor.end(),
    escape: () => {
      if (!speech?.stop()) fromBottom = 0
    },
    'ctrl-a': () => editor.home(),
    'ctrl-e': () => editor.end(),
    'ctrl-b': () => scroll(page),
    'ctrl-f': () => scroll(-page),
    'ctrl-k': () => editor.killToEnd(),
    'ctrl-u': () => editor.killToStart(),
    'ctrl-c': interrupt,
    'ctrl-d': quit,
    'ctrl-l': signIn,
    'ctrl-o': () => board.toggle(),
    'ctrl-p': () => {
      if (faces?.depth) picture = !picture
      else hint = 'この端末の色数では絵を出せません。'
    },
    'ctrl-t': () => {
      if (speech) speech.toggle()
    },
    'ctrl-r': () => settle(sender.recheck()),
  }
  function input(event) {
    // 盤の ^D は半画面送り。終了は ^C だけ。
    const quits = event.key === 'ctrl-c' || (event.key === 'ctrl-d' && (signingIn() || !board.open))
    if (!quits) confirm = null
    if (event.key !== 'enter' && !confirm) hint = ''
    if (signingIn()) {
      // ログイン画面では書きかけに触らない。
      if (event.key === 'escape') access.cancel()
      else if (event.key === 'ctrl-l') signIn()
      else if (event.key === 'ctrl-c' || event.key === 'ctrl-d') quit()
    } else if (board.open) {
      // 盤で打った文字は移動にだけ使う。書きかけには触らない。
      if (event.text) board.type(event.text)
      else if (['ctrl-c', 'ctrl-l', 'ctrl-o', 'ctrl-t'].includes(event.key)) KEYS[event.key]()
      else if (event.key) board.input(event.key)
    } else if (event.text) {
      // biome-ignore lint/suspicious/noControlCharactersInRegex: ASCII 以外を含むか
      if (/[^\x00-\x7f]/.test(event.text)) guardUntil = now() + COMMIT_GUARD_MS
      editor.insert(event.text)
    } else KEYS[event.key]?.()
    onChange()
  }

  function status() {
    const { phase, view, since } = sender.state
    const cut = offline || sender.state.offline ? '切断中・つなぎ直しています' : ''
    if (login || sender.state.login) return 'ログイン切れ'
    if (phase === 'idle') return cut || (speech?.phase === 'speaking' ? '読み上げ中' : '待機中')
    if (phase === 'posting' && !sender.state.doubt) return '送信中'
    if (phase !== 'tracking') return '届いたか確認中'
    if (cut) return cut
    if (view?.status === 'approval') return '許可待ち'
    if (view?.delivery) return view.delivery.phase === 'confirming' ? '受付確認中' : '再接続待ち'
    // 5 秒ごとに変える。画面の差分を無線へ流す量を抑える。
    const sec = Math.floor((now() - since) / 5000) * 5
    const running = view?.activity?.steps?.filter((s) => s.status === 'running').at(-1)?.tool
    return `考え中 ${sec >= 60 ? `${Math.floor(sec / 60)}分` : ''}${sec % 60}秒${running ? ` ${running}` : ''}`
  }

  /** 表情。上から順に当てはまる物。 */
  function face() {
    const { phase, view, last } = sender.state
    if (login || offline || sender.state.login || sender.state.offline) return 'offline'
    if (phase === 'tracking' && view?.status === 'approval') return 'alert'
    if (phase !== 'idle') return 'thinking'
    if (speech?.phase === 'speaking') return 'guiding'
    if (last?.error === 'cancelled') return 'stopped'
    if (last?.status === 'failed' || last?.status === 'unknown') return 'failed'
    if (now() - repliedAt < HAPPY_MS) return 'happy'
    return editor.text ? 'listening' : 'idle'
  }
  const voiceLabel = () => ({ preparing: '声の準備中', ready: '声ON', speaking: '声ON', failed: '声×' })[speech?.phase] ?? ''

  /** 1 行目。左に応答状態、右に note。絵が無い時は顔文字も出す。 */
  function headline(width_, note, drawn) {
    const right = [note, voiceLabel()].filter(Boolean).join('  ')
    const left = clip(`コハコ${label}  ${drawn ? '' : `${KAOMOJI[face()]} `}${status()}`, width_ - width(right) - 1)
    return left + ' '.repeat(Math.max(1, width_ - width(left) - width(right))) + right
  }

  function boardScreen(rows, width_) {
    const { lines, cursor, help } = board.render(Math.max(2, rows - 2), width_)
    return { lines: [headline(width_, '', false), ...lines, clip(sanitize(hint) || help, width_)].slice(0, rows), row: Math.min(rows - 1, cursor + 1), col: 0 }
  }

  function conversation(width) {
    const out = []
    const block = (who, at, text) => {
      if (out.length) out.push('')
      out.push(clip(`■ ${who}${at ? `  ${clock.format(at)}` : ''}`, width))
      out.push(...wrap(sanitize(text).replace(/\*\*(.+?)\*\*/g, '$1'), width))
    }
    const reply = (e) => {
      const extra = e.reply?.views?.length ? '\n（地図や図は家の画面で見られます）' : ''
      const list = e.reply?.choices?.length ? '\n（Tab で選択肢を入力）' : ''
      if (e.reply) block('コハコ', e.reply.at, e.reply.text + extra + list)
      if (e.status === 'failed' || e.status === 'unknown') block('コハコ', 0, ending(e))
    }
    const { requestId, text, last } = sender.state
    for (const item of items) {
      const files = item.attachments?.length ? `\n（添付: ${item.attachments.join('、')}）` : ''
      block('あなた', item.at, (item.text ?? '（本文は家の画面で見られます）') + files)
      reply(item.requestId === last?.requestId ? { ...item, ...last } : item)
    }
    // 送ったばかりの発言は、家の履歴に載るまで手元の本文で出す。
    if (requestId && text !== undefined && !items.some((i) => i.requestId === requestId)) {
      block('あなた', sender.state.since, text)
      if (last) reply(last)
    }
    const view = sender.busy ? sender.state.view : null
    if (view?.approval)
      block('許可が必要です', 0, `${view.approval.summary}\n家の画面（kohako-home）で許可か拒否を選んでください。ここでは ^C で止めるだけできます。`)
    return out
  }

  /** ログイン画面。QR が入らない大きさなら URL だけを出す。 */
  function loginScreen(rows, width_) {
    const { phase, url, offline: cut, reason } = access.state
    const head = { preparing: cut ? '切断中・つなぎ直しています' : 'ログインの準備中', waiting: cut ? '切断中・つなぎ直しています' : 'ログイン待ち', failed: 'ログインできませんでした' }[phase]
    const guide = [
      ...(phase === 'waiting'
        ? ['スマホか PC のブラウザで開いて、いつもの本人ログインをしてください。終わると自動で会話に進みます。', '', url, '', '家の画面が開いただけなら、まだ通っていません。^L で新しい QR を出して開き直してください。', 'ログインはこの端末のメモリだけに置き、終了すると消えます。24 時間で切れます。']
        : phase === 'failed'
          ? [`${{ timeout: '10 分の間に、ブラウザからログインの証明が届きませんでした。', 'other-app': '届いた証明が、この家のものではありませんでした。', expired: '届いた証明は期限が切れていました。' }[reason] ?? '届いた証明を読めませんでした。'}^L でやり直せます。`]
          : []),
      '',
      hint || '^L やり直す  Esc 閉じる  ^C 2 回で終了',
    ]
    const text = (w) => guide.flatMap((l) => wrap(l, w))
    const lines = [clip(`コハコ${label}  ${head}`, width_)]
    const qr = phase === 'waiting' ? qrLines(url) : []
    const wide = qr.length ? width(qr[0].replace(ESC, '')) : 0
    const room = rows - 1 >= qr.length && width_ >= wide
    if (qr.length && room && width_ - wide >= 32) {
      const side = text(width_ - wide - 2)
      qr.forEach((l, i) => lines.push(l + (side[i] ? `  ${side[i]}` : '')))
    } else if (qr.length && room) {
      // URL より QR を優先し、残りの行に操作だけを出す。
      lines.push(...qr, ...wrap(guide.at(-1), width_))
      // QR で行が埋まる時（60×26）は、操作と確認を 1 行目に出す。
      if (qr.length + 1 >= rows) lines[0] = clip(hint || `${head}  ${guide.at(-1)}`, width_)
    } else lines.push('', ...text(width_))
    while (lines.length < rows) lines.push('')
    return { lines: lines.slice(0, rows), row: 0, col: 0 }
  }

  /** 画面 1 枚。lines はちょうど rows 行で、どの行も cols 桁以内。 */
  function render(rows, width_) {
    if (signingIn()) return loginScreen(rows, width_)
    if (board.open) return boardScreen(rows, width_)
    cols = Math.max(10, width_ - 2)
    const box = editor.view(cols)
    const shown = Math.min(INPUT_ROWS, box.lines.length, Math.max(1, rows - 5))
    const first = Math.min(Math.max(0, box.row - shown + 1), box.lines.length - shown)
    const body = Math.max(1, rows - shown - 3)
    // 入力欄が伸びて絵と状態が入り切らない時は、切らずに小さい方か顔文字へ替える。
    const panel = picture && PANELS.find((p) => width_ >= p.cols && rows >= p.rows && body >= p.width / 2 + 2)
    const talk = panel ? width_ - panel.width - 2 : width_
    page = Math.max(1, body - 2)
    const all = conversation(talk)
    // 読み返している間に返事が増えても、見ている場所を動かさない。
    if (fromBottom > 0 && all.length > seen) fromBottom += all.length - seen
    seen = all.length
    fromBottom = Math.min(fromBottom, Math.max(0, all.length - body))
    const start = Math.max(0, all.length - body - fromBottom)
    const visible = all.slice(start, start + body)
    while (visible.length < body) visible.push('')
    const help = access && (login || sender.state.login) ? '^L でログイン  書いた文は残ります' : sender.state.phase === 'tracking' ? '^C 停止  ↑↓ 読み返す  ^O 盤' : speech?.phase === 'speaking' ? 'Enter 送信  Esc 声を止める  ^T 声を切る  ^O 盤' : `Enter 送信  ^J 改行  ↑↓ 読み返す  ^O 盤${speech ? '  ^T 声' : ''}  ^D 終了`
    if (panel) {
      const picture_ = [...faces.lines(face(), panel.scale), '', clip(status(), panel.width)]
      visible.forEach((l, i) => {
        if (picture_[i]) visible[i] = `${l}${' '.repeat(talk - width(l) + 2)}${picture_[i]}`
      })
    }
    return {
      lines: [
        headline(width_, fromBottom > 0 ? `下に${fromBottom}行` : '', !!panel),
        ...visible,
        '-'.repeat(width_),
        ...box.lines.slice(first, first + shown).map((l, i) => `${first + i === 0 ? '>' : ' '} ${l}`),
        clip(sanitize(hint) || help, width_),
      ],
      row: 2 + body + box.row - first,
      col: Math.min(width_ - 1, 2 + box.col),
    }
  }

  /** 1 秒ごとに呼ぶ。描き直しが要る時に true。 */
  let wasHappy = false
  function tick() {
    board.tick()
    const happy = now() - repliedAt < HAPPY_MS, changed = wasHappy && !happy
    wasHappy = happy
    return changed
  }

  return { board, speech, face, tick, input, refresh, signIn, render, status, sender, editor, get hint() { return hint } }
}
