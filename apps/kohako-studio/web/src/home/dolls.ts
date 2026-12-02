/** BOXP-766: 作業中の AI モデルの人形（現行仕様 Projects/kohako-home/model-dolls-home-spec.md）。表示の決まりだけ。 */
import { obsidianNoteUrl } from './markdown'
export type DollGroup = {
  key: string
  name: string
  version: number
  model: string | null
  plainLabel: string | null
  /** BOXP-912: Waiting の票の休憩姿の人形（W1）。作業中の人形には付かない。 */
  pose?: 'rest'
  tickets: { id: string; assignee: string; model: string | null }[]
}
export type TicketDetail = {
  id: string
  title: string | null
  assignee: string | null
  status: string | null
  ticketUpdatedAt: string | null
  latestNoteAt: string | null
  latestNoteSource: string | null
  progress: string | null
  blocker: string | null
  decision: string | null
  readError: string | null
  /** BOXP-912: In Progress か Waiting（W6）。古い BFF では無い。 */
  lane?: string | null
}
export type TicketResult = { state: 'ok'; fetchedAt: string; item: TicketDetail }
type Tasks = { state: string; dolls?: DollGroup[]; restingDolls?: DollGroup[] }
export type DollsState = 'loading' | 'working' | 'none' | 'stale' | 'unavailable'

/** 家に置いてある絵（本人が採用した 9 案）。版 2 は机で作業する姿（D7）、版 1 は配備の切り替わり中のために残す（D8）。ここに無い鍵・版は無地の版 2。 */
const art = new Set(['fable', 'opus', 'sonnet', 'terra', 'sol', 'luna', 'astra', 'neon', 'plain'])
/** D8: 絵の中身の sha256 先頭 8 桁。ファイル名に入れ、絵の中身か版が変わるたびに URL のパスを変えて、保存済みの旧版に負けないようにする（BOXP-793 TD-01）。
 *  絵を差し替えたらファイル名とここを直す（dolls.test.ts が中身と突き合わせる）。 */
const artHash: Record<string, string> = {
  'astra-v1': '4f9edbb7',
  'astra-v2': 'b571408c',
  'fable-v1': '62a00247',
  'fable-v2': '8cbd9b6a',
  'luna-v1': 'c10991c6',
  'luna-v2': 'ebc3aed9',
  'neon-v1': '10adc2b8',
  'neon-v2': '4f15d452',
  'opus-v1': '3b456974',
  'opus-v2': '4bc2d29b',
  'plain-v1': '0cb3c166',
  'plain-v2': '0e5478a5',
  'sol-v1': '5537de5e',
  'sol-v2': 'dafe9223',
  'sonnet-v1': '349abeba',
  'sonnet-v2': '372dda10',
  'terra-v1': 'd96ee55e',
  'terra-v2': 'bf69fe3c',
}
/** BOXP-912 W3: 休憩姿の絵（版 1）の中身の sha256 先頭 8 桁。 */
const restHash: Record<string, string> = {
  'astra-rest1': '03525a8c',
  'fable-rest1': '75bead32',
  'luna-rest1': '708808dc',
  'neon-rest1': '56948794',
  'opus-rest1': 'f418bb5a',
  'plain-rest1': '37c04b53',
  'sol-rest1': 'c9c0afff',
  'sonnet-rest1': 'b59220b3',
  'terra-rest1': 'f76cd26e',
}
export function dollImage(key: string, version: number, pose?: 'rest'): string {
  if (pose === 'rest') {
    const rest = art.has(key) && version === 1 ? `${key}-rest1` : 'plain-rest1'
    return `./kohako/dolls/${rest}.${restHash[rest]}.webp`
  }
  const name = art.has(key) && (version === 1 || version === 2) ? `${key}-v${version}` : 'plain-v2'
  return `./kohako/dolls/${name}.${artHash[name]}.webp`
}

/** 状態（3 章）と、いま並べる人形・「+N」の数（D5）。 */
export function dollsView(
  status: { tasks: Tasks } | null,
  failed: boolean,
  shape: string,
): { state: DollsState; shown: DollGroup[]; more: number } {
  const limit = shape === 'portrait' ? 3 : 5
  // W5: 作業中の人形を先に、続けて休憩姿の人形。見せる数は両方を合わせて数える。
  const dolls =
    status?.tasks.state === 'ok' ? [...(status.tasks.dolls ?? []), ...(status.tasks.restingDolls ?? [])] : null
  const state: DollsState = !status
    ? failed
      ? 'unavailable'
      : 'loading'
    : failed
      ? 'stale'
      : !dolls
        ? 'unavailable'
        : dolls.length
          ? 'working'
          : 'none'
  const all = state === 'working' || state === 'stale' ? (dolls ?? []) : []
  return { state, shown: all.slice(0, limit), more: Math.max(0, all.length - limit) }
}

export function ago(iso: string | null, now: number): string {
  const t = iso ? Date.parse(iso) : Number.NaN
  if (!Number.isFinite(t)) return '時刻不明'
  const m = Math.floor((now - t) / 60000)
  if (m < 1) return '1分以内'
  if (m < 60) return `${m}分前`
  const h = Math.floor(m / 60)
  return h < 24 ? `${h}時間前` : `${Math.floor(h / 24)}日前`
}

/** カードに出す文字（T4）。detail は null=取得中、'error'=失敗。値は呼び出し側で textContent にだけ入れる。 */
export function cardOf(
  doll: DollGroup,
  ticket: DollGroup['tickets'][number],
  detail: TicketResult | 'error' | null,
  now: number,
) {
  const item = detail && detail !== 'error' ? detail.item : null
  const model =
    doll.key === 'plain'
      ? `実行モデル ${doll.plainLabel ?? 'モデル未確認'}`
      : ticket.model
        ? `実行モデル（見込み） ${ticket.model}`
        : '実行モデル 未確認（票か CLI の既定で決まります）'
  const situation = [
    ...(item?.blocker ? [`止まり: ${item.blocker}`] : []),
    ...(item?.decision ? [`判断: ${item.decision}`] : []),
  ]
  return {
    name: doll.name,
    state: doll.pose === 'rest' ? '休憩中・自動再開待ち（時刻か他の票の完了で runner が再開）' : '作業中',
    assignee: `担当 ${ticket.assignee}`,
    model,
    ticket: item?.title ? `${ticket.id} ${item.title}` : ticket.id,
    noteHead: !detail
      ? '記録を取得中'
      : detail === 'error'
        ? '記録を取得できません'
        : item?.latestNoteAt || item?.progress
          ? `最新の記録 ${ago(item.latestNoteAt, now)}${item.latestNoteSource ? `・${item.latestNoteSource}` : ''}`
          : '最新の記録はありません',
    noteBody: item?.progress ?? '',
    situation,
    fresh: detail && detail !== 'error' ? `取得 ${ago(detail.fetchedAt, now)}` : '',
  }
}

/** 並びを作り直すかどうかの鍵。票の ID・担当・モデルまで含める（件数が同じでも票が入れ替われば作り直す）。 */
export function dollsKey(v: { state: DollsState; shown: DollGroup[]; more: number }): string {
  return JSON.stringify([
    v.state,
    v.more,
    v.shown.map((d) => [
      d.key,
      d.pose ?? 'work',
      d.version,
      d.plainLabel,
      d.tickets.map((t) => [t.id, t.assignee, t.model]),
    ]),
  ])
}

/**
 * カードの「Obsidianで開く」（T7, BOXP-766 TD-04）。いま選んでいる票の詳細が取れ、返った票の番号が同じで、
 * 番号の形が BOXP-N（1〜6 桁、先頭 0 なし）の時だけ、BOXP vault の Tickets/BOXP-N.md を開く URL を返す。
 */
export function ticketLink(id: string, detail: TicketResult | 'error' | null): { id: string; href: string } | null {
  if (!detail || detail === 'error' || detail.item?.id !== id || !/^BOXP-[1-9]\d{0,5}$/.test(id)) return null
  return { id, href: obsidianNoteUrl(`Tickets/${id}.md`) }
}
