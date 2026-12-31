/** BOXP-1485: 資料の画像 1 枚の上限。会話・票の欄の vaultImage は 5 MiB のまま。 */
export const NOTE_IMAGE_MAX_BYTES = 30 * 1024 * 1024
export type NoteImage =
  { state: 'ok'; mime: string; size: number; body: ReadableStream<Uint8Array> } | { state: 'not_found' | 'too_large' }
const IMAGE_MIMES = ['image/png', 'image/jpeg', 'image/gif', 'image/webp']
const vaultPathOk = (path: string) =>
  path.length > 0 &&
  path.length <= 1500 &&
  !path.split('/').some((p) => !p || p.startsWith('.')) &&
  // biome-ignore lint/suspicious/noControlCharactersInRegex: vault 相対パスにバックスラッシュと C0 制御文字を含むものを拒否する
  !/[\\\x00-\x1f]/.test(path)

export type Approval = {
  requestId?: string
  generation?: number
  description: string
  command: string
  commandTruncated?: boolean
  /** BOXP-1144: description の全文（改行を残す。APPROVAL_COMMAND_MAX まで）。門の書き込みの確認（パスと本文）を全部出すため。 */
  detail?: string
  detailTruncated?: boolean
  choices: ('once' | 'deny')[]
}
type Result =
  | { status: 'done'; text: string; model?: string }
  | { status: 'failed'; error: string }
  | { status: 'unknown'; error?: string }
export const APPROVAL_COMMAND_MAX = 2000
// POST /v1/runs は Hermes が添付画像の取込み等を終えて 202 を返すまで数十秒〜2分かかることがある
// （2026-11-12 実測: 画像付き 122s/90s、その後ろで待たされたテキスト 65s）。10s で打ち切ると上流では
// run が実行されるのに家では失敗・session 切替になり、返答が届かない孤立 run と二重実行を生むため、作成だけ長く待つ。
export const CREATE_RUN_TIMEOUT_MS = 240_000
// run 受付直後に Hermes の event loop が十数秒止まり、状態確認が 10s で打ち切られることがある
// （2026-11-12 09:09 実測: 画像 run 開始直後に約 15 秒無応答）。1 回の失敗で結果不明とすると、
// BFF 自身が run を止めて session を切り替え、返答を捨ててしまう。連続失敗がこの時間を超えるまでは再確認する。
export const POLL_OUTAGE_MS = 180_000
// BOXP-811: 照合の期限（until）がある時でも、run 受付直後の一時停止程度の無応答は待つ（期限ちょうどの瞬断で受付不明にしない）。
export const OUTAGE_FLOOR_MS = 20_000
export type HermesInput =
  | string
  | { role: 'user'; content: ({ type: 'text'; text: string } | { type: 'image_url'; image_url: { url: string } })[] }[]
export type RunOptions = {
  idempotencyKey: string
  input: HermesInput
  sessionId: string
  instructions: string
  route?: { provider: string; model: string }
  pollMs?: number
  polls?: number
  onApproval?: (runId: string, approval: Approval | null) => void
  onRun?: (runId: string) => void
  /** BOXP-811: 照合の期限（epoch ms）。作成の待ち・照会の連続不通の待ちをこの時刻で打ち切る（実行中の run 自体は打ち切らない）。 */
  until?: number
  /** 送る直前に見る。true なら run を作らずに cancelled で返す。 */
  cancelled?: () => boolean
}
export type SessionInfo = { id: string; userId: string; endedAt: unknown; lastActive: number; messageCount: number }
export type SessionMessage = { role: string; content: string; toolCalls: boolean; at: number }
export type SessionToolRow = {
  role: string
  content: string
  tool_call_id: unknown
  tool_calls: unknown
  timestamp: number
}
// BOXP-799: 構造化警告の surface（家の BFF）。G2 の BFF（even-g2-lab）は "g2"。
const SURFACE = 'home'
export function createHermes({
  url,
  key,
  fetch: fetcher,
  now = Date.now,
  allowedToolsets = [],
  sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms)),
  createTimeoutMs = CREATE_RUN_TIMEOUT_MS,
}: {
  url: string
  key: string
  fetch: typeof fetch
  now?: () => number
  allowedToolsets?: string[]
  sleep?: (ms: number) => Promise<void>
  createTimeoutMs?: number
}) {
  const auth = { Authorization: `Bearer ${key}` }
  async function request(path: string, init: RequestInit, maxBytes = 65536, timeoutMs = 10_000) {
    const controller = new AbortController()
    let timer: ReturnType<typeof setTimeout> | undefined
    try {
      return await Promise.race([
        (async () => {
          const response = await fetcher(url + path, { ...init, signal: controller.signal, redirect: 'error' })
          if (response.status >= 400 && response.status < 500) return { code: String(response.status) }
          if (!response.ok || !response.body) throw Error('upstream')
          const reader = response.body.getReader(),
            chunks: Uint8Array[] = []
          let size = 0
          while (true) {
            const { done, value } = await reader.read()
            if (done) break
            size += value.byteLength
            if (size > maxBytes) {
              await reader.cancel()
              throw Error('oversize')
            }
            chunks.push(value)
          }
          const data: unknown = JSON.parse(Buffer.concat(chunks).toString('utf8'))
          if (!data || typeof data !== 'object' || Array.isArray(data)) throw Error('invalid')
          return { data: data as Record<string, unknown> }
        })(),
        new Promise<never>((_, reject) => {
          timer = setTimeout(() => {
            controller.abort()
            reject(Error('timeout'))
          }, timeoutMs)
        }),
      ])
    } finally {
      clearTimeout(timer)
    }
  }
  // BOXP-799: Hermes の toolset が許可リストと違っても送信は止めず、構造化した警告ログだけにする（Owner 判断 2026-11-29）。
  // 警告は lolice の Loki ruler（KohakoHermesToolsetsWarning）が surface ごとに拾って Alertmanager へ送る。
  // Hermes に届かない（接続失敗・timeout・5xx）時は警告を出さずに例外を投げ、呼出し側で hermes_unavailable にする。
  let toolsetsCheckedAt = -Infinity
  let toolsetsChecking: Promise<void> | undefined
  function warnToolsets(reason: 'mismatch' | 'unreadable', added = '', missing = '') {
    console.warn(
      JSON.stringify({ level: 'warn', event: 'hermes_toolsets_warning', surface: SURFACE, reason, added, missing }),
    )
  }
  async function readToolsets() {
    const result = await request('/v1/toolsets', { headers: auth })
    toolsetsCheckedAt = now()
    const data = result.data?.data
    if (
      !Array.isArray(data) ||
      !data.every((x) => x && typeof x === 'object' && (x.enabled !== true || typeof x.name === 'string'))
    )
      return warnToolsets('unreadable')
    const enabled = new Set<string>(data.filter((x) => x.enabled === true).map((x) => x.name))
    const allowed = new Set(allowedToolsets)
    const added = [...enabled].filter((x) => !allowed.has(x)).sort()
    const missing = [...allowed].filter((x) => !enabled.has(x)).sort()
    if (added.length || missing.length) warnToolsets('mismatch', added.join(','), missing.join(','))
  }
  async function checkToolsets() {
    if (now() - toolsetsCheckedAt < 600_000) return
    // 同時に来た発言は同じ確認を待つ（確認・警告は 10 分に 1 回まで）
    toolsetsChecking ??= readToolsets().finally(() => {
      toolsetsChecking = undefined
    })
    return toolsetsChecking
  }
  // 稼働中の Hermes（session authority あり）は pending_controls の prompt_id と execution_generation を
  // そのまま返す形だけを受け付ける（{request_id, execution_generation, choice} の 3 項目ちょうど）。
  async function approve(
    runId: string,
    choice: 'once' | 'deny',
    requestId?: string,
    generation?: number,
  ): Promise<'ok' | 'not_pending' | 'unknown'> {
    if (!/^[A-Za-z0-9_-]{1,128}$/.test(runId)) return 'not_pending'
    try {
      const result = await request(`/v1/runs/${runId}/approval`, {
        method: 'POST',
        headers: { ...auth, 'Content-Type': 'application/json' },
        body: JSON.stringify(
          requestId && generation !== undefined
            ? { request_id: requestId, execution_generation: generation, choice }
            : { choice, ...(requestId ? { request_id: requestId } : {}) },
        ),
      })
      // 承認が既に無い（404/409）ことを Hermes が明示した時だけ not_pending。429/400 等は承認が残りうるので unknown。
      if (!result.code) return 'ok'
      return result.code === '404' || result.code === '409' ? 'not_pending' : 'unknown'
    } catch {
      return 'unknown'
    }
  }
  async function execute(options: RunOptions): Promise<Result> {
    try {
      await checkToolsets()
    } catch {
      return { status: 'failed', error: 'hermes_unavailable' }
    }
    if (options.cancelled?.()) return { status: 'failed', error: 'cancelled' }
    try {
      const post = await request(
        '/v1/runs',
        {
          method: 'POST',
          headers: { ...auth, 'Content-Type': 'application/json', 'Idempotency-Key': options.idempotencyKey },
          body: JSON.stringify({
            input: options.input,
            session_id: options.sessionId,
            instructions: options.instructions,
            // BOXP-706: モデルの指定だけを足す。推論の強さなどは付けない（Hermes の既定のまま）。
            ...(options.route ? { provider: options.route.provider, model: options.route.model } : {}),
          }),
        },
        65536,
        options.until === undefined
          ? createTimeoutMs
          : Math.min(createTimeoutMs, Math.max(OUTAGE_FLOOR_MS, options.until - now())),
      )
      if (post.code) return { status: 'failed', error: post.code }
      const id = post.data?.run_id
      if (typeof id !== 'string' || !/^[A-Za-z0-9_-]{1,128}$/.test(id))
        return { status: 'unknown', error: 'hermes_schema' }
      options.onRun?.(id)
      return await poll(id, options)
    } catch {
      return { status: 'unknown', error: 'hermes_unreachable' }
    }
  }
  /** 既に受理済みの run を追跡し直す（BFF 再起動後に通知返信の会話を再開する用。新しい run は作らない）。 */
  async function poll(
    id: string,
    options: Pick<RunOptions, 'pollMs' | 'polls' | 'onApproval' | 'until'>,
  ): Promise<Result> {
    try {
      let waiting = false,
        pollErrors = 0,
        outageSince: number | undefined
      for (let i = 0; i < (options.polls ?? 300); i++) {
        let poll: Awaited<ReturnType<typeof request>>
        try {
          poll = await request(`/v1/runs/${id}`, { headers: auth }, 262144) // 図の HTML を含む返答（最大 24000 字）を受け取れる大きさ
        } catch (e) {
          // 応答の大きさ・形式の不正は待っても直らないので結果不明として返す。
          if (e instanceof SyntaxError || (e instanceof Error && (e.message === 'oversize' || e.message === 'invalid')))
            return { status: 'unknown', error: 'hermes_schema' }
          // timeout・切断・5xx は一時的な無応答として、連続 POLL_OUTAGE_MS までは同じ run を再確認する（停止・再作成しない）。
          outageSince ??= now()
          const limit =
            options.until === undefined
              ? POLL_OUTAGE_MS
              : Math.min(POLL_OUTAGE_MS, Math.max(OUTAGE_FLOOR_MS, options.until - outageSince))
          if (now() - outageSince >= limit) return { status: 'unknown', error: 'hermes_unreachable' }
          await sleep(options.pollMs ?? 2000)
          continue
        }
        outageSince = undefined
        // 4xx（429 等）は上流 run の終了を意味しない。429 は待って再確認し、それ以外/上限超過は結果未確認(unknown)として
        // 呼出し側に上流停止と session 切替をさせる（failed で返すと同 session で次の run が並行実行される）。
        if (poll.code) {
          if (poll.code === '429' && ++pollErrors <= 5) {
            await sleep(options.pollMs ?? 2000)
            continue
          }
          return { status: 'unknown', error: `hermes_poll_${poll.code}` }
        }
        pollErrors = 0
        const status = poll.data?.status
        if (status === 'waiting_for_approval') {
          // 稼働版は pending_controls[{kind:'approval', prompt_id, execution_generation, ...}]、旧版は approval{request_id, ...}。
          const controls = Array.isArray(poll.data?.pending_controls) ? (poll.data.pending_controls as unknown[]) : []
          const control = controls.find(
            (x): x is Record<string, unknown> =>
              !!x && typeof x === 'object' && (x as Record<string, unknown>).kind === 'approval',
          )
          const raw =
            control ??
            (poll.data?.approval && typeof poll.data.approval === 'object'
              ? (poll.data.approval as Record<string, unknown>)
              : {})
          const strip = (value: unknown) => (typeof value === 'string' ? value.replace(/\p{Cc}/gu, ' ').trim() : '')
          const clean = (value: unknown) => strip(value).slice(0, 160)
          // command は Owner が許可対象を確認する本体なので切り詰めず、収まらない場合は印を付けて拒否のみにする。
          // 改行等の制御文字は空白へ潰さず原文のまま渡す（複数コマンドを 1 行に見せないため。判定と表示は approvalSummary 側）。
          const command = typeof raw.command === 'string' ? raw.command.trim() : ''
          const detail = typeof raw.description === 'string' ? raw.description.trim() : ''
          const rawId = control ? raw.prompt_id : raw.request_id
          const requestId = typeof rawId === 'string' && /^[\x21-\x7e]{1,256}$/.test(rawId) ? rawId : undefined
          const generation =
            control && Number.isSafeInteger(raw.execution_generation) ? (raw.execution_generation as number) : undefined
          const choices: Approval['choices'] =
            Array.isArray(raw.choices) && raw.choices.includes('once') && raw.choices.includes('deny')
              ? ['once', 'deny']
              : ['deny']
          options.onApproval?.(id, {
            requestId,
            generation,
            description: clean(raw.description),
            command: command.slice(0, APPROVAL_COMMAND_MAX),
            commandTruncated: command.length > APPROVAL_COMMAND_MAX,
            detail: detail.slice(0, APPROVAL_COMMAND_MAX),
            detailTruncated: detail.length > APPROVAL_COMMAND_MAX,
            choices,
          })
          waiting = true
          await sleep(options.pollMs ?? 2000)
          continue
        }
        if (waiting) {
          options.onApproval?.(id, null)
          waiting = false
        }
        if (status === 'completed')
          return typeof poll.data?.output === 'string'
            ? {
                status: 'done',
                text: poll.data.output.trim(),
                ...(typeof poll.data.model === 'string' ? { model: poll.data.model.slice(0, 64) } : {}),
              }
            : { status: 'unknown', error: 'hermes_schema' }
        if (status === 'failed')
          return {
            status: 'failed',
            error:
              typeof poll.data?.error === 'string' && /^[a-z_]{1,40}$/.test(poll.data.error)
                ? poll.data.error
                : 'failed',
          }
        if (status === 'cancelled' || status === 'interrupted') return { status: 'failed', error: status }
        if (status !== 'queued' && status !== 'running' && status !== 'stopping')
          return { status: 'unknown', error: 'hermes_schema' }
        await sleep(options.pollMs ?? 2000)
      }
      return { status: 'unknown', error: 'hermes_timeout' }
    } catch {
      return { status: 'unknown', error: 'hermes_unreachable' }
    }
  }
  async function events(
    runId: string,
    onEvent: (event: Record<string, unknown>) => void,
    signal: AbortSignal,
  ): Promise<boolean> {
    // 戻り値: run の終端イベントまで欠けなく読めたら true（BOXP-1023 §7.8.4 の道具の確認に使う）。
    // 4xx（再起動後に流れが無いなど）・中断・再接続の上限・終端の無い stream closed・欠落の通知（replay.truncated）は false。
    if (!/^[A-Za-z0-9_-]{1,128}$/.test(runId)) return false
    let lastSeq = -1,
      failures = 0,
      truncated = false
    while (!signal.aborted && failures < 30) {
      const controller = new AbortController(),
        abort = () => controller.abort()
      signal.addEventListener('abort', abort, { once: true })
      let timer: ReturnType<typeof setTimeout> | undefined
      const reset = () => {
        clearTimeout(timer)
        timer = setTimeout(abort, 25000)
      }
      try {
        reset()
        const response = await fetcher(`${url}/v1/runs/${runId}/events`, {
          headers: {
            ...auth,
            Accept: 'text/event-stream',
            ...(lastSeq >= 0 ? { 'Last-Event-ID': String(lastSeq) } : {}),
          },
          signal: controller.signal,
          redirect: 'error',
        })
        if (response.status >= 400 && response.status < 500) return false
        if (!response.ok || !response.body) throw Error('stream')
        const reader = response.body.getReader(),
          decoder = new TextDecoder()
        let buffer = ''
        while (!signal.aborted) {
          const chunk = await reader.read()
          if (chunk.done) break
          reset()
          buffer += decoder.decode(chunk.value, { stream: true })
          buffer = buffer.replace(/\r\n/g, '\n')
          for (let end = buffer.indexOf('\n\n'); end >= 0; end = buffer.indexOf('\n\n')) {
            const frame = buffer.slice(0, end)
            buffer = buffer.slice(end + 2)
            let id: string | undefined
            const data: string[] = []
            let closed = false
            for (const line of frame.split('\n')) {
              if (line.trim() === ': stream closed') closed = true
              else if (line.startsWith('id:')) id = line.slice(3).trim()
              else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''))
            }
            if (id && /^\d+$/.test(id) && Number.isSafeInteger(Number(id))) lastSeq = Number(id)
            if (data.length)
              try {
                const value: unknown = JSON.parse(data.join('\n'))
                if (value && typeof value === 'object' && !Array.isArray(value)) {
                  failures = 0
                  const e = value as Record<string, unknown>
                  if (e.event === 'replay.truncated') truncated = true
                  try {
                    onEvent(e)
                  } catch {
                    /* 表示側の失敗は購読を止めない */
                  }
                  if (
                    typeof e.event === 'string' &&
                    ['run.completed', 'run.failed', 'run.cancelled', 'run.interrupted'].includes(e.event)
                  )
                    return !truncated
                }
              } catch {
                /* 不正なフレームは捨てる */
              }
            if (closed) return false
          }
          if (buffer.length > 256 * 1024) {
            void reader.cancel().catch(() => {})
            break
          }
        }
      } catch {
        /* 再接続する */
      } finally {
        clearTimeout(timer)
        controller.abort()
        signal.removeEventListener('abort', abort)
      }
      if (signal.aborted) return false
      failures++
      let wake: () => void = () => {}
      try {
        await Promise.race([
          sleep(Math.min(5000, 1000 * 2 ** (failures - 1))),
          new Promise<void>((resolve) => {
            wake = resolve
            if (signal.aborted) resolve()
            else signal.addEventListener('abort', wake, { once: true })
          }),
        ])
      } catch {
        return false
      } finally {
        signal.removeEventListener('abort', wake)
      }
    }
    return false
  }
  async function toolCalls(sessionId: string): Promise<{ id: string; name: string; args: Record<string, unknown> }[]> {
    if (!/^[A-Za-z0-9_.:-]{1,128}$/.test(sessionId)) return []
    try {
      const result = await request(
        `/api/sessions/${encodeURIComponent(sessionId)}/messages?order=latest&limit=200`,
        { headers: auth },
        2 * 1024 * 1024,
        5000,
      )
      if (!Array.isArray(result.data?.data)) return []
      const calls: { id: string; name: string; args: Record<string, unknown> }[] = []
      for (const row of result.data.data) {
        if (!row || typeof row !== 'object' || row.role !== 'assistant') continue
        let items: unknown = row.tool_calls
        if (typeof items === 'string') {
          try {
            items = JSON.parse(items)
          } catch {
            continue
          }
        }
        if (!Array.isArray(items)) continue
        for (const item of items) {
          if (!item || typeof item !== 'object' || Array.isArray(item)) continue
          const id = item.id ?? item.call_id,
            fn = item.function
          if (
            typeof id !== 'string' ||
            !fn ||
            typeof fn !== 'object' ||
            Array.isArray(fn) ||
            typeof fn.name !== 'string'
          )
            continue
          let args: unknown = fn.arguments
          if (typeof args === 'string') {
            try {
              args = JSON.parse(args)
            } catch {
              continue
            }
          }
          if (!args || typeof args !== 'object' || Array.isArray(args)) continue
          calls.push({ id, name: fn.name, args: args as Record<string, unknown> })
        }
      }
      return calls
    } catch {
      return []
    }
  }
  return {
    approve,
    events,
    toolCalls,
    /**
     * BOXP-1198 決まり 12: 「最後に分かっている位置」の状態全体を Hermes plugin kohako-location へ送る（3 秒で諦める）。
     * 結果は ok / ignored（plugin がより新しい版を持つ）/ http_<code> / invalid。接続失敗・timeout・5xx は投げる。
     */
    async location(body: unknown): Promise<string> {
      const result = await request(
        '/v1/kohako/location',
        { method: 'POST', headers: { ...auth, 'content-type': 'application/json' }, body: JSON.stringify(body) },
        4096,
        3000,
      )
      if (result.code) return `http_${result.code}`
      return result.data?.applied === true ? 'ok' : result.data?.applied === false ? 'ignored' : 'invalid'
    },
    async vaultImage(path: string): Promise<{ mime: string; data: Buffer } | undefined> {
      if (!vaultPathOk(path)) return undefined
      const result = await request(
        `/v1/kohako/vault-image?path=${encodeURIComponent(path)}`,
        { headers: auth },
        7 * 1024 * 1024,
      )
      const mime = result.data?.mime,
        encoded = result.data?.data
      if (
        result.code ||
        typeof mime !== 'string' ||
        !IMAGE_MIMES.includes(mime) ||
        typeof encoded !== 'string' ||
        !/^[A-Za-z0-9+/]*={0,2}$/.test(encoded)
      )
        return undefined
      const data = Buffer.from(encoded, 'base64')
      if (!data.length || data.length > 5 * 1024 * 1024) return undefined
      return { mime, data }
    },
    /**
     * BOXP-1485: 資料（通常ノートのプレビュー）の画像。30 MiB まで、原本のバイト列を溜めずに渡す。
     * 最初の応答だけ 10 秒で諦める。流れ始めた後は signal（本人が閉じた）だけで止める。仕様は note-preview-spec。
     */
    async noteImage(path: string, signal: AbortSignal): Promise<NoteImage> {
      if (!vaultPathOk(path)) return { state: 'not_found' }
      const controller = new AbortController(),
        timer = setTimeout(() => controller.abort(), 10_000)
      let response: Response
      try {
        response = await fetcher(`${url}/v1/kohako/vault-image?path=${encodeURIComponent(path)}&raw=1`, {
          headers: auth,
          redirect: 'error',
          signal: AbortSignal.any([signal, controller.signal]),
        })
      } finally {
        clearTimeout(timer)
      }
      const mime = response.headers.get('content-type') ?? '',
        length = response.headers.get('content-length') ?? '',
        size = /^\d{1,10}$/.test(length) ? Number(length) : 0
      if (response.ok && response.body && IMAGE_MIMES.includes(mime) && size > 0 && size <= NOTE_IMAGE_MAX_BYTES)
        return { state: 'ok', mime, size, body: response.body }
      await response.body?.cancel()
      if (response.status === 413 || (response.ok && size > NOTE_IMAGE_MAX_BYTES)) return { state: 'too_large' }
      if (response.status >= 500) throw Error('upstream')
      return { state: 'not_found' }
    },
    async stop(runId: string): Promise<'ok' | 'not_pending' | 'unknown'> {
      if (!/^[A-Za-z0-9_-]{1,128}$/.test(runId)) return 'not_pending'
      try {
        const result = await request(`/v1/runs/${runId}/stop`, {
          method: 'POST',
          headers: { ...auth, 'Content-Type': 'application/json' },
          body: '{}',
        })
        if (!result.code) return 'ok'
        // 止める相手がもう無い（404・409）と Hermes が明示した時だけ not_pending。ほかの断りでは、動き続けている事がある。
        return result.code === '404' || result.code === '409' ? 'not_pending' : 'unknown'
      } catch {
        return 'unknown'
      }
    },
    watch(runId: string, onApproval?: RunOptions['onApproval']): Promise<Result> {
      if (!/^[A-Za-z0-9_-]{1,128}$/.test(runId)) return Promise.resolve({ status: 'unknown', error: 'hermes_schema' })
      return poll(runId, { onApproval })
    },
    run(
      requestId: string,
      text: HermesInput,
      sessionId: string,
      instructions: string,
      onApproval?: RunOptions['onApproval'],
      attempt?: number,
      onRun?: RunOptions['onRun'],
      stableKey?: string,
      route?: RunOptions['route'],
      until?: number,
      cancelled?: RunOptions['cancelled'],
    ): Promise<Result> {
      // stableKey は session を跨いで同じ返信を一度だけ受理させるための鍵（通知返信の再送用）。
      return execute({
        idempotencyKey:
          stableKey ?? `kohako-web-${sessionId}-${requestId}${attempt && attempt > 0 ? `-retry${attempt}` : ''}`,
        input: text,
        sessionId,
        instructions,
        onApproval,
        onRun,
        ...(route ? { route } : {}),
        ...(until === undefined ? {} : { until }),
        cancelled,
      })
    },
    execute,
    // BOXP-657 段2: 公式 session API の読み取り専用 view（GET だけ。これらの session へは何も書かない）。
    // 進行中だけに絞る filter は無いので全 page を見る（上限を超えたら判定できないので null）。
    async sessions(source: string, pageSize = 200, maxPages = 10): Promise<SessionInfo[] | null> {
      try {
        const rows: Record<string, unknown>[] = []
        for (let page = 0; ; page++) {
          if (page === maxPages) return null
          const result = await request(
            `/api/sessions?source=${encodeURIComponent(source)}&limit=${pageSize}&offset=${page * pageSize}`,
            { headers: auth },
            1048576,
            5000,
          )
          const data = result.data?.data
          if (!Array.isArray(data)) return null
          rows.push(...data)
          if (result.data?.has_more !== true) break
        }
        return rows.flatMap((x) =>
          x && typeof x.id === 'string' && x.source === source
            ? [
                {
                  id: x.id,
                  userId: String(x.user_id ?? ''),
                  endedAt: x.ended_at ?? null,
                  lastActive: typeof x.last_active === 'number' ? x.last_active : 0,
                  messageCount: typeof x.message_count === 'number' ? x.message_count : 0,
                },
              ]
            : [],
        )
      } catch {
        return null
      }
    },
    async messages(sessionId: string, limit: number): Promise<SessionMessage[] | null> {
      try {
        const result = await request(
          `/api/sessions/${encodeURIComponent(sessionId)}/messages?limit=${limit}&order=latest`,
          { headers: auth },
          1048576,
          5000,
        )
        const data = result.data?.data
        if (!Array.isArray(data)) return null
        return data
          .flatMap((x: Record<string, unknown>) =>
            x && typeof x.role === 'string'
              ? [
                  {
                    role: x.role,
                    content: typeof x.content === 'string' ? x.content : '',
                    toolCalls: Array.isArray(x.tool_calls) ? x.tool_calls.length > 0 : !!x.tool_calls,
                    at: typeof x.timestamp === 'number' ? x.timestamp : 0,
                  },
                ]
              : [],
          )
          .sort((a, b) => a.at - b.at)
      } catch {
        return null
      }
    },
  }
}
