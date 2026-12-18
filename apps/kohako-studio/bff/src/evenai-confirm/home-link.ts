// BOXP-1308: Even AI の「声の確認」の門（gate.ts）を、家 BFF 本番の承認経路へつなぐ部品。
// 仕様: Obsidian の Projects/kohako-even-g2/evenai-confirm-spec.md「本番の承認経路へのつなぎ」L1〜L10。
// **まだ配線していない。** 本番の BFF（server.ts・app.ts）はこのファイルを読み込まない。使うのは試験（connect.test.ts）だけ。
// 会話（conversation.ts）と台帳（gate-ledger.ts）のコードは変えず、外から次の 2 つだけを使う（L2）:
//   - Even の会話の承認待ちを読む（where）
//   - 家の画面の POST approvals と同じ approve
import { readFile } from 'node:fs/promises'
import { approvalSummary, type createConversation } from '../conversation.js'
import type { Approval, createHermes } from '../hermes.js'
import { atomic } from '../storage.js'
import { CONFIRM_TEXT, type EvenConfirmGate, type GateHome, type OnApprovalResult, type Storage } from './gate.js'
import type { ApproveResult, HomeApproval } from './mock-home.js'

type Hermes = ReturnType<typeof createHermes>
type Conversation = Pick<ReturnType<typeof createConversation>, 'where' | 'approve'>

/** 写し取りが覚えておく run の数の上限（Even の会話は 1 依頼ずつなので、実際に要るのは 1 つ）。 */
const TAP_RUNS = 20

/**
 * Hermes の client にかぶせる「写し取り」（L2）。Even の会話が受け取る承認待ちの通知を横で控えるだけで、
 * 通知の中身も順番も変えない。会話は伏字済みの要約しか持たないので、理由と実行内容の原文はここから読む。
 */
export function tapApprovals(hermes: Hermes) {
  const raw = new Map<string, Approval>()
  const tap = (onApproval: Parameters<Hermes['watch']>[1]): Parameters<Hermes['watch']>[1] =>
    onApproval &&
    ((runId, approval) => {
      raw.delete(runId)
      if (approval) {
        raw.set(runId, { ...approval, choices: [...approval.choices] })
        for (const old of raw.keys()) {
          if (raw.size <= TAP_RUNS) break
          raw.delete(old)
        }
      }
      onApproval(runId, approval)
    })
  const tapped: Hermes = {
    ...hermes,
    watch: (runId, onApproval) => hermes.watch(runId, tap(onApproval)),
    run: (requestId, text, sessionId, instructions, onApproval, ...rest) =>
      hermes.run(requestId, text, sessionId, instructions, tap(onApproval), ...rest),
  }
  return { hermes: tapped, raw: (runId: string) => raw.get(runId) }
}

/**
 * 門から見た「家」（L2・L3・L5）。conv は Even の会話（kohako-web-evenai）。家・眼鏡アプリの会話は渡さない。
 */
export function createHomeLink({
  conv,
  raw,
}: {
  conv: Conversation
  raw: (runId: string) => Approval | undefined
}): GateHome {
  return {
    evenPending(): HomeApproval | undefined {
      // 本人の許可を待っている承認待ち（家の画面の承認カードと同じ条件）。
      const waiting = conv.where(
        (e) => e.origin === 'evenai' && e.status === 'pending' && !!e.approval?.active && !e.approval.consumed,
      )
      // L3: ちょうど 1 つの時だけ。
      if (waiting.length !== 1) return undefined
      const entry = waiting[0]
      const a = entry.approval
      if (!a) return undefined
      const hidden: HomeApproval = {
        requestId: entry.requestId,
        approvalId: a.approvalId,
        key: undefined,
        origin: 'evenai',
        description: '',
        command: '',
        fullyShown: false,
        choices: ['deny'],
        expiresAt: a.expiresAt,
      }
      const r = raw(a.runId)
      // L3: 写し取った原文が、今の承認待ちと同じ承認 id・generation のものでなければ出さない。承認 id が無ければ同一性が分からない。
      if (!r || r.requestId === undefined || r.requestId !== a.hermesRequestId || r.generation !== a.generation)
        return hidden
      // L3: 家の画面が「一度だけ許可」を出せて、理由と実行内容が家の画面と 1 文字も違わない（伏字・切り詰め・置き換えなし）。
      const shown = approvalSummary(r)
      const same = shown.fullyShown && a.summary === `${r.description}\n実行内容: ${r.command}`
      return {
        ...hidden,
        // L5: 再起動をまたいで変わらない同一性（Hermes の run id・承認 id・generation）。
        key: JSON.stringify([a.runId, r.requestId, r.generation ?? null]),
        description: r.description,
        command: r.command,
        fullyShown: !a.denyOnly && same,
        choices: a.denyOnly ? ['deny'] : ['once', 'deny'],
      }
    },
    async approve(requestId, approvalId, choice): Promise<ApproveResult> {
      // L8: 家の画面と同じ関数。「送った」印・台帳への先書き・会話をまたぐ排他はこの中にある。
      const result = await conv.approve(requestId, approvalId, choice)
      return result === 'ok' ||
        result === 'operation_running' ||
        result === 'approval_expired' ||
        result === 'persist_failed' ||
        result === 'unknown'
        ? result
        : 'not_pending'
    },
  }
}

/** 門の記録ファイル（L7）。置き換えは一時ファイルから rename（storage.ts の atomic）。 */
export function fileStorage(path: string): Storage {
  return {
    async load() {
      try {
        return await readFile(path, 'utf8')
      } catch (e) {
        if ((e as NodeJS.ErrnoException).code === 'ENOENT') return undefined
        throw e
      }
    },
    save: (text) => atomic(path, JSON.parse(text)),
  }
}

/**
 * 配線するときの口 (b) の中身（仕様「配線するときの口」）: adapter が見た承認待ち（依頼と approvalId）が、Even の会話で
 * 今待っているものと同じ時だけ、門に番号を出させる。違えば固定文（家の画面へ）。まだどの route からも呼ばれない。
 */
export async function promptFor(
  gate: Pick<EvenConfirmGate, 'onApproval'>,
  home: GateHome,
  seen: { requestId: string; approvalId: string },
): Promise<OnApprovalResult> {
  const pending = home.evenPending()
  if (!pending || pending.requestId !== seen.requestId || pending.approvalId !== seen.approvalId)
    return { status: 'home', text: CONFIRM_TEXT.home }
  return gate.onApproval(pending, { waiting: true })
}
