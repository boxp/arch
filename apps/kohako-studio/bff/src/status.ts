import { groupDolls, groupRestingDolls } from './dolls.js'
type WindowState =
  | 'ok'
  | 'near_limit'
  | 'exhausted'
  | 'stale'
  | 'freshness_unknown'
  | 'expired'
  | 'not_provided'
  | 'unobserved'
  | 'unavailable'
type Window = {
  name: string
  label: string
  state: WindowState
  usedPercent: number | null
  resetsAt: string | null
  observedAt: string | null
  status: string | null
}
type Pool = {
  id: string
  label: string
  agents: string[]
  windows: Window[]
  state?: 'not_provided' | 'not_applicable'
  note?: string
}
const definitions = [
  {
    id: 'claude_shared',
    label: 'Claude共有（Opus/Fable）',
    agents: ['claude-opus', 'claude-fable', 'fable'],
    windows: [
      ['shared_5h', '5時間'],
      ['shared_7d', '7日'],
    ],
  },
  {
    id: 'claude_fable',
    label: 'Fable専用上限',
    agents: ['claude-fable', 'fable'],
    windows: [['fable_7d', '7日']],
    note: 'Claude共有枠も同時に消費します',
  },
  {
    id: 'claude_opus',
    label: 'Opus専用',
    agents: ['claude-opus'],
    windows: [],
    state: 'not_provided' as const,
    note: '期間別の利用率は提供されていません',
  },
  {
    id: 'codex_shared',
    label: 'Codex共有（codex/sol/astra）',
    agents: ['codex', 'codex-sol', 'codex-sol-xhigh', 'codex-astra'],
    windows: [['primary', '7日']],
  },
  // BOXP-637: Antigravity CLI の /usage。群の中のモデルは 5時間・週の枠を共有するので、群ごとに 1 つの pool にする。
  {
    id: 'antigravity_gemini',
    label: 'Antigravity Gemini群',
    agents: ['antigravity'],
    windows: [
      ['gemini_5h', '5時間'],
      ['gemini_7d', '7日'],
    ],
    note: '群内のGeminiモデルで共有',
  },
  {
    id: 'antigravity_claude_gpt',
    label: 'Antigravity Claude/GPT群',
    agents: [],
    windows: [
      ['claude_gpt_5h', '5時間'],
      ['claude_gpt_7d', '7日'],
    ],
    note: 'Claude CLIの枠とは別',
  },
  { id: 'antigravity_argon', label: 'Antigravity Argon', agents: [], windows: [['argon_7d', '7日']] },
  // BOXP-1415: SuperGrok の週間枠。Chat・動画・Build・Voice で 1 本を共有する。
  {
    id: 'grok_shared',
    label: 'Grok共有（Build/動画/チャット）',
    agents: [],
    windows: [['grok_7d', '7日']],
    note: '動画専用の枠ではありません',
  },
  { id: 'localllm', label: 'ローカルLLM', agents: ['localllm'], windows: [], state: 'not_applicable' as const },
]
const sourceFailure: Record<string, string> = {
  no_snapshot: '未観測',
  parse_error: '集計データの読み取り失敗',
  not_installed: 'CLI未導入',
  timeout: 'CLI応答なし',
  auth_required: '未ログイン',
  unsupported_auth: 'API鍵接続のため枠なし',
  unsupported_cli: 'CLIが枠の取得に未対応',
  command_failed: 'CLI失敗',
  invalid_output: '応答の読み取り失敗',
}
const pools = (state: WindowState): Pool[] =>
  definitions.map((p) => ({
    ...p,
    windows: p.windows.map(([name, label]) => ({
      name,
      label,
      state,
      usedPercent: null,
      resetsAt: null,
      observedAt: null,
      status: null,
    })),
  }))
const iso = (n: number | undefined) =>
  n !== undefined && Number.isFinite(n) && Math.abs(n) <= 8640000000000 / 1000 ? new Date(n * 1000).toISOString() : null
const labelsAllowed: Record<string, string[]> = {
  provider: ['claude', 'codex', 'antigravity', 'grok'],
  limit: [
    'five_hour',
    'seven_day',
    'seven_day_overage_included',
    'primary',
    'gemini_5h',
    'gemini_weekly',
    '3p_5h',
    '3p_weekly',
    'gemini_argon_wtu_weekly',
    'weekly',
  ],
  name: [
    'shared_5h',
    'shared_7d',
    'fable_7d',
    'primary',
    'gemini_5h',
    'gemini_7d',
    'claude_gpt_5h',
    'claude_gpt_7d',
    'argon_7d',
    'grok_7d',
  ],
  window: ['5h', '7d'],
  status: ['allowed', 'allowed_warning', 'rejected'],
  state: ['ok', ...Object.keys(sourceFailure)],
}
type Sample = { metric: string; labels: Record<string, string>; value: number }
function parseMetrics(text: string): Sample[] {
  const samples: Sample[] = []
  let found = false
  for (const line of text.split(/\r?\n/)) {
    const s = line.trim()
    if (!s || s.startsWith('#') || !s.startsWith('ai_subscription_')) continue
    const m = /^(ai_subscription_[a-zA-Z0-9_]+)(?:\{([^}]*)\})?\s+([^\s]+)(?:\s+\d+)?$/.exec(s)
    if (!m) throw Error('invalid metrics')
    found = true
    const labels: Record<string, string> = {}
    let valid = true
    if (m[2])
      for (const part of m[2].split(',')) {
        const pair = /^\s*([a-z_]+)="([^"\\]*)"\s*$/.exec(part)
        if (!pair || !labelsAllowed[pair[1]]?.includes(pair[2]) || pair[1] in labels) {
          valid = false
          break
        }
        labels[pair[1]] = pair[2]
      }
    const value = Number(m[3])
    if (valid && Number.isFinite(value)) samples.push({ metric: m[1], labels, value })
  }
  if (!found) throw Error('no subscription metrics')
  return samples
}
export function parseQuota(text: string, now: number) {
  const samples = parseMetrics(text),
    get = (metric: string, match: Record<string, string> = {}) =>
      samples.find(
        (s) => s.metric === `ai_subscription_${metric}` && Object.entries(match).every(([k, v]) => s.labels[k] === v),
      )?.value
  if (get('metrics_file_present') === 0) throw Error('subscription metrics file missing')
  const result = pools('unobserved')
  const keys: Record<string, [string, string]> = {
    shared_5h: ['claude', 'five_hour'],
    shared_7d: ['claude', 'seven_day'],
    fable_7d: ['claude', 'seven_day_overage_included'],
    primary: ['codex', 'primary'],
    gemini_5h: ['antigravity', 'gemini_5h'],
    gemini_7d: ['antigravity', 'gemini_weekly'],
    claude_gpt_5h: ['antigravity', '3p_5h'],
    claude_gpt_7d: ['antigravity', '3p_weekly'],
    argon_7d: ['antigravity', 'gemini_argon_wtu_weekly'],
    grok_7d: ['grok', 'weekly'],
  }
  for (const pool of result)
    for (const w of pool.windows) {
      const [provider, limit] = keys[w.name],
        match = { provider, limit, name: w.name },
        present = get('window_present', match)
      const series = samples.filter(
        (s) =>
          s.metric.startsWith('ai_subscription_window_') && Object.entries(match).every(([k, v]) => s.labels[k] === v),
      )
      const value = get('window_used_percent', match),
        reset = get('window_resets_at_seconds', match),
        observed = get('window_observed_timestamp_seconds', match),
        expired = get('window_expired', match)
      const status =
        series.find((s) => s.metric === 'ai_subscription_window_status' && s.value === 1)?.labels.status ?? null
      w.usedPercent = value ?? null
      w.resetsAt = iso(reset)
      w.observedAt = iso(observed)
      w.status = status
      w.state =
        present === 0
          ? 'not_provided'
          : !series.length
            ? 'unobserved'
            : expired === 1 || (reset !== undefined && reset * 1000 <= now)
              ? 'expired'
              : status === 'rejected'
                ? 'exhausted'
                : observed === undefined || !Number.isFinite(observed)
                  ? value !== undefined || status !== null
                    ? 'freshness_unknown'
                    : 'unobserved'
                  : observed * 1000 < now - 86400000
                    ? 'stale'
                    : status === 'allowed_warning' || (value !== undefined && value >= 90)
                      ? 'near_limit'
                      : value !== undefined
                        ? 'ok'
                        : 'unobserved'
    }
  const up = (provider: string) => {
    const n = get('source_up', { provider })
    return n === undefined ? null : n === 1
  }
  const addNote = (prefix: string, text: string) => {
    for (const pool of result)
      if (pool.id.startsWith(prefix)) pool.note = pool.note ? `${pool.note}・${text}` : text
  }
  // 動画ごとの消費は取れないので、実測できる呼び出し回数だけを添える（無ければ書かない）。
  const videoCalls = get('video_calls', { provider: 'grok', name: 'grok_7d' })
  if (videoCalls !== undefined) addNote('grok_', `この期間の動画ツール呼び出し ${videoCalls}回`)
  // 最新の取得が失敗した提供元は、前回の観測を残したまま理由を添える（0% や無制限とは読まない）。
  for (const provider of ['antigravity', 'grok']) {
    if (up(provider) !== false) continue
    const state = samples.find(
      (s) => s.metric === 'ai_subscription_source_state' && s.labels.provider === provider && s.value === 1,
    )?.labels.state
    addNote(`${provider}_`, `最新の取得: ${(state && sourceFailure[state]) ?? '不明'}`)
  }
  return {
    state: 'ok' as const,
    fetchedAt: new Date(now).toISOString(),
    generatedAt: iso(get('generated_timestamp_seconds')),
    fileAgeSeconds: get('metrics_file_age_seconds') ?? null,
    sourceUp: { claude: up('claude'), codex: up('codex'), antigravity: up('antigravity'), grok: up('grok') },
    pools: result,
  }
}
const detailKeys = [
  'title',
  'lane',
  'assignee',
  'status',
  'ticketUpdatedAt',
  'latestNoteAt',
  'latestNoteSource',
  'progress',
  'blocker',
  'decision',
  'readError',
] as const
export type TicketDetail = { id: string } & Record<(typeof detailKeys)[number], string | null>
/** BOXP-766: 人形を押した時だけ返す票の中身。投影の値を文字列だけ写す（それ以外は null）。 */
function detailOf(id: string, item: Record<string, unknown>): TicketDetail {
  const d = { id } as TicketDetail
  for (const k of detailKeys) d[k] = typeof item[k] === 'string' ? item[k] : null
  return d
}
export function parseBoard(data: unknown, now: number) {
  if (!data || typeof data !== 'object' || Array.isArray(data)) throw Error('invalid board')
  const x = data as Record<string, unknown>
  if (
    x.schema !== 'kohako-board/v1' ||
    typeof x.generatedAt !== 'string' ||
    !Number.isFinite(Date.parse(x.generatedAt)) ||
    typeof x.boardUpdatedAt !== 'string' ||
    !Number.isFinite(Date.parse(x.boardUpdatedAt)) ||
    !Number.isInteger(x.total) ||
    !Number.isInteger(x.limit) ||
    typeof x.truncated !== 'boolean' ||
    !Array.isArray(x.items) ||
    x.items.some((i) => !i || typeof i !== 'object' || Array.isArray(i) || typeof i.lane !== 'string')
  )
    throw Error('invalid board')
  type Entry = { assignee: string; conflict: boolean; mismatch: boolean; detail: TicketDetail }
  // BOXP-912: Waiting の票は作業中とは別に数え、休憩姿の人形にする（仕様 8 章 W1）。
  const unique = new Map<string, Entry>(),
    waiting = new Map<string, Entry>()
  for (const item of x.items) {
    if (typeof item.id !== 'string' || !/^BOXP-\d+$/.test(item.id)) continue
    const lane = item.lane === 'In Progress' ? unique : item.lane === 'Waiting' ? waiting : null
    if (!lane) continue
    const assignee = typeof item.assignee === 'string' && item.assignee.trim() ? item.assignee.trim() : 'unknown',
      old = lane.get(item.id)
    if (old) {
      old.conflict ||= old.assignee !== assignee
      old.mismatch ||= item.laneStatusMismatch === true
    } else
      lane.set(item.id, {
        assignee,
        conflict: false,
        mismatch: item.laneStatusMismatch === true,
        detail: detailOf(item.id, item),
      })
  }
  const counts = new Map<string, number>(),
    conflicts: string[] = []
  let mismatch = 0
  for (const [id, item] of unique) {
    const agent = item.conflict ? 'unknown' : item.assignee
    counts.set(agent, (counts.get(agent) ?? 0) + 1)
    if (item.conflict) conflicts.push(id)
    if (item.mismatch) mismatch++
  }
  return {
    state: 'ok' as const,
    fetchedAt: new Date(now).toISOString(),
    boardUpdatedAt: x.boardUpdatedAt,
    inProgress: {
      total: unique.size,
      complete: !(x.truncated && x.items.every((i) => i.lane === 'In Progress')),
      byAgent: [...counts]
        .map(([agent, count]) => ({ agent, count }))
        .sort((a, b) => b.count - a.count || a.agent.localeCompare(b.agent)),
      conflicts: conflicts.sort(),
      laneStatusMismatch: mismatch,
    },
    ids: [...unique.keys()].sort(),
    dolls: groupDolls([...unique].filter(([, i]) => !i.conflict).map(([id, i]) => ({ id, assignee: i.assignee }))),
    // W7: 投影が切られ、Done が 1 件も載っていない時は、Waiting の票が全部載っているとは限らない。
    waiting: { total: waiting.size, complete: !(x.truncated && !x.items.some((i) => i.lane === 'Done')) },
    restingDolls: groupRestingDolls(
      [...waiting].filter(([, i]) => !i.conflict).map(([id, i]) => ({ id, assignee: i.assignee })),
    ),
    details: new Map([...unique, ...waiting].filter(([, i]) => !i.conflict).map(([id, i]) => [id, i.detail] as const)),
  }
}
const unavailableQuota = (now: number) => ({
  state: 'unavailable' as const,
  fetchedAt: new Date(now).toISOString(),
  generatedAt: null,
  fileAgeSeconds: null,
  sourceUp: { claude: null, codex: null, antigravity: null, grok: null },
  pools: pools('unavailable'),
})
const unavailableBoard = (now: number) => ({
  state: 'unavailable' as const,
  fetchedAt: new Date(now).toISOString(),
  boardUpdatedAt: null,
  inProgress: { total: null, complete: false, byAgent: [], conflicts: [], laneStatusMismatch: null },
  ids: [],
  dolls: [] as ReturnType<typeof groupDolls>,
  waiting: { total: null as number | null, complete: false },
  restingDolls: [] as ReturnType<typeof groupRestingDolls>,
  details: new Map<string, TicketDetail>(),
})
export type StatusPayload = {
  schema: 'kohako-home-status/v1'
  generatedAt: string
  quota: ReturnType<typeof parseQuota> | ReturnType<typeof unavailableQuota>
  tasks: Omit<ReturnType<typeof parseBoard> | ReturnType<typeof unavailableBoard>, 'details'>
}
export type TicketResult =
  { state: 'ok'; fetchedAt: string; item: TicketDetail } | { state: 'unavailable' } | { state: 'not_found' }
export function createStatus(opts: { fetch: typeof fetch; now: () => number; quotaUrl: string; boardUrl: string }) {
  async function read(url: string) {
    if (!url) throw Error('disabled')
    const response = await opts.fetch(url, { signal: AbortSignal.timeout(3000), redirect: 'error' })
    if (!response.ok || !response.body) throw Error('fetch failed')
    const reader = response.body.getReader(),
      chunks: Uint8Array[] = []
    let size = 0
    try {
      while (true) {
        const { done, value } = await reader.read()
        if (done) break
        size += value.length
        if (size > 1048576) {
          await reader.cancel()
          throw Error('too large')
        }
        chunks.push(value)
      }
    } finally {
      reader.releaseLock()
    }
    return Buffer.concat(chunks).toString('utf8')
  }
  function cache<T extends { state: string }>(load: () => Promise<T>, fallback: () => T) {
    let value: T | undefined,
      until = 0,
      pending: Promise<T> | undefined
    return () => {
      if (value && opts.now() < until) return Promise.resolve(value)
      if (pending) return pending
      pending = load()
        .catch(fallback)
        .then((v) => {
          value = v
          until = opts.now() + (v.state === 'ok' ? 60000 : 15000)
          return v
        })
        .finally(() => {
          pending = undefined
        })
      return pending
    }
  }
  const quota = cache<StatusPayload['quota']>(
    async () => parseQuota(await read(opts.quotaUrl), opts.now()),
    () => unavailableQuota(opts.now()),
  )
  const board = cache<ReturnType<typeof parseBoard> | ReturnType<typeof unavailableBoard>>(
    async () => parseBoard(JSON.parse(await read(opts.boardUrl)), opts.now()),
    () => unavailableBoard(opts.now()),
  )
  return {
    get: async (): Promise<StatusPayload> => {
      const [q, { details: _, ...tasks }] = await Promise.all([quota(), board()])
      return { schema: 'kohako-home-status/v1', generatedAt: new Date(opts.now()).toISOString(), quota: q, tasks }
    },
    /** BOXP-766/912: 人形を押した時の票の中身。いま In Progress か Waiting にある票だけ（同じ 60 秒のキャッシュから読む）。 */
    ticket: async (id: string): Promise<TicketResult> => {
      const b = await board()
      if (b.state !== 'ok') return { state: 'unavailable' }
      const item = b.details.get(id)
      return item ? { state: 'ok', fetchedAt: b.fetchedAt, item } : { state: 'not_found' }
    },
  }
}
