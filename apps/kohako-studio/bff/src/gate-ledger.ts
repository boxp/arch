// BOXP-1074 決まり 7（vault Projects/kohako-even-g2/custom-agent-spec.md「家の通常会話と分ける」）:
// 会話をまたぐ「一度だけ許可」の排他（409 operation_running）と Even の受付（429 busy）が見る、ただ 1 つの台帳。
// 会話の記録（件数整理・24 時間掃除・最善努力の保存）とは別のファイルに置き、門はこの台帳だけを見る。
// モデル: contract/evenai-split-model/EvenaiSplitModel.lean の Ledger 名前空間。
import { readFile, rename } from 'node:fs/promises'
import { join } from 'node:path'
import { atomic } from './storage.js'
import { must } from './must.js'
import { CREATE_RUN_TIMEOUT_MS, type createHermes } from './hermes.js'

/** once: 一度だけ許可した操作が終わっていないかもしれない run。even: Even の受付を塞ぐ依頼。 */
export type GateKind = 'once' | 'even'
export type GateRow = { kind: GateKind; requestId: string; runId?: string; at: number; until: number }
/** run id のある行の期限（行を作ってから）。 */
export const RUN_HOLD_MS = 24 * 3600_000
/**
 * run id の分からない Even の行の期限（送ってから）。作成の待ち（CREATE_RUN_TIMEOUT_MS）＋照会の上限（300 回×2 秒）
 * ＝家 BFF が自分で見切りを付けるまでの時間と同じ。
 */
export const ORPHAN_HOLD_MS = CREATE_RUN_TIMEOUT_MS + 300 * 2000
/** 台帳が壊れている・読めない時の全部保留の長さ（起動から）。 */
export const BLANKET_MS = 24 * 3600_000
export const LEDGER_FILE = 'gate-ledger.json'

const isRow = (x: unknown): x is GateRow => {
  if (!x || typeof x !== 'object') return false
  const r = x as Record<string, unknown>
  return (
    (r.kind === 'once' || r.kind === 'even') &&
    typeof r.requestId === 'string' &&
    (r.runId === undefined || typeof r.runId === 'string') &&
    typeof r.at === 'number' &&
    typeof r.until === 'number'
  )
}

export type GateLedger = ReturnType<typeof createGateLedger>

export function createGateLedger({
  store,
  now,
  hermes,
  probeMs = 60_000,
}: {
  /** 保存先ディレクトリ。無ければメモリだけ（テスト・保存しない構成）。 */
  store?: string
  now: () => number
  hermes?: Pick<ReturnType<typeof createHermes>, 'watch'>
  /** 会話が追っていない run の終了を確かめに行く間隔。0 で無効。 */
  probeMs?: number
}) {
  const path = store ? join(store, LEDGER_FILE) : undefined
  let rows: GateRow[] = []
  let blanketUntil = 0
  let queue: Promise<unknown> = Promise.resolve()
  /** 会話が今追っている依頼か（追っている run は会話が終了を確かめる。裏の照会はしない）。 */
  let tracked: (requestId: string) => boolean = () => false
  const probing = new Set<string>()
  /** いまの台帳をファイルに置き換える。置き換えが終わったら true（呼ぶ側が送る前に待つ）。 */
  const write = (): Promise<boolean> => {
    if (!path) return Promise.resolve(true)
    const done = queue
      .then(() => atomic(path, { v: 1, rows, ...(blanketUntil ? { blanketUntil } : {}) }))
      .then(
        () => true,
        (e) => {
          console.error('gate ledger save failed', e instanceof Error ? e.message : 'unknown')
          return false
        },
      )
    queue = done
    return done
  }
  const drop = (pred: (r: GateRow) => boolean) => {
    const before = rows.length
    rows = rows.filter((r) => !pred(r))
    if (rows.length !== before) void write()
  }
  const expire = () => {
    const t = now()
    let changed = false
    if (blanketUntil && blanketUntil <= t) {
      blanketUntil = 0
      changed = true
    }
    const kept = rows.filter((r) => r.until > t)
    if (kept.length !== rows.length) {
      rows = kept
      changed = true
    }
    if (changed) void write()
  }
  /** 会話が追っていない run id のある行を Hermes に照会し、終了を確かめたら消す（承認には触れない）。 */
  const probe = () => {
    expire()
    for (const row of rows) {
      const runId = row.runId
      if (!runId || probing.has(runId) || tracked(row.requestId)) continue
      if (!hermes) continue
      probing.add(runId)
      void hermes
        .watch(runId, (_id, a) => {
          // 次の承認を求めた＝先に許可した操作は終わっている（Even の受付保留は run が続くので残す）。
          if (a) drop((r) => r.kind === 'once' && r.runId === runId)
        })
        .catch(() => ({ status: 'unknown' as const, error: 'hermes_unreachable' }))
        .then((r) => {
          if (r.status === 'done' || (r.status === 'failed' && r.error !== 'internal_error'))
            drop((x) => x.runId === runId)
        })
        .finally(() => probing.delete(runId))
    }
  }
  if (probeMs > 0) setInterval(probe, probeMs).unref?.()
  const ledger = {
    /**
     * 台帳を戻す。ファイルが無ければ（台帳を持たない旧版からの初回）migrate の行に 1 回だけ変換する。
     * 壊れている・読めなければ、同じ変換に加えて起動から BLANKET_MS は全部保留にする（空として始めない）。
     */
    async open(migrate: () => Promise<GateRow[]> | GateRow[] = () => []) {
      if (!path) return { state: 'memory' as const }
      let state: 'ok' | 'missing' | 'broken' = 'ok'
      try {
        const data = JSON.parse(await readFile(path, 'utf8')) as { rows?: unknown; blanketUntil?: unknown }
        if (!data || !Array.isArray(data.rows) || !data.rows.every(isRow)) throw new SyntaxError('invalid ledger')
        rows = data.rows
        blanketUntil = typeof data.blanketUntil === 'number' ? data.blanketUntil : 0
      } catch (e) {
        state = (e as NodeJS.ErrnoException).code === 'ENOENT' ? 'missing' : 'broken'
        if (state === 'broken') await rename(path, `${path}.corrupt-${now()}`).catch(() => undefined)
        rows = []
        for (const r of await migrate())
          if (!rows.some((x) => x.kind === r.kind && x.requestId === r.requestId)) rows.push(r)
        if (state === 'broken') blanketUntil = now() + BLANKET_MS
      }
      expire()
      await write()
      return { state }
    },
    /** 会話が追っている依頼かを教える（裏の照会の対象から外す）。 */
    track(fn: (requestId: string) => boolean) {
      tracked = fn
    },
    /** 門: この依頼以外に kind の行があるか、全部保留中なら true。 */
    held(kind: GateKind, except?: string) {
      expire()
      return blanketUntil > now() || rows.some((r) => r.kind === kind && r.requestId !== except)
    },
    /**
     * 行を置き、台帳ファイルの置き換えを待つ（先に書く）。メモリには同期で置くので、待つ間に来た別の要求は held で断られる。
     * 書けなければ置いた行を外して false（呼ぶ側は Hermes へ送らない）。同じ行が既にあれば run id・期限だけ足す。
     */
    async add(row: GateRow) {
      const existing = rows.find((r) => r.kind === row.kind && r.requestId === row.requestId)
      if (existing) {
        if (row.runId) existing.runId = row.runId
        existing.until = Math.max(existing.until, row.until)
        return write()
      }
      rows.push(row)
      const ok = await write()
      if (!ok) rows = rows.filter((r) => r !== row)
      return ok
    },
    /** run id が分かった（期限を run id のある行の長さに延ばす）。 */
    setRun(kind: GateKind, requestId: string, runId: string) {
      const row = rows.find((r) => r.kind === kind && r.requestId === requestId)
      if (!row || row.runId === runId) return
      row.runId = runId
      row.until = Math.max(row.until, row.at + RUN_HOLD_MS)
      void write()
    },
    /** once の行だけ消す（同じ run が次の承認を求めた・Hermes が not_pending と答えた）。 */
    release(kind: GateKind, requestId: string) {
      drop((r) => r.kind === kind && r.requestId === requestId)
    },
    /** Hermes の実結果で run の終了を確かめた（その依頼の行を全部消す）。 */
    ended(requestId: string) {
      drop((r) => r.requestId === requestId)
    },
    probe,
    rows: () => rows.map((r) => ({ ...r })),
    flush: () => queue.then(() => undefined),
  }
  return ledger
}

/**
 * 台帳を持たない旧版の保存から、門が見るべき行を作る（件数上限なし）。旧版は「一度だけ許可したか」を残さないので、
 * run id があり終わったと確かめられていない依頼は許可済みとみなす。
 */
export function migrateRows(
  t: number,
  entries: {
    requestId?: unknown
    runId?: unknown
    status?: unknown
    error?: unknown
    origin?: unknown
    createdAt?: unknown
  }[],
  replies: { requestId: string; runId: string; claimedAt: string }[],
): GateRow[] {
  const out: GateRow[] = []
  for (const e of entries) {
    if (typeof e?.requestId !== 'string' || typeof e.createdAt !== 'number') continue
    const runId = typeof e.runId === 'string' ? e.runId : undefined
    const open = e.status === 'pending' || e.status === 'unknown' || e.error === 'internal_error'
    if (runId && open) {
      const row = { requestId: e.requestId, runId, at: e.createdAt, until: e.createdAt + RUN_HOLD_MS }
      out.push({ kind: 'once', ...row })
      if (e.origin === 'evenai') out.push({ kind: 'even', ...row })
    } else if (!runId && e.origin === 'evenai' && (e.status === 'pending' || e.status === 'unknown'))
      out.push({ kind: 'even', requestId: e.requestId, at: e.createdAt, until: e.createdAt + ORPHAN_HOLD_MS })
  }
  for (const r of replies) {
    const at = Date.parse(r.claimedAt)
    if (Number.isFinite(at))
      out.push({ kind: 'once', requestId: r.requestId, runId: r.runId, at, until: at + RUN_HOLD_MS })
  }
  return out.filter((r) => r.until > t)
}

/** 台帳の変換元になる会話の保存ファイル（家・Even）。検証用の会話は一度だけ許可できないので入れない。 */
export const MIGRATE_FILES = ['conversations-kohako-web.json', 'conversations-kohako-web-evenai.json']

/**
 * 起動時に台帳を戻す。会話を戻す（件数で切る・掃除する）前に呼ぶ: 台帳が無い・壊れている時は会話の保存ファイルの全件と
 * 通知の記録から変換する。
 */
export async function openLedger(
  ledger: GateLedger,
  opts: {
    store?: string
    now: () => number
    replies?: () => { requestId: string; runId: string; claimedAt: string }[]
  },
) {
  return ledger.open(async () => {
    const entries: Parameters<typeof migrateRows>[1] = []
    for (const file of opts.store ? MIGRATE_FILES : []) {
      try {
        const data = JSON.parse(await readFile(join(must(opts.store), file), 'utf8')) as { entries?: unknown }
        if (Array.isArray(data?.entries)) entries.push(...(data.entries as Parameters<typeof migrateRows>[1]))
      } catch {
        /* 無い・読めない会話ファイルからは変換しない（壊れた台帳なら全部保留が残る） */
      }
    }
    return migrateRows(opts.now(), entries, opts.replies?.() ?? [])
  })
}
