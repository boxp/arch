// 盤（タスク盤・障害盤）。家の口を GET で読んで見せるだけで、書く操作は無い。
// 決まりは vault Projects/is01/kohako-cui-spec.md「盤（読むだけ）」。
import { clip, sanitize, width, wrap } from './text.mjs'

const CLOSED = new Set(['Done', 'Archive', 'Resolved'])
const stamp = new Intl.DateTimeFormat('ja-JP', { timeZone: 'Asia/Tokyo', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' })
/** …Z の時刻は日本時間に、それ以外の書き方はそのまま。 */
const when = (value) => (/^\d{4}-\d\d-\d\dT[\d:.]+Z$/.test(value ?? '') && Date.parse(value) ? stamp.format(Date.parse(value)) : (value ?? ''))
const plain = (text) =>
  sanitize(text)
    .replace(/\[\[([^\]|]+)(?:\|([^\]]*))?\]\]/g, (_, path, name) => name || path)
    .replace(/\*\*(.+?)\*\*/g, '$1')

function taskNote(item, lane) {
  if (lane === 'Blocked' && item.assignee === 'boxp') return 'あなたの返事待ち'
  if (lane !== 'Waiting' || !item.wait) return ''
  const { until, tickets, text } = item.wait
  if (until) return `${when(until)} に再開`
  return tickets?.length ? `${tickets[0]}${tickets.length > 1 ? ` ほか ${tickets.length - 1} 件` : ''}の完了待ち` : (text ?? '')
}
const TASK = {
  name: 'タスク盤',
  list: 'board',
  detail: (id) => `board/tickets/${id}`,
  lanes: (body) =>
    body.board.columns.map((c, i) => ({
      key: `${i}:${c.name}`,
      name: c.name,
      closed: c.kind === 'rules' || c.kind === 'archive' || CLOSED.has(c.name),
      count: c.count,
      rows: c.items.map((x) =>
        x.type === 'ticket'
          ? {
              id: x.id,
              text: [x.id, { high: '[高]', urgent: '[最優先]', critical: '[最優先]' }[x.priority], x.duplicate ? '[重複]' : '', x.title].filter(Boolean).join(' '),
              side: taskNote(x, c.name) || (x.assignee ?? '担当なし'),
            }
          : { text: x.type === 'text' ? x.text : x.line },
      ),
    })),
  body: ({ ticket: t }) => ({
    title: `${t.id} ${t.title}`,
    facts: [['列', t.fields.status], ['優先度', t.fields.priority], ['担当', t.fields.assignee], ['repo', t.fields.repo], ['期限', t.fields.due]],
    sections: t.sections,
  }),
}
const GROUPS = { active: '対応中', followup: 'Follow-up', resolved: 'Resolved' }
const INCIDENT = {
  name: '障害盤',
  list: 'incidents',
  detail: (id) => `incidents/${id}`,
  lanes: (body) => [
    ...Object.entries(GROUPS).map(([group, name]) => {
      const items = body.items.filter((x) => x.group === group)
      return {
        key: group,
        name,
        closed: CLOSED.has(name),
        count: items.length,
        rows: items.map((x) => {
          const [label, at] = group === 'resolved' ? ['解決', x.resolved] : ['開始', x.started ?? x.detected]
          return { id: x.id, text: [x.severity?.toUpperCase(), x.id, group === 'active' ? x.lane : '', x.title].filter(Boolean).join(' '), side: x.readError ? '票を読めません' : at ? `${label} ${when(at)}` : '' }
        }),
      }
    }),
    ...(body.unreadable?.length ? [{ key: 'unreadable', name: '読めない行', closed: false, count: body.unreadable.length, rows: body.unreadable.map((text) => ({ text })) }] : []),
  ],
  body: ({ incident: x }) => {
    const f = x.fields
    // 本文は ## の前（あれば）と、## ごとの節に分ける。コードの中の ## は節にしない。
    const sections = [{ name: '', body: '' }]
    let fence = false
    for (const line of x.body.split('\n')) {
      if (/^ {0,3}(```|~~~)/.test(line)) fence = !fence
      const head = !fence && /^## (.+)$/.exec(line)
      if (head) sections.push({ name: head[1].trim(), body: '' })
      else sections.at(-1).body += `${line}\n`
    }
    return {
      title: `${x.id} ${x.title}`,
      facts: [['状態', f.status], ['重さ', f.severity?.toUpperCase()], ['サービス', f.service], ['開始', when(f.started)], ['検知', when(f.detected)], ['緩和', when(f.mitigated)], ['影響の解消', when(f.impact_resolved)], ['解決', when(f.resolved)], ['担当', f.assignee]],
      sections: [...(x.currentStatus ? [{ name: 'Current Status', body: x.currentStatus }] : []), ...sections.filter((s) => s.name || s.body.trim())],
    }
  },
}

const ERRORS = { login: 'ログイン切れです。^L で入り直せます。', missing: '見つかりませんでした。', off: '家で盤の読み取りが止まっています。', cut: '読めませんでした。^R で読み直せます。' }
const problem = ({ status, body }) =>
  status === 401 || status === 403 ? 'login' : status === 404 ? 'missing' : /_disabled$/.test(body?.error ?? '') ? 'off' : 'cut'

// vim と同じ文字での操作。G と gg は端へ。
const VIM = { h: 'left', j: 'down', k: 'up', l: 'right', G: 'end' }

export function createBoard({ get, now = Date.now, onChange = () => {}, refreshMs = 60_000 }) {
  let open = false, tab = 0, detail = null, page = 10, g = false
  const kinds = [TASK, INCIDENT]
  const lists = kinds.map(() => ({ lanes: null, at: 0, tried: 0, error: null, loading: false, folded: new Map(), selected: null, top: 0 }))
  const list = () => lists[tab]

  /** たたんだ列を除いた行。見出しも選べる。 */
  const rows = (l) =>
    (l.lanes ?? []).flatMap((lane) => {
      const closed = l.folded.get(lane.key) ?? lane.closed
      return [{ key: `lane/${lane.key}`, lane, closed }, ...(closed ? [] : lane.rows)]
    })
  const at = (l, all = rows(l)) => Math.max(0, all.findIndex((r) => r.key === l.selected))

  async function load(kind = tab) {
    const l = lists[kind]
    if (l.loading) return
    l.loading = true
    l.tried = now()
    const before = rows(l), old = before[at(l, before)], place = at(l, before)
    try {
      const res = await get(kinds[kind].list)
      if (res.status !== 200) l.error = problem(res)
      else {
        l.lanes = kinds[kind].lanes(res.body)
        // 同じ番号のカードが 2 枚ある時も区別する。
        for (const lane of l.lanes) {
          const seen = new Map()
          lane.rows.forEach((row, i) => {
            const n = seen.get(row.id) ?? 0
            seen.set(row.id, n + 1)
            row.key = row.id ? `${lane.key}/${row.id}/${n}` : `${lane.key}/#${i}`
          })
        }
        l.at = now()
        l.error = null
      }
    } catch {
      l.error = 'cut'
    }
    l.loading = false
    const all = rows(l)
    if (old && !all.some((r) => r.key === l.selected)) {
      // 選んでいた票が別の列へ動いたら追う。無くなったら同じ位置の行にする。
      l.selected = ((old.id && all.find((r) => r.id === old.id)) || all[Math.min(place, all.length - 1)])?.key ?? null
    } else if (!old && all.length) {
      const progress = all.findIndex((r) => r.lane?.name === 'In Progress')
      l.selected = ((all[progress + 1]?.id && progress >= 0 && all[progress + 1]) || all.find((r) => r.id) || all[0]).key
    }
    onChange()
  }

  async function show(id) {
    const mine = { id, kind: tab, body: null, error: null, top: 0 }
    detail = mine
    onChange()
    try {
      const res = await get(kinds[mine.kind].detail(id))
      if (res.status === 200) mine.body = kinds[mine.kind].body(res.body)
      else mine.error = problem(res)
    } catch {
      mine.error = 'cut'
    }
    onChange()
  }

  const half = () => Math.max(1, Math.floor(page / 2))
  function listKey(key) {
    const l = list(), all = rows(l), i = at(l, all)
    const go = (n) => {
      if (all.length) l.selected = all[Math.max(0, Math.min(all.length - 1, n))].key
    }
    const heads = all.flatMap((r, n) => (r.lane ? [n] : []))
    if (key === 'up') go(i - 1)
    else if (key === 'down') go(i + 1)
    else if (key === 'pageup' || key === 'ctrl-b') go(i - page)
    else if (key === 'pagedown' || key === 'ctrl-f') go(i + page)
    else if (key === 'ctrl-u') go(i - half())
    else if (key === 'ctrl-d') go(i + half())
    else if (key === 'home' || key === 'ctrl-a') go(0)
    else if (key === 'end' || key === 'ctrl-e') go(all.length - 1)
    else if (key === 'left') go(heads.filter((n) => n < i).at(-1) ?? 0)
    else if (key === 'right') go(heads.find((n) => n > i) ?? i)
    else if (key === 'tab') {
      tab = 1 - tab
      if (!list().lanes || now() - list().at > refreshMs) void load()
    } else if (key === 'ctrl-r') void load()
    else if (key === 'escape') open = false
    else if (key === 'enter') {
      const row = all[i]
      if (row?.lane) l.folded.set(row.lane.key, !row.closed)
      else if (row?.id) void show(row.id)
    }
  }
  let heads = [], length = 0
  function detailKey(key) {
    const go = (n) => {
      detail.top = Math.max(0, Math.min(Math.max(0, length - page), n))
    }
    if (key === 'up') go(detail.top - 1)
    else if (key === 'down') go(detail.top + 1)
    else if (key === 'pageup' || key === 'ctrl-b') go(detail.top - page + 1)
    else if (key === 'pagedown' || key === 'ctrl-f') go(detail.top + page - 1)
    else if (key === 'ctrl-u') go(detail.top - half())
    else if (key === 'ctrl-d') go(detail.top + half())
    else if (key === 'home' || key === 'ctrl-a') go(0)
    else if (key === 'end' || key === 'ctrl-e') go(length)
    else if (key === 'left') go(heads.filter((n) => n < detail.top).at(-1) ?? 0)
    else if (key === 'right') go(heads.find((n) => n > detail.top) ?? length)
    else if (key === 'ctrl-r') void show(detail.id)
    else if (key === 'escape') detail = null
  }

  function detailLines(cols) {
    const { body, error, id } = detail
    if (!body) return { lines: wrap(`${id}\n\n${error ? ERRORS[error] : '読んでいます…'}`, cols), heads: [] }
    const facts = body.facts.filter(([, v]) => v).map(([k, v]) => `${k}: ${v}`).join('  ')
    const lines = wrap(`${plain(body.title)}\n${plain(facts)}`, cols), found = []
    for (const s of body.sections) {
      lines.push('')
      if (s.name) {
        found.push(lines.length)
        lines.push(clip(`■ ${plain(s.name)}`, cols))
      }
      lines.push(...wrap(plain(s.body.trim()) || '（空）', cols))
    }
    return { lines, heads: found }
  }

  return {
    get open() {
      return open
    },
    toggle() {
      open = !open
      detail = null
      g = false
      if (open && now() - list().tried > 5000) void load()
    },
    /** 読んだ中身を手放して閉じる。 */
    forget() {
      open = false
      detail = null
      for (const l of lists) Object.assign(l, { lanes: null, at: 0, tried: 0, error: null, selected: null })
    },
    /** 一覧を開いている間だけ、時間がたっていれば読み直す。 */
    tick() {
      if (open && !detail && now() - list().tried >= refreshMs) void load()
    },
    input(key) {
      g = false
      if (detail) detailKey(key)
      else listKey(key)
    },
    /** 打った文字。続けて届いた分は 1 字ずつ見る。割り当ての無い字は何もしない。 */
    type(text) {
      for (const ch of text) {
        const top = ch === 'g' && g
        if (top) this.input('home')
        else if (Object.hasOwn(VIM, ch)) this.input(VIM[ch])
        g = ch === 'g' && !top
      }
    },
    /** ちょうど height 行。どの行も cols 桁以内。cursor は選んでいる行。 */
    render(height, cols) {
      page = Math.max(1, height - 1)
      const l = list(), age = l.at ? Math.floor((now() - l.at) / 60_000) : 0
      const fresh = l.loading && !l.lanes ? '読んでいます…' : !l.at ? '' : `${l.error ? '読み直せません・' : ''}${age ? `${age}分前` : 'たった今'}`
      const tabs = kinds.map((k, i) => (i === tab ? `【${k.name}】` : `  ${k.name}  `)).join('')
      const head = clip(`${tabs} 閲覧のみ ${fresh}`, cols)
      let body = [], cursor = 0
      if (detail) {
        // 長い票を 1 打鍵ごとに折り返し直さない（IS01 で重い）。
        if (detail.cols !== cols || detail.from !== (detail.body ?? detail.error)) Object.assign(detail, { cols, from: detail.body ?? detail.error, laid: detailLines(cols) })
        const d = detail.laid
        heads = d.heads
        length = d.lines.length
        detail.top = Math.min(detail.top, Math.max(0, length - page))
        body = d.lines.slice(detail.top, detail.top + page)
      } else if (!l.lanes) body = l.error ? ['', ...wrap(`${kinds[tab].name}を取得できませんでした。${ERRORS[l.error]}`, cols)] : []
      else {
        const all = rows(l), i = at(l, all)
        l.top = Math.max(0, Math.min(l.top, i, all.length - page))
        if (i >= l.top + page) l.top = i - page + 1
        cursor = i - l.top
        body = all.slice(l.top, l.top + page).map((r, n) => {
          const mark = n === cursor ? '>' : ' '
          if (r.lane) return clip(`${mark}${r.closed ? '＋' : '－'}${sanitize(r.lane.name)} ${r.lane.count}`, cols)
          const side = clip(sanitize(r.side ?? '').replace(/\n/g, ' '), Math.floor(cols / 3)), room = cols - 4 - (side ? width(side) + 1 : 0)
          const text = clip(plain(r.text).replace(/\n/g, ' '), room)
          return `${mark}   ${text}${side ? ' '.repeat(room - width(text) + 1) + side : ''}`
        })
      }
      body = body.slice(0, page)
      while (body.length < page) body.push('')
      const help = detail ? '↑↓jk 送る  ←→hl 節  Esc 一覧へ  ^O 会話へ' : '↑↓jk 選ぶ  ←→hl 列  Enter 開く  Tab 盤を替える  Esc 会話へ'
      return { lines: [head, ...body], cursor: detail ? 0 : cursor + 1, help }
    },
  }
}
