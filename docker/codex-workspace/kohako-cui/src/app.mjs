// 画面の状態と操作。端末とネットワークには触らない（main.mjs がつなぐ）。
import { createBoard } from './board.mjs'
import { createEditor } from './editor.mjs'
import { KAOMOJI } from './face.mjs'
import { qrLines } from './qr.mjs'
import { createSender } from './sender.mjs'
import { clip, sanitize, width, wrap } from './text.mjs'

/** かなの確定直後の Enter を送信にしない時間。IS01 で Enter を押し続けた時の連打（約 33ms ごと）も止まる。 */
export const COMMIT_GUARD_MS = 400
/** 登録の結果が出た直後の Enter を受けない時間。押し続けた時の繰り返しは、遅い設定だと 1 秒近くたってから始まる。 */
const RESULT_GUARD_MS = 1000
const CONFIRM_MS = 3000
const INPUT_ROWS = 5
const HAPPY_MS = 10_000
const DAY_MS = 86_400_000
/** 絵を出す画面の大きさ。scale 1 は 72 桁 × 36 行、2 は 36 桁 × 18 行。 */
const PANELS = [
  { cols: 150, rows: 42, scale: 1, width: 72 },
  { cols: 96, rows: 24, scale: 2, width: 36 },
]
// biome-ignore lint/suspicious/noControlCharactersInRegex: 色の指定
const ESC = /\x1b\[[0-9;]*m/g

const clock = new Intl.DateTimeFormat('ja-JP', { timeZone: 'Asia/Tokyo', month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' })
const date = new Intl.DateTimeFormat('ja-JP', { timeZone: 'Asia/Tokyo', year: 'numeric', month: 'numeric', day: 'numeric' })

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

const ENDED = 'この端末の登録は、失効したか、期限が切れました。'
/** 鍵のファイルがあるのに使わなかった理由。 */
const UNUSED = {
  open: 'この端末の登録の鍵は、ほかの人も読める状態だったので使いません。家の画面の 設定 →「登録した端末」で失効し、^G で登録し直してください。',
  broken: 'この端末の登録のファイルが壊れていました。^G で登録し直せます。',
}

export function createApp({ api, login: access, device = null, deviceName = '', now = Date.now, serverNow = now, sleep, newId, limit = 500, label = '', faces = null, makeSpeech = null, onChange = () => {}, onQuit = () => {} }) {
  const editor = createEditor()
  let items = [], rev, offline = false, login = false, hint = '', fromBottom = 0, seen = 0, page = 10, cols = 60
  let guardUntil = 0, confirm = null, pick = -1, refreshing = null
  // form は「この端末の登録」の画面 {name, busy, message}。notice は登録について伝える文（tell）。
  let form = null, notice = ''
  /** 開いてから、家の初めの答えが来るまで。 */
  let connecting = false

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
    if (refreshing) return refreshing
    const mine = (async () => {
      const { status, body } = await api.transcript(rev)
      connecting = false
      // 登録を失う前や、ログインし直す前に聞いた答え。
      if (refreshing !== mine) return
      login = status === 401 || status === 403
      offline = status !== 200 && !login
      if (body?.error === 'gate') hint = '入口で断られました。^L でログインし直せます（この端末の登録は残っています）。'
      if (status !== 200) return
      if (!body.unchanged && Array.isArray(body.items)) {
        items = body.items
        rev = body.rev
      }
      if (device?.ready && !access.valid && !device.expiresAt) look()
      if (body.active && !sender.busy) settle(sender.follow(body.active.requestId))
    })().finally(() => {
      if (refreshing === mine) refreshing = null
      onChange()
    })
    refreshing = mine
    return mine
  }

  /** 本人のログインを始める（検証用では無い）。通ったら履歴を読み、送りかけの発言も sender が同じ番号で送り直す。 */
  const signIn = (how) =>
    void access?.start(how).then((ok) => {
      if (ok) {
        login = false
        sender.loggedIn()
        refreshing = null
        void refresh()
      }
    })
  const signingIn = () => ['preparing', 'waiting', 'failed'].includes(access?.state.phase)

  /** 開いた時。登録した端末なら、QR を出さずに会話を読む。 */
  function start() {
    if (access && !device?.ready) {
      notice = UNUSED[device?.problem] ?? ''
      return signIn()
    }
    connecting = true
    void refresh()
    // 電波が黙ると答えまで 20 秒かかるので、待たずに画面を出す。
    onChange()
  }
  /** 登録の期限を家に聞く。近ければ、延ばし方を出す。 */
  function look() {
    void device.look(api).then(() => {
      const left = device.expiresAt - serverNow()
      if (device.expiresAt && left < 7 * DAY_MS) tell(`この端末の登録は、あと ${Math.ceil(left / DAY_MS)} 日で切れます。^L で QR を通してから ^G で延ばせます。`)
      onChange()
    })
  }
  /** 登録について伝える。下の 1 行には入りきらないので、会話の末尾に全文を出し、次に送るまで残す。 */
  function tell(text) {
    notice = text
    fromBottom = 0
  }
  /** この端末の登録が無くなった。画面の会話を消し、理由を出して QR へ戻る。書きかけは残す。 */
  function deviceGone(reason) {
    // 消した答えを待つ間は閉じない。答えはこの画面に出す。
    if (!form?.busy) form = null
    confirm = null
    hint = ''
    tell(reason)
    // QR のログインが通っていれば、会話はそのまま続けられる。
    if (access.valid) return
    login = true
    items = []
    rev = undefined
    refreshing = null
    api.forget()
    sender.forget()
    board.forget()
    speech?.stop()
    // ブラウザに本人のログインが残っていると、開くだけで通り、誰も操作しないまま登録より広い権限で入り直してしまう。
    if (!signingIn()) signIn({ browser: false })
  }
  const keyLeft = (path) => `鍵のファイルを消せませんでした。手で消してください: ${sanitize(path)}`
  function openForm() {
    if (!device) return
    // 同じ端末のほかの kohako が、先に登録していることがある。
    if (!device.ready) device.load()
    if (!device.ready && !access.valid) {
      hint = '^L でログインしてから登録できます。'
      return
    }
    form = { name: createEditor(), busy: false, message: '' }
    form.name.text = deviceName
  }
  function enroll() {
    const mine = form, name = (device.name ?? form.name.text).trim()
    if (now() < guardUntil) guardUntil = now() + COMMIT_GUARD_MS
    else if (!access.valid) form.message = '^L で QR を通してから、もう一度 ^G を押してください。'
    else if (!name) form.message = '名前を入れてください。'
    else {
      Object.assign(form, { busy: true, message: '登録しています…' })
      void device.enroll(api, name).then(({ ok, message }) => {
        Object.assign(mine, { busy: false, message })
        // 登録が消えていた時も、同じ名前で登録し直せるようにする。
        mine.name.text = name
        // 押し続けた Enter で、書きかけを送ったり、確かめずに登録し直したりしない。
        guardUntil = now() + RESULT_GUARD_MS
        if (ok) {
          form = null
          tell(message)
        }
        onChange()
      })
    }
  }
  function unenroll() {
    const mine = form, { name } = device
    Object.assign(mine, { busy: true, message: '消しています…' })
    void device.remove(api).then(({ told, left }) => {
      const kept = device.ready
      const home = told ? `${kept ? '前' : 'この端末'}の登録を消しました。` : `家の画面で「${name}」を失効してください（設定 →「登録した端末」）。家の登録が消えたか、ここからは確かめられませんでした。`
      mine.busy = false
      if (kept) {
        form = null
        tell(`${home}ほかの kohako が登録し直したので、この端末は登録されたままです。`)
      } else deviceGone(left ? `${keyLeft(left)} ${home}` : home + (told ? '' : '鍵は消しました。'))
      onChange()
    })
  }
  function formInput({ key, text }) {
    if (key === 'ctrl-c' || key === 'ctrl-d') quit()
    else if (form.busy) return
    else if (key === 'escape' || key === 'ctrl-g') form = null
    else if (key === 'ctrl-l') {
      form = null
      signIn()
    } else if (key === 'enter') enroll()
    else if (device.ready)
      for (const c of text ?? '') {
        if (form.busy) break
        if (c === 'x') twice(`unenroll ${device.id}`, 'もう一度 x で、この端末の登録を消します。', unenroll)
        else confirm = null
      }
    else if (text) typing(form.name, text.replaceAll('\n', ''))
    else edits(form.name)[key]?.()
  }

  function submit() {
    const text = editor.text
    if (!text.trim()) return
    if (now() < guardUntil) {
      guardUntil = now() + COMMIT_GUARD_MS
      hint = '確定の直後なので送っていません。もう一度 Enter で送信。'
      return
    }
    // 登録した端末は、家とつながる前から書ける。時計のずれを知る前に送ると、発言の期限を誤る。
    if (device?.ready && !access.valid && !api.heard) {
      hint = '家とまだつながっていないので、まだ送っていません。つながったら、もう一度 Enter。'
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
    notice = ''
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
  /** 入力欄と登録の名前で同じ、1 行の中の編集。 */
  const edits = (e) => ({
    backspace: () => e.backspace(),
    delete: () => e.delete(),
    left: () => e.left(),
    right: () => e.right(),
    home: () => e.home(),
    end: () => e.end(),
    'ctrl-a': () => e.home(),
    'ctrl-e': () => e.end(),
    'ctrl-k': () => e.killToEnd(),
    'ctrl-u': () => e.killToStart(),
  })
  const typing = (e, text) => {
    // biome-ignore lint/suspicious/noControlCharactersInRegex: ASCII 以外を含むか
    if (/[^\x00-\x7f]/.test(text)) guardUntil = now() + COMMIT_GUARD_MS
    e.insert(text)
  }
  const KEYS = {
    ...edits(editor),
    enter: submit,
    newline: () => editor.insert('\n'),
    tab: choose,
    up: () => editor.vertical(-1, cols) || scroll(2),
    down: () => editor.vertical(1, cols) || scroll(-2),
    pageup: () => scroll(page),
    pagedown: () => scroll(-page),
    escape: () => {
      if (!speech?.stop()) fromBottom = 0
    },
    'ctrl-b': () => scroll(page),
    'ctrl-f': () => scroll(-page),
    'ctrl-c': interrupt,
    'ctrl-d': quit,
    'ctrl-g': openForm,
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
    if (!quits && !(form && event.text)) confirm = null
    if (event.key !== 'enter' && !confirm) hint = ''
    if (signingIn()) {
      // ログイン画面では書きかけに触らない。
      if (event.key === 'escape') access.cancel()
      else if (event.key === 'ctrl-l') signIn()
      else if (event.key === 'ctrl-c' || event.key === 'ctrl-d') quit()
    } else if (form) formInput(event)
    else if (board.open) {
      // 盤で打った文字は移動にだけ使う。書きかけには触らない。
      if (event.text) board.type(event.text)
      else if (['ctrl-c', 'ctrl-l', 'ctrl-o', 'ctrl-t'].includes(event.key)) KEYS[event.key]()
      else if (event.key) board.input(event.key)
    } else if (event.text) typing(editor, event.text)
    else KEYS[event.key]?.()
    onChange()
  }

  function status() {
    const { phase, view, since } = sender.state
    const cut = offline || sender.state.offline ? '切断中・つなぎ直しています' : ''
    if (login || sender.state.login) return 'ログイン切れ'
    if (phase === 'idle') return cut || (connecting ? '家につないでいます' : speech?.phase === 'speaking' ? '読み上げ中' : '待機中')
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
    // 登録で入っている間は使える道具が限られるので、QR のログインと見分けられるようにする。
    const right = [note, device?.ready && !access.valid ? '登録端末' : '', voiceLabel()].filter(Boolean).join('  ')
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
    if (notice) block('この端末の登録', 0, notice)
    return out
  }

  /** ログイン画面。QR が入らない大きさなら URL だけを出す。 */
  function loginScreen(rows, width_) {
    const { phase, url, offline: cut, reason } = access.state
    const head = { preparing: cut ? '切断中・つなぎ直しています' : 'ログインの準備中', waiting: cut ? '切断中・つなぎ直しています' : 'ログイン待ち', failed: 'ログインできませんでした' }[phase]
    const guide = [
      ...(notice ? [notice, ''] : []),
      ...(phase === 'waiting'
        ? ['スマホか PC のブラウザで開いて、いつもの本人ログインをしてください。終わると自動で会話に進みます。', '', url, '', '家の画面が開いただけなら、まだ通っていません。^L で新しい QR を出して開き直してください。', 'ログインはこの端末のメモリだけに置き、終了すると消えます。24 時間で切れます。', ...(device && !device.ready ? ['通した後に ^G で、次から QR なしで開けるように登録できます。'] : [])]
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
      // URL より QR を優先し、残りの行に理由と操作だけを出す。入りきらない時（60×26 など）は 1 行目にも出す。
      // 理由より先に出すのは、押した操作の確認だけ。声の失敗などでは隠さない。
      const left = rows - 1 - qr.length, why = notice && !confirm ? wrap(notice, width_) : [], help = wrap(guide.at(-1), width_)
      if (why.length + help.length > left) lines[0] = why.shift() ?? clip(hint || `${head}  ${guide.at(-1)}`, width_)
      lines.push(...qr, ...why.slice(0, Math.max(0, left - help.length)), ...help)
    } else lines.push('', ...text(width_))
    while (lines.length < rows) lines.push('')
    return { lines: lines.slice(0, rows), row: 0, col: 0 }
  }

  /** 「この端末の登録」の画面。何が残るか・何ができるか・消し方を、決める前に読めるようにする。 */
  function formScreen(rows, width_) {
    const wrapped = (list) => list.flatMap((l) => wrap(l, width_))
    const known = device.ready
    const about = wrapped(
      known
        ? [
            `名前: ${sanitize(device.name)}`,
            ...(device.expiresAt ? [`期限: ${date.format(device.expiresAt)}（30 日使わないと、それより早く切れます）`] : []),
            `鍵のファイル: ${sanitize(device.file)}`,
            '',
            access.valid ? 'Enter で、期限を今日から 90 日に延ばします。' : '期限を延ばす時は、^L で QR を通してから、もう一度 ^G。',
            'x を 2 回押すと、この端末の登録を消します。次からはまた QR が要ります。',
            '失くした時は、家の画面の 設定 →「登録した端末」で失効してください。',
          ]
        : [
            '登録すると、次から QR なしで開けます。90 日で切れます（30 日使わないと、それより早く切れます）。',
            '',
            `残る物: 鍵のファイル 1 つ（${sanitize(device.file)}）。会話は残しません。`,
            'できること: 会話を読む・話す、盤を読む、声。使える道具は眼鏡と同じで、操作の許可はできません。',
            '失くした時: 家の画面の 設定 →「登録した端末」で失効します。それまでは、鍵を持つ人があなたとして話せます。',
            '',
          ],
    )
    const name = form.name.view(Math.max(1, width_ - 8))
    const lines = [clip(`コハコ${label}  この端末の登録`, width_), '', ...about]
    const at = lines.length + name.row
    if (!known) lines.push(...name.lines.map((l, i) => `${i ? '      ' : '名前: '}${l}`))
    lines.push('', ...wrapped([hint || sanitize(form.message) || (known ? `${access.valid ? 'Enter 延ばす  ' : ''}x 2 回 登録を消す  Esc 閉じる` : 'Enter 登録  Esc やめる')]))
    while (lines.length < rows) lines.push('')
    return { lines: lines.slice(0, rows), row: known ? 0 : Math.min(rows - 1, at), col: known ? 0 : Math.min(width_ - 1, 6 + name.col) }
  }

  /** 画面 1 枚。lines はちょうど rows 行で、どの行も cols 桁以内。 */
  function render(rows, width_) {
    if (signingIn()) return loginScreen(rows, width_)
    if (form) return formScreen(rows, width_)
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

  return { board, speech, face, tick, input, refresh, start, deviceGone: (left) => deviceGone(left ? `${keyLeft(left)} ${ENDED}` : `${ENDED}鍵は消しました。`), signIn, render, status, sender, editor, get hint() { return hint } }
}
