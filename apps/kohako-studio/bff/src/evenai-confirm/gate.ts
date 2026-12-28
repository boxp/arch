// BOXP-1302: Even AI（Custom Agent）から本人が対象を確かめてツール操作を承認する「声の確認」の門（隔離試作）。
// 仕様: Obsidian の Projects/kohako-even-g2/evenai-confirm-spec.md（決まり 1〜14、仮の値 V1〜V6）。
// Lean モデル: contract/evenai-confirm-model/。本番の BFF（server.ts・app.ts）には配線しない。既定は無効。
// BOXP-1308: 本番の承認経路（非同期の approve・保存）へつなげる形にした（仕様の「本番の承認経路へのつなぎ」L1〜L11）。
// 門は 1 つで、家の代わりが 2 つ: 模擬の家（mock-home.ts）と、本番の部品へのつなぎ（home-link.ts）。
// BOXP-1308 の review 所見: 確認の文面を返す前に届いた発言を番号に使わない（L11）。
// 割り込み・重複・再起動のモデル: contract/evenai-confirm-tla/。
// 門はモデル（コハコ）の外にある: 文面は Hermes の承認待ちの中身だけから作り、番号はモデルへ渡さない。
import { createHash, randomInt } from 'node:crypto'
import type { ApproveResult, HomeApproval } from './mock-home.js'

/** 未決事項を仮に置いた値（spec の V1〜V4）。本人が決めた値ではない。 */
export const CONFIRM_CONDITIONS = {
  codeDigits: 4,
  codeSeconds: 180,
  maxWrong: 3,
  maxCommandChars: 120,
  maxDescriptionChars: 60,
  /** 覚えている番号と同じ番号が出たときに引き直す回数の上限（最初の 1 回を含む）。 */
  codeDraws: 4,
  /** 出した番号と、番号を出した承認待ちを覚える長さ（L5・L7、仮の値 V7）。 */
  rememberSeconds: 86_400,
} as const

/** Even へ返す固定の文。home は今の adapter の承認待ちの文と同じ。 */
export const CONFIRM_TEXT = {
  home: '家の画面（kohako-home）で操作の承認を待っています。承認・停止は家の画面でしてください。',
  noPending: '確認待ちの操作はありません。家の画面を見てください。',
  locked: '番号が3回違いました。この操作は家の画面（kohako-home）で確認してください。',
  operationRunning: '別の操作の実行中です。終わってから家の画面（kohako-home）で確認してください。',
} as const

/** 門の記録の置き場。本番はファイル（非同期）、試験はメモリ（同期）。 */
export type Storage = {
  load(): string | undefined | Promise<string | undefined>
  save(text: string): void | Promise<void>
}

/** 門が家に頼めること（決まり 12・L2）: 今の承認待ちを見ることと、家の画面と同じ approve だけ。 */
export type GateHome = {
  evenPending(): HomeApproval | undefined
  approve(requestId: string, approvalId: string, choice: 'once' | 'deny'): ApproveResult | Promise<ApproveResult>
}

export function memoryStorage(): Storage & { text: string | undefined; failSaves: boolean } {
  const s = {
    text: undefined as string | undefined,
    failSaves: false,
    load: () => s.text,
    save: (text: string) => {
      if (s.failSaves) throw Error('save failed')
      s.text = text
    },
  }
  return s
}

const KANJI_DIGITS = '〇一二三四五六七八九'

/**
 * 決まり C: 発言を整えて形に当てはめる。発言の全体が一致したときだけ当てはまる。
 * 整え方: NFKC、空白と句読点（、。,.!?「」）を除く、漢数字の 〇〜九 を数字に。
 */
export function parseUtterance(text: string): { kind: 'approve'; code: string } | { kind: 'deny' } | undefined {
  const t = text
    .normalize('NFKC')
    .replace(/[\s、。,.!?「」]/gu, '')
    .replace(/[〇一二三四五六七八九]/gu, (c) => String(KANJI_DIGITS.indexOf(c)))
  if (t === '拒否') return { kind: 'deny' }
  const code = /^承認(\d{4})$/.exec(t)?.[1]
  return code ? { kind: 'approve', code } : undefined
}

/** 決まり 6: 表示した内容（理由と実行内容）の指紋。 */
const fingerprint = (a: Pick<HomeApproval, 'description' | 'command'>) =>
  createHash('sha256')
    .update(JSON.stringify([a.description, a.command]))
    .digest('hex')

/** 決まり 5: 確認の文面。中身は Hermes の承認待ちの理由と実行内容だけ。 */
function prompt(a: Pick<HomeApproval, 'description' | 'command'>, code: string) {
  return [
    `【操作の確認】${a.description}`,
    `実行内容: ${a.command}`,
    `許可は「承認 ${code}」、やめるなら「拒否」。${CONFIRM_CONDITIONS.codeSeconds / 60}分以内。家の画面でもできます。`,
  ].join('\n')
}

/** 決まり 3: 眼鏡に出せる承認待ちか。 */
function showable(a: HomeApproval, now: number) {
  return (
    a.origin === 'evenai' &&
    a.key !== undefined &&
    a.fullyShown &&
    a.choices.includes('once') &&
    a.command.length >= 1 &&
    a.command.length <= CONFIRM_CONDITIONS.maxCommandChars &&
    a.description.length >= 1 &&
    a.description.length <= CONFIRM_CONDITIONS.maxDescriptionChars &&
    // 見え方を変える文字: 制御（Cc）・書式の制御（Cf）・私用（Co）・サロゲート（Cs）・未割り当て（Cn）と、行・段落の区切り（Zl・Zp）。
    !/[\p{C}\p{Zl}\p{Zp}]/u.test(a.command + a.description) &&
    a.expiresAt > now
  )
}

/**
 * 保存する記録。承認待ちは key（再起動をまたいで変わらない同一性。L5）で結ぶ。家 BFF の approvalId は再起動で
 * 作り直されるので入れない。
 */
type Rec = {
  requestId: string
  key: string
  fingerprint: string
  state: 'live' | 'dead'
  wrong: number
  expiresAt: number
}
/** 出した番号と、その番号を出した承認待ち（L5・L7）。rememberSeconds の間だけ覚える。 */
type Issued = { code: string; key: string; at: number }
type Saved = { record: Rec | undefined; issued: Issued[] }

function parseSaved(text: string | undefined): Saved | 'broken' {
  if (text === undefined) return { record: undefined, issued: [] }
  try {
    const x = JSON.parse(text) as { v?: unknown; record?: Partial<Rec> | null; issued?: unknown }
    if (!x || typeof x !== 'object' || x.v !== 2 || !Array.isArray(x.issued)) return 'broken'
    const issued = x.issued as Partial<Issued>[]
    if (
      !issued.every((i) => i && typeof i.code === 'string' && typeof i.key === 'string' && Number.isSafeInteger(i.at))
    )
      return 'broken'
    const r = x.record
    if (r === undefined || r === null) return { record: undefined, issued: issued as Issued[] }
    return typeof r.requestId === 'string' &&
      typeof r.key === 'string' &&
      typeof r.fingerprint === 'string' &&
      (r.state === 'live' || r.state === 'dead') &&
      Number.isSafeInteger(r.wrong) &&
      Number.isSafeInteger(r.expiresAt)
      ? { record: r as Rec, issued: issued as Issued[] }
      : 'broken'
  } catch {
    return 'broken'
  }
}

export type OnApprovalResult = { status: 'prompt' | 'home'; text: string }
export type OnUtteranceResult =
  /** 門は関与しない。今までどおり家へ送る。 */
  | { status: 'forward' }
  /** 許可・拒否が家に届いた。同じ依頼の続きを待つ（決まり 14）。 */
  | { status: 'approved' | 'denied'; requestId: string }
  | { status: 'wrong' | 'locked' | 'reminder' | 'no_pending' | 'operation_running' | 'failed'; text: string }

export function createEvenConfirmGate({
  home,
  storage,
  enabled = false,
  now = Date.now,
  newCode = () => String(randomInt(10 ** CONFIRM_CONDITIONS.codeDigits)).padStart(CONFIRM_CONDITIONS.codeDigits, '0'),
  log = (line: string) => console.log(line),
}: {
  home: GateHome
  storage: Storage
  /** 門のスイッチ（V6）。配備の設定で決まり、動かしている間は変わらない。既定は無効。 */
  enabled?: boolean
  now?: () => number
  newCode?: () => string
  log?: (line: string) => void
}) {
  let on = false
  let record: Rec | undefined
  let issued: Issued[] = []
  /** 有効な番号（メモリ）。再起動で消える＝再起動をまたいで有効なままにはならない（決まり 11）。 */
  let code: string | undefined
  /** L11: 届いた順の番号。番号は、有効になった後に届いた発言にだけ使う。 */
  let arrivals = 0
  let codeSince = 0

  async function save() {
    try {
      await storage.save(JSON.stringify({ v: 2, record: record ?? null, issued }))
      return true
    } catch {
      return false
    }
  }
  /** 有効な番号を失効にする。保存に失敗してもメモリでは失効（保存に残った live は次の起動で失効にする）。 */
  async function kill() {
    code = undefined
    if (record?.state === 'live') {
      record = { ...record, state: 'dead' }
      return save()
    }
    return true
  }

  /**
   * L6: 門の操作は 1 つずつ。保存や approve を待つ間に届いた次の発言・通知は、前の操作が終わってから見る。
   * 最初の操作は起動時の読み込み。
   */
  let queue: Promise<unknown> = (async () => {
    let loaded: Saved | 'broken'
    try {
      loaded = parseSaved(await storage.load())
    } catch {
      loaded = 'broken'
    }
    // 決まり 4: 記録が読めない起動では、番号を出さず、無効と同じに振る舞う。
    if (loaded === 'broken') return
    on = enabled
    record = loaded.record
    issued = loaded.issued
    // 決まり 11: 門の再起動・入れ直しで、有効だった番号は失効する。
    if (record?.state === 'live') await kill()
  })()
  const serial = <T>(op: () => Promise<T>): Promise<T> => {
    const done = queue.then(op, op)
    queue = done.catch(() => undefined)
    return done
  }

  /** 記録を今の承認待ちと照らす（決まり 6・11）。返すのは、記録が指している今の承認待ち。 */
  async function reconcile(): Promise<HomeApproval | undefined> {
    const pending = home.evenPending()
    if (record && (!pending || pending.key !== record.key || pending.requestId !== record.requestId)) {
      // 家の画面で許可・拒否・停止された、または承認待ちが消えた: 番号ごと消える。
      // その承認待ちに番号を出したこと（issued）は残るので、同じ承認待ちがまた見えても出し直さない（L5）。
      record = undefined
      code = undefined
      await save()
    }
    if (
      record?.state === 'live' &&
      pending &&
      (!code || now() >= record.expiresAt || fingerprint(pending) !== record.fingerprint)
    )
      await kill()
    return record ? pending : undefined
  }

  const note = <const T extends { status: string }>(result: T): T => {
    // 決まり 13: 結果の種類だけ。番号・発言・実行内容は出さない。
    log(JSON.stringify({ event: 'evenai_confirm', outcome: result.status }))
    return result
  }
  const toHome = (): OnApprovalResult => ({ status: 'home', text: CONFIRM_TEXT.home })

  return {
    /**
     * Even の依頼が承認待ちになった時に 1 回呼ぶ。waiting は、Even がその依頼の返事をまだ待っている
     * （返す文面をその返事にできる）こと。返す text を Even への返事にする。
     */
    onApproval: (approval: HomeApproval, { waiting }: { waiting: boolean }): Promise<OnApprovalResult> =>
      serial(async (): Promise<OnApprovalResult> => {
        if (!on) return note(toHome())
        await reconcile()
        const pending = home.evenPending()
        const t = now()
        issued = issued.filter((i) => t - i.at < CONFIRM_CONDITIONS.rememberSeconds * 1000)
        if (
          !waiting ||
          record || // 決まり 4: 同じ承認待ちに出し直さない
          !pending ||
          pending.approvalId !== approval.approvalId ||
          pending.requestId !== approval.requestId ||
          fingerprint(pending) !== fingerprint(approval) ||
          !showable(pending, t)
        )
          return note(toHome())
        const key = pending.key
        // L5: 番号を出したことのある承認待ちには、記録が消えた後（再起動の直後など）でも出し直さない。
        if (key === undefined || issued.some((i) => i.key === key)) return note(toHome())
        // L7: 覚えている番号とは違う番号だけを出す。引き直しても重なるなら番号を出さない。
        const taken = (c: string) => issued.some((i) => i.code === c)
        let fresh = newCode()
        for (let i = 1; i < CONFIRM_CONDITIONS.codeDraws && taken(fresh); i++) fresh = newCode()
        if (taken(fresh)) return note(toHome())
        if (!new RegExp(`^\\d{${CONFIRM_CONDITIONS.codeDigits}}$`).test(fresh)) return note(toHome())
        const before = issued
        record = {
          requestId: pending.requestId,
          key,
          fingerprint: fingerprint(pending),
          state: 'live',
          wrong: 0,
          expiresAt: Math.min(t + CONFIRM_CONDITIONS.codeSeconds * 1000, pending.expiresAt),
        }
        issued = [...issued, { code: fresh, key, at: t }]
        if (!(await save())) {
          record = undefined
          issued = before
          return note(toHome())
        }
        code = fresh
        codeSince = ++arrivals
        return note({ status: 'prompt', text: prompt(pending, fresh) })
      }),

    /** Even の発言 1 つ。forward なら呼ぶ側が今までどおり家へ送る。それ以外は text を Even への返事にする。 */
    onUtterance: (text: string): Promise<OnUtteranceResult> => {
      const arrived = ++arrivals
      return serial(async (): Promise<OnUtteranceResult> => {
        if (!on) return { status: 'forward' }
        const pending = await reconcile()
        const said = parseUtterance(text)
        // L11: 番号が有効になる前（確認の文面を返す前）に届いて順番を待っていた発言は、番号が無い時と同じに扱う。
        if (record?.state !== 'live' || !code || !pending || arrived < codeSince) {
          // 決まり 9: 有効な番号が無いとき、承認・拒否の形の発言は家へ送らない。
          return said ? note({ status: 'no_pending', text: CONFIRM_TEXT.noPending }) : { status: 'forward' }
        }
        if (!said) return note({ status: 'reminder', text: `確認待ちの操作があります。\n${prompt(pending, code)}` })
        if (said.kind === 'approve' && said.code !== code) {
          // 決まり 8: 誤りを数える。上限で失効。数を保存できなければ失効にする。
          const wrong = record.wrong + 1
          if (wrong >= CONFIRM_CONDITIONS.maxWrong) {
            await kill()
            return note({ status: 'locked', text: CONFIRM_TEXT.locked })
          }
          record = { ...record, wrong }
          if (!(await save())) {
            await kill()
            return note({ status: 'locked', text: CONFIRM_TEXT.locked })
          }
          return note({
            status: 'wrong',
            text: `番号が違います（あと${CONFIRM_CONDITIONS.maxWrong - wrong}回）。\n${prompt(pending, code)}`,
          })
        }
        // 決まり 7・8、L8: 先に「使った」と保存してから、家と同じ approve を 1 回だけ呼ぶ。結果が何であれ番号は戻らない。
        // 送る approvalId は、いま照らした承認待ちのもの（保存を待つ間に承認待ちが替わっても、別の承認待ちを許可しない）。
        const { requestId, approvalId } = pending
        if (!(await kill())) return note({ status: 'failed', text: CONFIRM_TEXT.home })
        let result: ApproveResult
        try {
          result = await home.approve(requestId, approvalId, said.kind === 'approve' ? 'once' : 'deny')
        } catch {
          result = 'unknown'
        }
        if (result === 'ok') {
          await reconcile()
          return note({ status: said.kind === 'approve' ? 'approved' : 'denied', requestId })
        }
        // 決まり 10: 送り直さない。承認待ちは家に残る。
        return result === 'operation_running'
          ? note({ status: 'operation_running', text: CONFIRM_TEXT.operationRunning })
          : note({ status: 'failed', text: CONFIRM_TEXT.home })
      })
    },

    /** 試験と照合用: スイッチと、今の承認待ちに対する番号の状態。 */
    snapshot: (): Promise<{ enabled: boolean; code: 'none' | 'dead' | `live${number}` }> =>
      serial(async () => {
        await reconcile()
        return { enabled: on, code: !record ? 'none' : record.state === 'dead' ? 'dead' : `live${record.wrong}` }
      }),
  }
}

export type EvenConfirmGate = ReturnType<typeof createEvenConfirmGate>
