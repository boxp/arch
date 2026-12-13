import { must } from '../must'
import { createFollower } from './scroll'
type Tool = {
  id: string
  kind: 'tool'
  tool: string
  detail?: string
  status: 'running' | 'done' | 'failed' | 'interrupted' | 'unconfirmed'
  startedAt: number
  durationMs?: number
  durationSource?: 'execution' | 'events'
  runningMs?: number
  startMissing?: true
  result?: string
  argsState?: 'full' | 'preview'
}
export type Field = { key: string; value: string; truncated: boolean }
export type StepDetail = { tool: string; source: 'args' | 'preview'; fields: Field[]; omitted?: true }
/** 手順を開いた時に取り寄せる実引数（BFF が伏字済み）。形が違えば表示しない。 */
export function validateDetail(value: unknown): StepDetail | null {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return null
  const d = value as Record<string, unknown>
  if (
    typeof d.tool !== 'string' ||
    !/^[A-Za-z0-9_.:-]{1,64}$/.test(d.tool) ||
    (d.source !== 'args' && d.source !== 'preview') ||
    !Array.isArray(d.fields) ||
    d.fields.length > 24 ||
    (d.omitted !== undefined && d.omitted !== true)
  )
    return null
  const fields: Field[] = []
  for (const v of d.fields) {
    if (!v || typeof v !== 'object' || Array.isArray(v)) return null
    const f = v as Record<string, unknown>
    if (
      typeof f.key !== 'string' ||
      !/^[A-Za-z0-9_.-]{1,64}$/.test(f.key) ||
      typeof f.value !== 'string' ||
      f.value.length > 20001 ||
      typeof f.truncated !== 'boolean'
    )
      return null
    fields.push({ key: f.key, value: f.value, truncated: f.truncated })
  }
  return { tool: d.tool, source: d.source, fields, ...(d.omitted === true ? { omitted: true as const } : {}) }
}
const FIELD_LABELS: Record<string, string> = {
  command: 'コマンド',
  code: 'コード',
  path: 'パス',
  query: '検索語',
  name: '名前',
  file_path: 'ファイル',
  old_string: '置換前',
  new_string: '置換後',
  patch: 'パッチ',
  content: '内容',
  mode: '方式',
  replace_all: 'すべて置換',
  offset: '開始行',
  limit: '行数',
  url: 'URL',
  urls: 'URL',
  pattern: '検索パターン',
}
export function fieldLabel(tool: string, key: string): string {
  if (key === 'path' && ['patch', 'write_file'].includes(tool)) return '対象'
  if (key === 'name' && tool.startsWith('skill')) return 'スキル名'
  return FIELD_LABELS[key] ?? key
}
/** 主な引数（コマンド・パス・検索語など）を先に、変更内容をその次に並べる。残りは届いた順。 */
export function orderFields(fields: Field[]): Field[] {
  const first = [
    'command',
    'code',
    'query',
    'name',
    'path',
    'file_path',
    'url',
    'urls',
    'pattern',
    'mode',
    'old_string',
    'new_string',
    'patch',
    'content',
  ]
  const rank = (k: string) => (first.includes(k) ? first.indexOf(k) : first.length)
  return fields
    .map((f, i) => ({ f, i }))
    .sort((a, b) => rank(a.f.key) - rank(b.f.key) || a.i - b.i)
    .map((x) => x.f)
}
type Note = { id: string; kind: 'note'; text: string; at: number }
export type Activity = { steps: (Tool | Note)[]; writing: boolean; dropped: number }
export function validateActivity(value: unknown): Activity | null {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return null
  const a = value as Record<string, unknown>
  if (
    !Array.isArray(a.steps) ||
    a.steps.length > 40 ||
    typeof a.writing !== 'boolean' ||
    !Number.isSafeInteger(a.dropped) ||
    (a.dropped as number) < 0
  )
    return null
  const steps: Activity['steps'] = []
  for (const v of a.steps) {
    if (!v || typeof v !== 'object' || Array.isArray(v)) continue
    const s = v as Record<string, unknown>
    if (typeof s.id !== 'string' || !/^[tn]\d{1,16}$/.test(s.id)) continue
    if (
      s.kind === 'note' &&
      typeof s.text === 'string' &&
      s.text.length <= 401 &&
      typeof s.at === 'number' &&
      Number.isFinite(s.at)
    )
      steps.push({ id: s.id, kind: 'note', text: s.text, at: s.at })
    else if (
      s.kind === 'tool' &&
      typeof s.tool === 'string' &&
      /^[A-Za-z0-9_.:-]{1,64}$/.test(s.tool) &&
      ['running', 'done', 'failed', 'interrupted', 'unconfirmed'].includes(String(s.status)) &&
      typeof s.startedAt === 'number' &&
      Number.isFinite(s.startedAt) &&
      (s.detail === undefined || (typeof s.detail === 'string' && s.detail.length <= 161)) &&
      (s.result === undefined || (typeof s.result === 'string' && s.result.length <= 201)) &&
      (s.runningMs === undefined ||
        (typeof s.runningMs === 'number' &&
          Number.isFinite(s.runningMs) &&
          s.runningMs >= 0 &&
          s.runningMs <= 86400000)) &&
      (s.startMissing === undefined || s.startMissing === true) &&
      (s.argsState === undefined || s.argsState === 'full' || s.argsState === 'preview') &&
      (s.durationMs === undefined ||
        (typeof s.durationMs === 'number' &&
          Number.isInteger(s.durationMs) &&
          s.durationMs >= 0 &&
          s.durationMs <= 86400000))
    )
      steps.push({
        id: s.id,
        kind: 'tool',
        tool: s.tool,
        status: s.status as Tool['status'],
        startedAt: s.startedAt,
        ...(typeof s.detail === 'string' ? { detail: s.detail } : {}),
        ...(typeof s.result === 'string' ? { result: s.result } : {}),
        ...(typeof s.durationMs === 'number' ? { durationMs: s.durationMs } : {}),
        ...(s.durationSource === 'execution' || s.durationSource === 'events'
          ? { durationSource: s.durationSource }
          : {}),
        ...(typeof s.runningMs === 'number' ? { runningMs: s.runningMs } : {}),
        ...(s.startMissing === true ? { startMissing: true as const } : {}),
        ...(s.argsState === 'full' || s.argsState === 'preview' ? { argsState: s.argsState } : {}),
      })
  }
  return { steps, writing: a.writing, dropped: a.dropped as number }
}
export function toolLabel(tool: string): { noun: string; doing: string; name: string } {
  const labels: Record<string, [string, string]> = {
    tool_call: ['ツール呼び出し', 'ツールを呼び出して'],
    tool_search: ['ツール探し', '使えるツールを探して'],
    tool_describe: ['ツールの説明確認', 'ツールの説明を読んで'],
    terminal: ['コマンド', 'コマンドを実行'],
    execute_code: ['コマンド', 'コマンドを実行'],
    process: ['コマンド', 'コマンドを実行'],
    read_file: ['ファイル', 'ファイルを読んで'],
    write_file: ['ファイル', 'ファイルを書き換えて'],
    patch: ['ファイル', 'ファイルを書き換えて'],
    search_files: ['ファイル', 'ファイルを探して'],
    web_search: ['Web', 'Web を検索'],
    web_extract: ['Web', 'Web ページを見て'],
    vision_analyze: ['画像', '画像を見て'],
    image_generate: ['画像', '画像を作って'],
    memory: ['記憶', '記憶を確認'],
    session_search: ['会話', '過去の会話を探して'],
    skill_view: ['手順書', '手順書を確認'],
    skills_list: ['手順書', '手順書を確認'],
    skill_manage: ['手順書', '手順書を確認'],
    delegate_task: ['担当', '別の担当に任せて'],
    todo_list: ['やること', 'やることを整理'],
    todo: ['やること', 'やることを整理'],
    cronjob_manage: ['予定', '予定を確認'],
    cronjob: ['予定', '予定を確認'],
    text_to_speech: ['音声', '音声を作って'],
    clarify: ['確認事項', '確認事項をまとめて'],
  }
  const [noun, name] =
    labels[tool] ??
    (tool.startsWith('browser_')
      ? ['Web', 'Web ページを見て']
      : tool.startsWith('mcp_')
        ? ['外部ツール', '外部ツールを使って']
        : [`ツール（${tool}）`, `ツール（${tool}）を使って`])
  if (tool === 'tool_call') return { noun, name: 'ツール呼び出し', doing: 'ツールを呼び出しています' }
  if (tool === 'tool_search') return { noun, name: 'ツール探し', doing: '使えるツールを探しています' }
  if (tool === 'tool_describe') return { noun, name: 'ツールの説明確認', doing: 'ツールの説明を読んでいます' }
  const names: Record<string, string> = {
    terminal: 'コマンド実行',
    execute_code: 'コマンド実行',
    process: 'コマンド実行',
    read_file: 'ファイル読込',
    write_file: 'ファイル編集',
    patch: 'ファイル編集',
    search_files: 'ファイル検索',
    web_search: 'Web検索',
    web_extract: 'Webページ閲覧',
    vision_analyze: '画像確認',
    image_generate: '画像生成',
    memory: '記憶確認',
    session_search: '過去会話の検索',
    skill_view: '手順書確認',
    skills_list: '手順書確認',
    skill_manage: '手順書確認',
    delegate_task: '別担当へ委任',
    todo_list: 'やること整理',
    todo: 'やること整理',
    cronjob_manage: '予定確認',
    cronjob: '予定確認',
    text_to_speech: '音声生成',
    clarify: '確認事項の整理',
  }
  return {
    noun,
    name:
      names[tool] ??
      (tool.startsWith('browser_')
        ? 'Webページ閲覧'
        : tool.startsWith('mcp_')
          ? '外部ツール利用'
          : `ツール利用（${tool}）`),
    doing: name.endsWith('て') ? `${name}います` : `${name}しています`,
  }
}
export function activityHeadline(a: Activity, opts: { live: boolean; nowMs: number; receivedAtMs: number }): string {
  const tools = a.steps.filter((s): s is Tool => s.kind === 'tool')
  if (opts.live) {
    const running = tools.filter((s) => s.status === 'running').at(-1)
    return running ? toolLabel(running.tool).doing : a.writing ? '返答を書いています' : '次の手順を待っています'
  }
  if (!tools.length) return `途中のひとこと ${a.steps.length} 件`
  const failed = tools.filter((s) => s.status === 'failed').length,
    interrupted = tools.filter((s) => s.status === 'interrupted').length,
    unconfirmed = tools.filter((s) => s.status === 'unconfirmed').length
  const counts = new Map<string, number>()
  for (const s of tools) counts.set(s.tool, (counts.get(s.tool) ?? 0) + 1)
  const names = [...counts].slice(0, 3).map(([name, count]) => `${toolLabel(name).name}${count > 1 ? `×${count}` : ''}`)
  if (counts.size > 3) names.push('ほか')
  const issues = [
    failed ? `失敗 ${failed}` : '',
    interrupted ? `中断 ${interrupted}` : '',
    unconfirmed ? `結果未確認 ${unconfirmed}` : '',
  ].filter(Boolean)
  return `ツールを ${tools.length} 回使用（${names.join('、')}${issues.length ? `／${issues.join('・')}` : ''}）`
}
export function formatDuration(ms: number): string {
  if (ms < 100) return '0.1秒未満'
  const seconds = Math.max(0, ms) / 1000
  if (seconds < 10) return `${seconds.toFixed(1)}秒`
  if (seconds < 60) return `${Math.floor(seconds)}秒`
  return `${Math.floor(seconds / 60)}分${String(Math.floor(seconds % 60)).padStart(2, '0')}秒`
}
export function activityTime(s: Tool): string {
  if (s.startMissing) return '時間不明（開始記録なし）'
  if (s.status === 'running') return s.runningMs ? runningTime(s.runningMs) : '時間不明'
  if (!s.durationMs) return '時間不明'
  const label = s.durationSource === 'execution' ? '実行 ' : s.durationSource === 'events' ? '通知間隔 ' : ''
  return label + formatDuration(s.durationMs)
}
function runningTime(ms: number) {
  return ms > 0 && ms <= 86400000 ? `開始通知から ${formatDuration(ms)}` : '時間不明'
}
let rootNode: HTMLElement | undefined,
  last = '',
  expanded = false
const follower = createFollower()
let onLayout: (() => void) | undefined
const seen = new Map<string, { at: number; runningMs: number }>()
// 取得済みの実行内容。1 秒ごとの作り直しでも取り直さないよう、描画の外で持つ（次の依頼の開始で消す）。
export type Loaded = { state: 'loading' | 'ready' | 'error'; detail?: StepDetail; forState?: 'full' | 'preview' }
const details = new Map<string, Loaded>(),
  // 一覧が最後に伝えた各手順の引数の状態。取得中に preview から full へ変わった時、応答が返ってから取り直すために持つ。
  argStates = new Map<string, 'full' | 'preview'>()
/** 取得済みの引数が、一覧の伝える今の状態より古い（概要のまま実引数が届いた）なら取り直す。 */
export const detailOutdated = (entry: Loaded | undefined, current: 'full' | 'preview' | undefined) =>
  entry?.state === 'ready' && current !== undefined && entry.forState !== current
/** 実行内容（実引数、未取得の間は開始通知の要約）を表示できる時は、一覧の短い概要を重ねて出さない。 */
export const showsArgs = (entry: Loaded | undefined) =>
  !!entry?.detail && !entry.detail.omitted && entry.detail.fields.length > 0
let loader: ((stepId: string) => Promise<unknown>) | undefined,
  generation = 0,
  active = 0
const queue: string[] = []
/** 手順の行の中に、道具名に続けて実行内容（コマンド・パス・検索語・コード・変更内容）を並べる。 */
function fillPanel(panel: HTMLElement, id: string) {
  const entry = details.get(id),
    note = (text: string) => {
      const p = document.createElement('p')
      p.className = 'activity-args-note'
      p.textContent = text
      return p
    }
  const scroll = [...panel.querySelectorAll('pre')].map((x) => x.scrollTop)
  panel.replaceChildren()
  const preview = panel.parentElement?.querySelector<HTMLElement>('.activity-detail')
  if (preview) preview.hidden = showsArgs(entry)
  const d = entry?.detail
  if (d?.omitted) panel.append(note('古い手順のため実行内容は保持していません'))
  if (d)
    for (const f of orderFields(d.fields)) {
      const box = document.createElement('div')
      box.className = 'activity-arg'
      box.dataset.key = f.key
      const label = document.createElement('span')
      label.className = 'activity-arg-label'
      // 実引数が届く前の要約は項目名を付けず、そのまま実行内容として出す。
      label.textContent = `${d.source === 'preview' ? '' : fieldLabel(d.tool, f.key)}${f.truncated ? '（長いため末尾を省略）' : ''}`
      label.hidden = !label.textContent
      const value = document.createElement('pre')
      value.className = 'activity-arg-value'
      value.tabIndex = 0
      value.textContent = f.value
      box.append(label, value)
      panel.append(box)
    }
  if (entry?.state === 'error') panel.append(note('実行内容を取得できませんでした（一覧を開き直すと再試行します）'))
  panel.hidden = !panel.childElementCount
  panel.querySelectorAll('pre').forEach((x, i) => {
    x.scrollTop = scroll[i] ?? 0
  })
}
const refill = (id: string) => {
  const panel = rootNode?.querySelector<HTMLElement>(`.activity-args[data-step="${id}"]`)
  if (panel) {
    fillPanel(panel, id)
    const list = rootNode?.querySelector<HTMLOListElement>('.activity-steps')
    if (list) follower.pin(list)
    onLayout?.()
  }
}
/** 新しい取り寄せを始めてよいか。一覧を畳んでいる間は、待ち行列に残っていても始めない（同時は 4 件まで）。 */
export const canStartLoad = (open: boolean, running: number, queued: number) => open && running < 4 && queued > 0
function pump() {
  // 手順が多くても照会が一度に集中しないよう、同時に取り寄せるのは 4 件まで。
  // 畳んだ後は、取得中の応答が返っても残りを始めない（開き直した時に ensureDetails から再開する）。
  while (loader && canStartLoad(expanded, active, queue.length)) {
    const id = must(queue.shift()),
      gen = generation,
      forState = details.get(id)?.forState ?? 'preview'
    active++
    loader(id)
      .then(validateDetail, () => null)
      .then((detail) => {
        if (gen !== generation) return
        active--
        details.set(
          id,
          detail ? { state: 'ready', detail, forState } : { state: 'error', detail: details.get(id)?.detail, forState },
        )
        refill(id)
        pump()
        // 取得中に一覧の状態が変わっていた場合は、ここで 1 回だけ取り直す。
        const current = argStates.get(id)
        if (current && expanded && detailOutdated(details.get(id), current)) loadDetail(id, current)
      })
  }
}
function loadDetail(id: string, forState: 'full' | 'preview') {
  if (!loader) return
  details.set(id, { state: 'loading', detail: details.get(id)?.detail, forState })
  queue.push(id)
  pump()
}
/** 手順一覧を開いている間だけ、まだ無い・古くなった実行内容を取り寄せる（畳んだままなら取り寄せない）。 */
function ensureDetails(retryErrors: boolean) {
  if (!expanded) return
  for (const [id, state] of argStates) {
    const entry = details.get(id)
    // 失敗した手順は、一覧を開き直した時と、一覧の伝える状態が変わった時（実引数が届いた時）にだけ取り直す。
    const failed = entry?.state === 'error' && (retryErrors || entry.forState !== state)
    if (!entry || failed || detailOutdated(entry, state)) loadDetail(id, state)
  }
  // 畳んでいる間に待たせていた分を再開する。
  pump()
}
export function tickActivity() {
  if (!rootNode) return
  rootNode.querySelectorAll<HTMLElement>('[data-running-id]').forEach((el) => {
    const at = seen.get(must(el.dataset.runningId))
    if (at !== undefined) el.textContent = runningTime(at.runningMs + Math.max(0, Date.now() - at.at))
  })
}
export function renderActivity(
  root: HTMLElement,
  activity: Activity | null,
  opts: { live: boolean; loadDetail?: (stepId: string) => Promise<unknown>; onLayout?: () => void },
) {
  rootNode = root
  loader = opts.loadDetail
  onLayout = opts.onLayout
  if (!activity) {
    const changed = !root.hidden || root.childElementCount > 0
    root.hidden = true
    root.replaceChildren()
    follower.reset()
    if (changed) onLayout?.()
    last = ''
    expanded = false
    seen.clear()
    details.clear()
    argStates.clear()
    queue.length = 0
    active = 0
    generation++
    return
  }
  const receivedAt = Date.now()
  for (const step of activity.steps)
    if (step.kind === 'tool' && step.status === 'running' && step.runningMs !== undefined)
      seen.set(step.id, { at: receivedAt, runningMs: step.runningMs })
    else if (step.kind === 'tool') seen.delete(step.id)
  const key = JSON.stringify([activity, opts.live, !!opts.loadDetail])
  if (key === last) {
    tickActivity()
    return
  }
  last = key
  const oldTop = root.querySelector<HTMLOListElement>('.activity-steps')?.scrollTop ?? 0
  root.hidden = false
  root.dataset.live = opts.live ? '1' : '0'
  const make = (tag: string, cls: string, text = '') => {
    const el = document.createElement(tag)
    el.className = cls
    el.textContent = text
    return el
  }
  let head = root.querySelector<HTMLButtonElement>('.activity-head')
  let list = root.querySelector<HTMLOListElement>('.activity-steps')
  if (!head || !list) {
    head = document.createElement('button')
    head.type = 'button'
    head.className = 'activity-head'
    head.setAttribute('aria-controls', 'activity-steps')
    const spin = make('span', 'activity-spin')
    spin.setAttribute('aria-hidden', 'true')
    head.append(spin, make('span', 'activity-title'), make('span', 'activity-target'), make('span', 'activity-count'))
    list = document.createElement('ol')
    list.id = 'activity-steps'
    list.className = 'activity-steps'
    root.append(head, list)
    follower.attach(list)
    const button = head,
      steps = list
    head.onclick = () => {
      expanded = !expanded
      button.setAttribute('aria-expanded', String(expanded))
      steps.hidden = !expanded
      ensureDetails(true)
      // 開いた時は、前に上へ戻して読んでいたかどうかに関わらず最新の手順から見せる。
      if (expanded) follower.reset()
      follower.pin(steps)
      onLayout?.()
    }
  }
  head.setAttribute('aria-expanded', String(expanded))
  list.hidden = !expanded
  const title = activityHeadline(activity, { live: opts.live, nowMs: Date.now(), receivedAtMs: Date.now() })
  head.setAttribute('aria-label', `${title}、${activity.steps.length} 手順`)
  must(head.querySelector('.activity-title')).textContent = title
  const running = activity.steps.filter((s): s is Tool => s.kind === 'tool' && s.status === 'running').at(-1)
  must(head.querySelector('.activity-target')).textContent =
    opts.live && running ? `${running.tool}${running.detail ? `: ${running.detail}` : ''}` : ''
  must(head.querySelector('.activity-count')).textContent = `${activity.steps.length} 手順`
  const existing = new Map(
    [...list.children].map((node) => [(node as HTMLElement).dataset.stepKey, node as HTMLElement]),
  )
  const wanted: HTMLElement[] = []
  if (activity.dropped) {
    const signature = String(activity.dropped)
    let row = existing.get('dropped')
    if (!row || row.dataset.signature !== signature) {
      const replacement = make('li', 'activity-dropped', `古い手順 ${activity.dropped} 件は省略しました`)
      replacement.dataset.stepKey = 'dropped'
      replacement.dataset.signature = signature
      row?.replaceWith(replacement)
      row = replacement
    }
    wanted.push(row)
  }
  argStates.clear()
  const restore: (() => void)[] = []
  for (const s of activity.steps) {
    if (s.kind === 'tool' && s.argsState && opts.loadDetail) argStates.set(s.id, s.argsState)
    const signature = JSON.stringify([s, !!opts.loadDetail])
    const old = existing.get(s.id)
    if (old?.dataset.signature === signature) {
      wanted.push(old)
      continue
    }
    const tops = old ? [...old.querySelectorAll('pre')].map((pre) => pre.scrollTop) : []
    const li = document.createElement('li')
    li.dataset.stepKey = s.id
    li.dataset.signature = signature
    li.dataset.kind = s.kind
    if (s.kind === 'note') li.textContent = s.text
    else {
      li.dataset.status = s.status
      const mark = make('span', 'activity-mark')
      mark.setAttribute('aria-hidden', 'true')
      const label = toolLabel(s.tool)
      li.append(mark, make('span', 'activity-name', label.name))
      if (!label.name.startsWith('ツール利用（')) {
        const parts = s.tool.split('__')
        const name =
          parts.length === 3 && parts[0] === 'mcp' && parts[1] && parts[2] ? `${parts[1]} / ${parts[2]}` : s.tool
        li.append(make('code', 'activity-tool', name))
      }
      const time = make('span', 'activity-time', activityTime(s))
      if (s.status === 'running' && !s.startMissing && s.runningMs) time.dataset.runningId = s.id
      li.append(time)
      if (s.detail) li.append(make('span', 'activity-detail', s.detail))
      if (s.result) li.append(make('span', 'activity-result', s.result))
      if (s.argsState && opts.loadDetail) {
        argStates.set(s.id, s.argsState)
        const panel = make('div', 'activity-args')
        panel.id = `activity-args-${s.id}`
        panel.dataset.step = s.id
        panel.dataset.tool = s.tool
        li.append(panel)
        fillPanel(panel, s.id)
      }
      li.append(
        make(
          'span',
          'sr-only',
          { running: '実行中', done: '完了', failed: '失敗', interrupted: '中断', unconfirmed: '結果未確認' }[s.status],
        ),
      )
    }
    old?.replaceWith(li)
    wanted.push(li)
    // 差し替えた行の中のスクロール位置は、一覧へ入れた後でないと戻せないので後でまとめて戻す。
    if (tops.some(Boolean))
      restore.push(() =>
        li.querySelectorAll('pre').forEach((pre, i) => {
          pre.scrollTop = tops[i] ?? 0
        }),
      )
  }
  const keep = new Set(wanted)
  for (const child of [...list.children]) if (!keep.has(child as HTMLElement)) child.remove()
  for (let i = 0; i < wanted.length; i++) {
    const row = must(wanted[i])
    if (list.children[i] !== row) list.insertBefore(row, list.children[i] ?? null)
  }
  for (const fn of restore) fn()
  if (follower.following()) follower.pin(list)
  else list.scrollTop = oldTop
  onLayout?.()
  ensureDetails(false)
  tickActivity()
}
