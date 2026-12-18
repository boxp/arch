// BOXP-1302: Even AI からの「声の確認」の隔離試作で使う模擬の家（家 BFF の会話と Hermes の代わり）。
// プロセスの中の関数だけで、通信しない。依頼・実行内容はすべて架空。本番の BFF（server.ts・app.ts）には配線しない。
// 仕様: Obsidian の Projects/kohako-even-g2/evenai-confirm-spec.md。

/** 家の承認待ち 1 つ（家の画面の承認カードと同じ中身）。 */
export type HomeApproval = {
  requestId: string
  approvalId: string
  /**
   * 承認待ちの同一性（BOXP-1308 L5）。家 BFF が再起動しても変わらない（本番では Hermes の run id・承認 id・generation）。
   * 分からなければ undefined（番号を出さない）。approvalId は再起動で作り直されるので、結び付けには使わない。
   */
  key: string | undefined
  /** 依頼の出どころ。門が扱うのは evenai だけ。 */
  origin: 'evenai' | 'home' | 'g2'
  /** Hermes が承認を求めた理由。 */
  description: string
  /** 実行内容の全文。 */
  command: string
  /** 家の画面と同じ判定で、実行内容の全文をそのまま表示できる。 */
  fullyShown: boolean
  choices: ('once' | 'deny')[]
  expiresAt: number
}

/** 家の `approve` の結果（app.ts の approvals と同じ種類）。 */
export type ApproveResult =
  'ok' | 'operation_running' | 'approval_expired' | 'not_pending' | 'unknown' | 'persist_failed'

/** 門が家に頼めること。停止・取り消しの口はない（決まり 12）。 */
export type Home = {
  /** Even の会話で今待っている承認（無ければ undefined）。 */
  evenPending(): HomeApproval | undefined
  /** 家の画面と同じ道の「一度だけ許可」「拒否」。 */
  approve(requestId: string, approvalId: string, choice: 'once' | 'deny'): ApproveResult
  /** Even の通常の発言を家へ送る。Even の依頼が残っていれば busy。 */
  send(text: string): 'accepted' | 'busy'
}

export function createMockHome({ now }: { now: () => number }) {
  const state = {
    pending: undefined as HomeApproval | undefined,
    otherRunning: false,
    failNext: undefined as ApproveResult | undefined,
    seq: 0,
  }
  const log = {
    /** Hermes へ届いた「一度だけ許可」・拒否の数。 */
    onces: 0,
    denies: 0,
    /** 通常の発言として家が受け付けた数と本文。 */
    forwards: 0,
    sent: [] as string[],
    /** 許可されて実行された内容。 */
    executed: [] as string[],
    /** 門・家の画面から `approve` が呼ばれた数。 */
    approveCalls: 0,
  }

  function approve(requestId: string, approvalId: string, choice: 'once' | 'deny'): ApproveResult {
    log.approveCalls++
    const forced = state.failNext
    state.failNext = undefined
    if (forced) return forced
    const pending = state.pending
    if (!pending || pending.requestId !== requestId || pending.approvalId !== approvalId) return 'not_pending'
    if (choice === 'deny') {
      state.pending = undefined
      log.denies++
      return 'ok'
    }
    if (!pending.choices.includes('once')) return 'not_pending'
    // 既存の台帳の排他（BOXP-1074 決まり 5）: 別の会話で許可した操作が実行中なら断る。承認待ちは残る。
    if (state.otherRunning) return 'operation_running'
    state.pending = undefined
    log.onces++
    log.executed.push(pending.command)
    return 'ok'
  }

  const home: Home = {
    evenPending: () => (state.pending ? { ...state.pending, choices: [...state.pending.choices] } : undefined),
    approve,
    send(text) {
      if (state.pending) return 'busy'
      log.forwards++
      log.sent.push(text)
      return 'accepted'
    },
  }

  return {
    home,
    log,
    control: {
      /** Even の依頼が承認を求める。すでに承認待ちがあれば起きない（undefined）。 */
      raise(over: Partial<Omit<HomeApproval, 'origin' | 'approvalId' | 'key'>> = {}): HomeApproval | undefined {
        if (state.pending) return undefined
        const n = ++state.seq
        state.pending = {
          requestId: `evenai-${String(n).padStart(32, '0')}`,
          approvalId: n.toString(16).padStart(16, '0'),
          key: `mock-${n}`,
          origin: 'evenai',
          description: 'Task Board の変更',
          command: 'bb task-board.bb move BOXP-1 Ready',
          fullyShown: true,
          choices: ['once', 'deny'],
          expiresAt: now() + 600_000,
          ...over,
        }
        return home.evenPending()
      },
      /** 同じ承認の番号のまま、中身だけが変わる（起きてはならない場合の確認用）。 */
      rewrite(over: Partial<Pick<HomeApproval, 'description' | 'command'>>) {
        if (state.pending) state.pending = { ...state.pending, ...over }
      },
      /** 承認待ちが消える（run の終了・家の画面からの停止・Hermes の期限）。 */
      gone() {
        state.pending = undefined
      },
      /** 家の画面（本人）の操作。 */
      ownerApprove(choice: 'once' | 'deny'): ApproveResult {
        const pending = state.pending
        return pending ? approve(pending.requestId, pending.approvalId, choice) : 'not_pending'
      },
      otherRunning(on: boolean) {
        state.otherRunning = on
      },
      isOtherRunning: () => state.otherRunning,
      /** 次の `approve` 1 回だけ、Hermes へ届けずにこの結果を返す。 */
      failNext(result: ApproveResult) {
        state.failNext = result
      },
    },
  }
}
