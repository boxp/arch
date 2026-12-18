// BOXP-1302: Even AI（Custom Agent）から本人が対象を確かめてツール操作を承認する「声の確認」の門（隔離試作）。
// 仕様: Obsidian の Projects/kohako-even-g2/evenai-confirm-spec.md（決まり 1〜14、仮の値 V1〜V6）。
// Lean モデル: contract/evenai-confirm-model/。本番の BFF（server.ts・app.ts）には配線しない。既定は無効。
// 門はモデル（コハコ）の外にある: 文面は Hermes の承認待ちの中身だけから作り、番号はモデルへ渡さない。
import { createHash, randomInt } from 'node:crypto'
import type { Home, HomeApproval } from './mock-home.js'

/** 未決事項を仮に置いた値（spec の V1〜V4）。本人が決めた値ではない。 */
export const CONFIRM_CONDITIONS = {
  codeDigits: 4,
  codeSeconds: 180,
  maxWrong: 3,
  maxCommandChars: 120,
  maxDescriptionChars: 60,
  /** 直前と同じ番号が出たときに引き直す回数の上限（最初の 1 回を含む）。 */
  codeDraws: 4,
} as const

/** Even へ返す固定の文。home は今の adapter の承認待ちの文と同じ。 */
export const CONFIRM_TEXT = {
  home: '家の画面（kohako-home）で操作の承認を待っています。承認・停止は家の画面でしてください。',
  noPending: '確認待ちの操作はありません。家の画面を見てください。',
  locked: '番号が3回違いました。この操作は家の画面（kohako-home）で確認してください。',
  operationRunning: '別の操作の実行中です。終わってから家の画面（kohako-home）で確認してください。',
} as const

export type Storage = { load(): string | undefined; save(text: string): void }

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

/** 保存する記録。番号そのものは入れない（決まり 6）。 */
type Rec = {
  requestId: string
  approvalId: string
  fingerprint: string
  state: 'live' | 'dead'
  wrong: number
  expiresAt: number
}

function parseRecord(text: string | undefined): Rec | undefined | 'broken' {
  if (text === undefined) return undefined
  try {
    const x = JSON.parse(text) as { v?: unknown; record?: Partial<Rec> | null }
    if (!x || typeof x !== 'object' || x.v !== 1) return 'broken'
    const r = x.record
    if (r === undefined || r === null) return undefined
    return typeof r.requestId === 'string' &&
      typeof r.approvalId === 'string' &&
      typeof r.fingerprint === 'string' &&
      (r.state === 'live' || r.state === 'dead') &&
      Number.isSafeInteger(r.wrong) &&
      Number.isSafeInteger(r.expiresAt)
      ? (r as Rec)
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
  home: Home
  storage: Storage
  /** 門のスイッチ（V6）。配備の設定で決まり、動かしている間は変わらない。既定は無効。 */
  enabled?: boolean
  now?: () => number
  newCode?: () => string
  log?: (line: string) => void
}) {
  let loaded: Rec | undefined | 'broken'
  try {
    loaded = parseRecord(storage.load())
  } catch {
    loaded = 'broken'
  }
  // 決まり 4: 記録が読めない起動では、番号を出さず、無効と同じに振る舞う。
  const on = enabled && loaded !== 'broken'
  let record: Rec | undefined = loaded === 'broken' ? undefined : loaded
  /** 番号はメモリの中だけ（決まり 6）。再起動で消える。 */
  let code: string | undefined
  /** 直前に出した番号（メモリの中だけ）。次の承認待ちに同じ番号を出さないために覚える。再起動で消える。 */
  let lastCode: string | undefined

  function save() {
    try {
      storage.save(JSON.stringify({ v: 1, record: record ?? null }))
      return true
    } catch {
      return false
    }
  }
  /** 有効な番号を失効にする。保存に失敗してもメモリでは失効（保存に残った live は次の起動で失効にする）。 */
  function kill() {
    code = undefined
    if (record?.state === 'live') {
      record = { ...record, state: 'dead' }
      return save()
    }
    return true
  }
  // 決まり 11: 門の再起動・入れ直しで、有効だった番号は失効する。
  if (record?.state === 'live') kill()

  /** 記録を今の承認待ちと照らす（決まり 6・11）。返すのは、記録が指している今の承認待ち。 */
  function reconcile(): HomeApproval | undefined {
    const pending = home.evenPending()
    if (record && (!pending || pending.approvalId !== record.approvalId || pending.requestId !== record.requestId)) {
      // 家の画面で許可・拒否・停止された、または承認待ちが消えた: 番号ごと消える。
      record = undefined
      code = undefined
      save()
    }
    if (
      record?.state === 'live' &&
      pending &&
      (!code || now() >= record.expiresAt || fingerprint(pending) !== record.fingerprint)
    )
      kill()
    return record ? pending : undefined
  }

  const note = <T extends { status: string }>(result: T): T => {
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
    onApproval(approval: HomeApproval, { waiting }: { waiting: boolean }): OnApprovalResult {
      if (!on) return note(toHome())
      reconcile()
      const pending = home.evenPending()
      if (
        !waiting ||
        record || // 決まり 4: 同じ承認待ちに出し直さない
        !pending ||
        pending.approvalId !== approval.approvalId ||
        pending.requestId !== approval.requestId ||
        fingerprint(pending) !== fingerprint(approval) ||
        !showable(pending, now())
      )
        return note(toHome())
      // 決まり 6: 前の番号は次の承認待ちに使えない。乱数が直前と同じなら引き直し、それでも同じなら番号を出さない。
      let fresh = newCode()
      for (let i = 1; i < CONFIRM_CONDITIONS.codeDraws && fresh === lastCode; i++) fresh = newCode()
      if (fresh === lastCode) return note(toHome())
      if (!new RegExp(`^\\d{${CONFIRM_CONDITIONS.codeDigits}}$`).test(fresh)) return note(toHome())
      record = {
        requestId: pending.requestId,
        approvalId: pending.approvalId,
        fingerprint: fingerprint(pending),
        state: 'live',
        wrong: 0,
        expiresAt: Math.min(now() + CONFIRM_CONDITIONS.codeSeconds * 1000, pending.expiresAt),
      }
      if (!save()) {
        record = undefined
        return note(toHome())
      }
      code = fresh
      lastCode = fresh
      return note({ status: 'prompt', text: prompt(pending, fresh) })
    },

    /** Even の発言 1 つ。forward なら呼ぶ側が今までどおり家へ送る。それ以外は text を Even への返事にする。 */
    onUtterance(text: string): OnUtteranceResult {
      if (!on) return { status: 'forward' }
      const pending = reconcile()
      const said = parseUtterance(text)
      if (record?.state !== 'live' || !code || !pending) {
        // 決まり 9: 有効な番号が無いとき、承認・拒否の形の発言は家へ送らない。
        return said ? note({ status: 'no_pending', text: CONFIRM_TEXT.noPending }) : { status: 'forward' }
      }
      if (!said) return note({ status: 'reminder', text: `確認待ちの操作があります。\n${prompt(pending, code)}` })
      if (said.kind === 'approve' && said.code !== code) {
        // 決まり 8: 誤りを数える。上限で失効。数を保存できなければ失効にする。
        const wrong = record.wrong + 1
        if (wrong >= CONFIRM_CONDITIONS.maxWrong) {
          kill()
          return note({ status: 'locked', text: CONFIRM_TEXT.locked })
        }
        record = { ...record, wrong }
        if (!save()) {
          kill()
          return note({ status: 'locked', text: CONFIRM_TEXT.locked })
        }
        return note({
          status: 'wrong',
          text: `番号が違います（あと${CONFIRM_CONDITIONS.maxWrong - wrong}回）。\n${prompt(pending, code)}`,
        })
      }
      // 決まり 7・8: 先に「使った」と保存してから、家と同じ approve を 1 回だけ呼ぶ。結果が何であれ番号は戻らない。
      const { requestId, approvalId } = record
      if (!kill()) return note({ status: 'failed', text: CONFIRM_TEXT.home })
      const result = home.approve(requestId, approvalId, said.kind === 'approve' ? 'once' : 'deny')
      if (result === 'ok') {
        reconcile()
        return note({ status: said.kind === 'approve' ? 'approved' : 'denied', requestId })
      }
      // 決まり 10: 送り直さない。承認待ちは家に残る。
      return result === 'operation_running'
        ? note({ status: 'operation_running', text: CONFIRM_TEXT.operationRunning })
        : note({ status: 'failed', text: CONFIRM_TEXT.home })
    },

    /** 試験と照合用: スイッチと、今の承認待ちに対する番号の状態。 */
    snapshot(): { enabled: boolean; code: 'none' | 'dead' | `live${number}` } {
      reconcile()
      return { enabled: on, code: !record ? 'none' : record.state === 'dead' ? 'dead' : `live${record.wrong}` }
    },
  }
}

export type EvenConfirmGate = ReturnType<typeof createEvenConfirmGate>
