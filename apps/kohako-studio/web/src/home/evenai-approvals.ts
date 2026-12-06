// BOXP-1074: 家の画面の「Even AI の確認待ち」欄。Even AI（Custom Agent）の依頼は家の通常の会話欄・履歴に出さず、
// 承認が要る操作だけをこの欄で本人に見せる（許可・拒否・停止）。仕様: vault Projects/kohako-even-g2/custom-agent-spec.md
// 「家の通常会話と分ける（BOXP-1074）」。この欄は家の会話の送信・返事・承認カードとは独立に動く。
export type EvenaiApproval =
  | { requestId: string; approvalId: string; summary: string; expiresAt: number }
  /** 一度だけ許可した操作の実行中（停止だけができる。決まり 4・例 27）。 */
  | { requestId: string; summary: string; running: true }
type Call = (path: string, init?: RequestInit) => Promise<{ status: number; data: Record<string, unknown> | null }>
const object = (x: unknown): x is Record<string, unknown> => !!x && typeof x === 'object' && !Array.isArray(x)

/** GET evenai/approvals の応答を検証する。Even 発で承認待ち・全文を出せるものと、許可した操作の実行中だけを返す。形が違えば null。 */
export function validateEvenaiApprovals(data: unknown): EvenaiApproval[] | null {
  if (!object(data) || !Array.isArray(data.items) || data.items.length > 20) return null
  const out: EvenaiApproval[] = []
  for (const v of data.items) {
    if (
      object(v) &&
      v.origin === 'evenai' &&
      v.status === 'running' &&
      object(v.approved) &&
      typeof v.requestId === 'string' &&
      /^[A-Za-z0-9-]{8,64}$/.test(v.requestId) &&
      typeof v.approved.summary === 'string' &&
      v.approved.summary.length <= 8000
    ) {
      out.push({ requestId: v.requestId, summary: v.approved.summary, running: true })
      continue
    }
    if (!object(v) || v.origin !== 'evenai' || v.status !== 'approval' || !object(v.approval)) continue
    const a = v.approval
    if (
      typeof v.requestId !== 'string' ||
      !/^[A-Za-z0-9-]{8,64}$/.test(v.requestId) ||
      typeof a.approvalId !== 'string' ||
      !/^[a-f0-9]{16}$/.test(a.approvalId) ||
      typeof a.summary !== 'string' ||
      a.summary.length > 8000 ||
      typeof a.expiresAt !== 'number' ||
      !Number.isFinite(a.expiresAt) ||
      a.fullyShown !== true
    )
      continue
    out.push({ requestId: v.requestId, approvalId: a.approvalId, summary: a.summary, expiresAt: a.expiresAt })
  }
  return out
}

/** 欄に置く操作。承認待ちは許可・拒否・停止、許可した操作の実行中は停止だけ。 */
export const actionsFor = (item: EvenaiApproval): ('once' | 'deny' | 'stop')[] =>
  'running' in item ? ['stop'] : ['once', 'deny', 'stop']

/** 許可・拒否・停止の結果の文。 */
export function decisionText(
  action: 'once' | 'deny' | 'stop',
  status: number,
  data: Record<string, unknown> | null,
): string {
  if (action === 'stop') {
    if (status === 202)
      return data?.status === 'cancel-unknown'
        ? 'Even AI の依頼の停止を依頼しましたが、止まったか確認できませんでした。'
        : 'Even AI の依頼を停止しました。'
    if (status === 409) return 'この依頼はもう終わっています。'
    return `送信できませんでした（HTTP ${status}）。`
  }
  if (status === 200)
    return action === 'once' ? 'Even AI の依頼を一度だけ許可しました。' : 'Even AI の依頼を拒否しました。'
  if (status === 202) return `${action === 'once' ? '許可' : '拒否'}を送りましたが、届いたか確認できませんでした。`
  if (data?.error === 'operation_running')
    return '家の会話で許可した操作がまだ実行中です。終わってから許可してください（拒否・停止はできます）。'
  if (data?.error === 'approval_expired') return '確認の期限が切れました。'
  if (status === 409) return 'この確認はすでに処理済みか、受け付けられませんでした。'
  return `送信できませんでした（HTTP ${status}）。`
}

/** 欄を動かす。見えている間だけ数秒ごとに取り直す。古い BFF（404）・本人でない（403）・失敗の時は欄を隠す。 */
export function initEvenaiApprovals({
  call,
  root,
  intervalMs = 5000,
}: {
  call: Call
  root: HTMLElement
  intervalMs?: number
}) {
  const foundList = root.querySelector<HTMLElement>('[data-evenai-list]'),
    foundMessage = root.querySelector<HTMLElement>('[data-evenai-message]')
  if (!foundList || !foundMessage) return { refresh: async () => {} }
  const list: HTMLElement = foundList,
    message: HTMLElement = foundMessage
  let loading = false,
    busy = false,
    shown = '',
    messageAt = 0
  const render = (items: EvenaiApproval[]) => {
    const key = JSON.stringify(items)
    root.hidden = !items.length && !message.textContent
    if (key === shown) return
    shown = key
    list.replaceChildren()
    for (const item of items) {
      const li = document.createElement('li')
      const summary = document.createElement('p')
      summary.className = 'evenai-summary'
      summary.textContent = item.summary
      const expiry = document.createElement('p')
      expiry.className = 'muted'
      expiry.textContent =
        'running' in item
          ? '一度だけ許可した操作を実行中です（停止できます）。'
          : `期限 ${new Date(item.expiresAt).toLocaleTimeString('ja-JP')}（過ぎると自動で拒否）`
      const actions = document.createElement('div')
      actions.className = 'actions'
      for (const [action, label, cls] of (
        [
          ['once', '一度だけ許可', ''],
          ['deny', '拒否', 'secondary'],
          ['stop', '停止', 'secondary'],
        ] as const
      ).filter(([a]) => actionsFor(item).includes(a))) {
        const button = document.createElement('button')
        button.type = 'button'
        button.textContent = label
        if (cls) button.className = cls
        button.addEventListener('click', () => void decide(item, action))
        actions.append(button)
      }
      li.append(summary, expiry, actions)
      list.append(li)
    }
  }
  async function decide(item: EvenaiApproval, action: 'once' | 'deny' | 'stop') {
    if (busy) return
    busy = true
    for (const b of root.querySelectorAll('button')) b.disabled = true
    try {
      const result =
        action === 'stop'
          ? await call(`requests/${item.requestId}/cancel`, {
              method: 'POST',
              headers: { 'Content-Type': 'application/json' },
              body: '{}',
            })
          : await call('approvals', {
              method: 'POST',
              headers: { 'Content-Type': 'application/json' },
              body: JSON.stringify({
                requestId: item.requestId,
                approvalId: 'approvalId' in item ? item.approvalId : '',
                choice: action,
              }),
            })
      message.textContent = decisionText(action, result.status, result.data)
    } catch {
      message.textContent = '結果を送信できたか確認できませんでした。通信状態を確認してください。'
    }
    messageAt = Date.now()
    busy = false
    for (const b of root.querySelectorAll('button')) b.disabled = false
    shown = ''
    await refresh()
  }
  async function refresh() {
    if (loading || busy || document.visibilityState !== 'visible') return
    loading = true
    try {
      const result = await call('evenai/approvals')
      const items = result.status === 200 ? validateEvenaiApprovals(result.data) : null
      if (!items) {
        root.hidden = true
        return
      }
      // 確認待ちが無く、前の結果の文を出してから少し経ったら、文も消して欄を閉じる。
      if (!items.length && Date.now() - messageAt > 8000) message.textContent = ''
      render(items)
    } catch {
      /* 一時的な失敗では前の表示のまま */
    } finally {
      loading = false
    }
  }
  window.setInterval(() => void refresh(), intervalMs)
  document.addEventListener('visibilitychange', () => void refresh())
  void refresh()
  return { refresh }
}
