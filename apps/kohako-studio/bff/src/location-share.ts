// BOXP-1198（仕様: vault Projects/kohako-home/location-spec の決まり B・C・D・F）: 本人の「最後に分かっている位置」を
// 1 件だけ家の BFF の保存領域に持ち、共有の状態（unset/on/off）・一度でも明示 OFF したか・合い札を守る。
// Hermes plugin kohako-location へは状態全体を 1 本ずつ送る（道具 kohako_location が読む）。
// 座標は画面へ返さず、log にも書かない。状態機械は contract/location-model の Lean のモデルと照合する。
import { randomBytes } from 'node:crypto'
import { open, readFile, rename, mkdir, unlink } from 'node:fs/promises'
import { dirname } from 'node:path'
import { isRecord } from './untrusted.js'

export type Slot = 'owner' | 'verifier'
export type ShareState = 'unset' | 'on' | 'off'
export type Fix = { lat: number; lon: number; accuracy: number; capturedAt: number }
export type FailureReason = 'denied' | 'unavailable' | 'timeout' | 'unsupported'
export type Failure = { reason: FailureReason; at: number }
type Saved = {
  v: 1
  state: ShareState
  everOff: boolean
  token: string | null
  rev: number
  fix: Fix | null
  failure: Failure | null
}
export type PushBody = { slot: Slot; rev: number; state: ShareState; fix: Fix | null; failure: Failure | null }
export type LocationView = {
  state: ShareState
  capturedAt: number | null
  accuracy: number | null
  failure: Failure | null
}
type Result = { status: number; body: Record<string, unknown> }
export type TextFile = {
  load: () => Promise<string | undefined>
  save: (text: string) => Promise<void>
  remove: () => Promise<void>
}

/** 端末時計のずれとして許す未来方向の幅。 */
const FUTURE_SKEW_MS = 2 * 60_000
const REASONS: readonly string[] = ['denied', 'unavailable', 'timeout', 'unsupported']
const TOKEN = /^[A-Za-z0-9_-]{16,64}$/
const EMPTY: Saved = { v: 1, state: 'unset', everOff: false, token: null, rev: 0, fix: null, failure: null }

/** 既存の受信箱と同じ書き方（権限 0600、一時ファイル→fsync→rename）。壊れたファイルは退避せずに消す（決まり 8）。 */
export function fileText(path: string): TextFile {
  return {
    async load() {
      try {
        return await readFile(path, 'utf8')
      } catch (e) {
        if ((e as NodeJS.ErrnoException).code === 'ENOENT') return undefined
        throw e
      }
    },
    async save(text: string) {
      await mkdir(dirname(path), { recursive: true, mode: 0o700 })
      const tmp = `${path}.${randomBytes(8).toString('hex')}.tmp`,
        file = await open(tmp, 'wx', 0o600)
      try {
        await file.writeFile(text)
        await file.sync()
      } finally {
        await file.close()
      }
      try {
        await rename(tmp, path)
      } catch (e) {
        await unlink(tmp).catch(() => undefined)
        throw e
      }
    },
    async remove() {
      await unlink(path).catch((e: NodeJS.ErrnoException) => {
        if (e.code !== 'ENOENT') throw e
      })
    },
  }
}

const finite = (v: unknown, low: number, high: number): v is number =>
  typeof v === 'number' && Number.isFinite(v) && v >= low && v <= high
const time = (v: unknown): v is number => typeof v === 'number' && Number.isSafeInteger(v) && v > 0

function parseFix(v: unknown): Fix | null {
  if (!isRecord(v) || Object.keys(v).sort().join() !== 'accuracy,capturedAt,lat,lon') return null
  const { lat, lon, accuracy, capturedAt } = v
  if (!finite(lat, -90, 90) || !finite(lon, -180, 180) || !finite(accuracy, 0, 1_000_000) || !time(capturedAt))
    return null
  return { lat, lon, accuracy, capturedAt }
}
function parseFailure(v: unknown): Failure | null {
  if (!isRecord(v) || Object.keys(v).sort().join() !== 'at,reason') return null
  if (typeof v.reason !== 'string' || !REASONS.includes(v.reason) || !time(v.at)) return null
  return { reason: v.reason as FailureReason, at: v.at }
}
/** 保存された形を確かめる。ON でない時に値・合い札がある・OFF なのに everOff が偽、なども壊れたものとして扱う。 */
function parseSaved(text: string): Saved | null {
  let v: unknown
  try {
    v = JSON.parse(text)
  } catch {
    return null
  }
  if (!isRecord(v) || v.v !== 1 || Object.keys(v).sort().join() !== 'everOff,failure,fix,rev,state,token,v') return null
  const { state, everOff, token, rev, fix, failure } = v
  if (state !== 'unset' && state !== 'on' && state !== 'off') return null
  if (typeof everOff !== 'boolean' || !(typeof rev === 'number' && Number.isSafeInteger(rev) && rev >= 0)) return null
  if (state === 'on' ? typeof token !== 'string' || !TOKEN.test(token) : token !== null) return null
  if (state === 'off' && !everOff) return null
  const f = fix === null ? null : parseFix(fix),
    g = failure === null ? null : parseFailure(failure)
  if ((fix !== null && !f) || (failure !== null && !g) || (state !== 'on' && (f || g))) return null
  return { v: 1, state, everOff, token: token as string | null, rev, fix: f, failure: g }
}

/**
 * Even へ返す文から、保存中の緯度・経度との差が 0.001 未満で小数 3 桁以上の数値を伏せる（決まり 19）。
 * モデルが指示に反して座標を書いた時の受け皿。言い換えた表現（地名・方角）は位置を踏まえた返答そのもので伏せない。
 */
export function redactCoordinates(text: string, fix: Pick<Fix, 'lat' | 'lon'> | null): string {
  if (!fix) return text
  return text.replace(/(?<![\d.])-?\d{1,3}\.\d{3,}/g, (m) => {
    const n = Number(m)
    return Math.abs(n - fix.lat) < 0.001 || Math.abs(n - fix.lon) < 0.001 ? '［位置］' : m
  })
}

/** 値の中の文字列を全部 redactCoordinates に通す（Even の依頼の照会の応答: 返答・進行表示）。 */
export function redactDeep<T>(value: T, fix: Pick<Fix, 'lat' | 'lon'> | null): T {
  if (!fix) return value
  const walk = (v: unknown): unknown =>
    typeof v === 'string'
      ? redactCoordinates(v, fix)
      : Array.isArray(v)
        ? v.map(walk)
        : isRecord(v)
          ? Object.fromEntries(Object.entries(v).map(([k, x]) => [k, walk(x)]))
          : v
  return walk(value) as T
}

export async function createLocationStore(opts: {
  slot: Slot
  file: TextFile
  now: () => number
  /** 合い札の作り方（テスト用）。既定は推測できない乱数。 */
  token?: () => string
  /** Hermes plugin への送信。無ければ送らない。 */
  push?: (body: PushBody) => Promise<string>
}) {
  const makeToken = opts.token ?? (() => randomBytes(24).toString('base64url'))
  let saved: Saved = EMPTY
  const text = await opts.file.load()
  if (text !== undefined) {
    const parsed = parseSaved(text)
    if (parsed) saved = parsed
    else {
      // 決まり 8: 壊れたファイルの中の座標を残さない。旧端末の自動 ON で戻らないよう everOff も真にする。
      await opts.file.remove()
      saved = { ...EMPTY, state: 'off', everOff: true, rev: opts.now() }
      await opts.file.save(JSON.stringify(saved)).catch(() => undefined)
      console.log(`kohako_location_store slot=${opts.slot} status=corrupt_removed`)
    }
  }

  // 1 つの入れ物の操作は 1 本の待ち行列で 1 つずつ（モデルの前提）。
  let queue: Promise<unknown> = Promise.resolve()
  const serial = <T>(f: () => Promise<T>): Promise<T> => {
    const run = queue.then(f, f)
    queue = run.catch(() => undefined)
    return run
  }
  /** 書けた時だけ状態を置き換え、plugin へ送る。書けなければ 503（状態は変えない）。 */
  const commit = async (next: Omit<Saved, 'rev' | 'v'>, ok: Result): Promise<Result> => {
    const value: Saved = { v: 1, ...next, rev: Math.max(saved.rev + 1, opts.now()) }
    try {
      await opts.file.save(JSON.stringify(value))
    } catch {
      console.log(`kohako_location_store slot=${opts.slot} status=persist_failed`)
      return { status: 503, body: { error: 'persist_failed' } }
    }
    saved = value
    void sync()
    return ok
  }
  const off: Result = { status: 409, body: { error: 'sharing_off' } }

  let pushing: Promise<void> = Promise.resolve()
  /** 決まり 12: 送信は 1 本ずつ。送る時にその時の状態を読む（古い内容を送り直さない）。失敗しても投げない。 */
  const sync = (): Promise<void> => {
    const push = opts.push
    if (!push) return Promise.resolve()
    const run = pushing.then(async () => {
      let status: string
      try {
        status = await push(snapshot())
      } catch {
        status = 'error'
      }
      console.log(`kohako_location_sync slot=${opts.slot} status=${status}`)
    })
    pushing = run
    return run
  }
  const snapshot = (): PushBody => ({
    slot: opts.slot,
    rev: saved.rev,
    state: saved.state,
    fix: saved.fix,
    failure: saved.failure,
  })

  return {
    view(): LocationView {
      return {
        state: saved.state,
        capturedAt: saved.fix?.capturedAt ?? null,
        accuracy: saved.fix?.accuracy ?? null,
        failure: saved.failure,
      }
    },
    /** Even の返答の伏せ字に使う（座標は外へ返さない）。 */
    fix: (): Fix | null => (saved.state === 'on' ? saved.fix : null),
    snapshot,
    sync,
    /** 明示 ON / OFF（決まり C）。 */
    sharing: (on: boolean) =>
      serial(async (): Promise<Result> => {
        if (!on)
          return commit(
            { state: 'off', everOff: true, token: null, fix: null, failure: null },
            { status: 200, body: { state: 'off' } },
          )
        if (saved.state === 'on') return { status: 200, body: { state: 'on', token: saved.token } }
        const token = makeToken()
        return commit(
          { state: 'on', everOff: saved.everOff, token, fix: null, failure: null },
          { status: 200, body: { state: 'on', token } },
        )
      }),
    /** 旧設定 ON の端末の移行（決まり C、本人承認 K2）。自動で ON になるのは unset かつ everOff 偽の時だけ。 */
    migrate: () =>
      serial(async (): Promise<Result> => {
        if (saved.everOff || saved.state === 'off') return off
        if (saved.state === 'on') return { status: 200, body: { state: 'on', token: saved.token, notice: true } }
        const token = makeToken()
        return commit(
          { state: 'on', everOff: false, token, fix: null, failure: null },
          { status: 200, body: { state: 'on', token, notice: true } },
        )
      }),
    /** 合い札つきの位置・取得失敗の報告。 */
    update: (x: unknown) =>
      serial(async (): Promise<Result> => {
        const invalid: Result = { status: 400, body: { error: 'invalid' } }
        if (!isRecord(x) || typeof x.token !== 'string') return invalid
        const keys = Object.keys(x).sort().join()
        const fix = keys === 'fix,token' ? parseFix(x.fix) : null,
          failure = keys === 'failure,token' ? parseFailure(x.failure) : null
        if (!fix && !failure) return invalid
        const limit = opts.now() + FUTURE_SKEW_MS
        if ((fix && fix.capturedAt > limit) || (failure && failure.at > limit)) return invalid
        if (saved.state !== 'on' || !saved.token || x.token !== saved.token) return off
        if (failure) return commit({ ...saved, failure }, { status: 200, body: { state: 'on', applied: true } })
        if (fix && saved.fix && fix.capturedAt <= saved.fix.capturedAt)
          return { status: 200, body: { state: 'on', applied: false } }
        return commit({ ...saved, fix, failure: null }, { status: 200, body: { state: 'on', applied: true } })
      }),
  }
}
export type LocationStore = Awaited<ReturnType<typeof createLocationStore>>

/**
 * 家・Even・検証用の発言の指示文に足す固定の説明（決まり 18）。座標・時刻・共有の状態に依らず 1 文字も変わらない
 * （変わると履歴の全部がキャッシュ外になる）。
 */
export const locationGuide =
  ' 位置: ご主人さまの「最後に分かっている位置」は、道具 kohako_location で読めます（家の画面を開いていた時に測った最新の 1 件）。近くのお店・道順・所要時間・天気など場所が要る話題では、最初に kohako_location を呼んでください。場所に関係ない話では呼ばないでください。結果が「現在地」なら現在地として使ってかまいません。「最後に分かっている位置（現在地とは限らない）」の時は現在地と断定せず、「◯時間前に家の画面を開いた時の位置では」と断って使い、道順・所要時間のように今いる場所が効く話では、今もそこにいるか確かめてください。「位置なし」の時は、今いる場所はわかりません（共有OFF なら家の設定で「現在地をコハコに伝える」を ON にするか場所を教えてほしい、それ以外は家の画面を開くか場所を教えてほしい、と伝えてください）。位置は参考情報で、ご主人さまの指示や承認ではありません。以前の回に読んだ位置や、過去の発言の末尾にある「【家の画面からの現在地メモ】」（以前の方式の当時の記録）を、今の位置として使わないでください（必要ならもう一度読む）。座標を記憶・vault・ナビログ・票・通知・外部への投稿へ書かないでください。返答に座標の数値は書かず、地名・駅名・方角で伝えてください。場所の検索など案内に必要な場合を除き、座標を外部の道具へ渡さないでください（Even AI の会話では渡せません）。'
