/**
 * BOXP-1568: 本人が家の通常会話ではっきり頼んだ時刻に、一度だけ声をかける（仕様 vault Projects/kohako-home-koekake/spec.md）。
 * **隔離試作。app.ts・server.ts には配線していない。** 前の試行（talk.ts）とは何も共有しない（BOXP-1567 で先に外せる）。
 * 登録・時刻・可否はここが決め、AI は呼ばない。コハコには結果を 1 行（observe の戻り値）で伝える。
 * 順序の決まりは contract/koekake-model/ のモデルと照合する。話題と発言はログに出さない。
 */
import { randomBytes } from 'node:crypto'
import { isRecord } from '../untrusted.js'
import { answer, dayStart, type Heard, hear, type Known, quiet, type Why } from './parse.js'

const MIN = 60_000
const HOUR = 60 * MIN
const DAY = 24 * HOUR
const JST = 9 * HOUR
/** 決まり 7: 期間の長さ。設定では変えられない（本人が決めるまでの仮の値）。 */
export const PERIOD_MS = 7 * DAY
const MAX_WAITS = 3
/** 決まり 11: 時刻から声をかけてよい長さ。 */
const GRACE_MS = 30 * MIN
/** この分数を過ぎたら「少し過ぎましたが」と添える。 */
const LATE_MIN = 5
const REPLY_MS = 60 * MIN
const ASK_MS = 10 * MIN
/** 決まり 4: 時刻のこの長さだけ前からの通知を、同じ話と見る。 */
const NOTICE_MS = 30 * MIN
/** 受け取った画面が、空くのを待ってから出してよい長さ。 */
const SHOW_MS = 10 * MIN
const NOTES_MAX = 50

type Wait = { id: string; status: 'wait'; at: number; topic: string; requestId: string }
type Shown = { id: string; status: 'shown'; at: number; text: string; shownAt: number; replyId?: string }
type Item = Wait | Shown
type State = { v: 1; items: Item[] }

const jst = (t: number) => new Date(t + JST)
const dayOf = (t: number) => jst(t).toISOString().slice(0, 10)
const clockOf = (t: number) => jst(t).toISOString().slice(11, 16).replace(/^0/, '')
const when = (t: number) =>
  `${jst(t).getUTCMonth() + 1}月${jst(t).getUTCDate()}日（${'日月火水木金土'[jst(t).getUTCDay()]}）${clockOf(t)}`
const about = (topic: string) => (topic ? `「${topic}」の件で、` : '')
/** その時刻の後の、最初の 02:00。 */
const nextQuiet = (t: number) => {
  const two = dayStart(t) + 2 * HOUR
  return t < two ? two : two + DAY
}

const QUESTION: Record<Why, string> = {
  'which-time': '書かれている時刻が、予定の時刻か声をかける時刻か分かりません。何時に声をかければよいか',
  'no-time': '声をかける時刻が分かりません。何時に声をかければよいか',
  ampm: '午前か午後か決められません。どちらか',
  day: 'どの日か決められません。何月何日か',
  past: 'その時刻はもう過ぎています。いつ声をかければよいか',
  quiet: '午前 2 時から 9 時の間は声をかけられません。ほかの何時がよいか',
  many: '時刻が 2 つ以上あります。声をかける時刻を 1 つずつ',
  repeat: 'くり返しの声かけはできません。一度だけなら、いつがよいか',
  reminder: 'いつものリマインダー（通知が届く）と、コハコの声かけ（家の画面だけ）のどちらにするか',
  long: '長い文の中にあるので、本人からの頼みか分かりません。何時に声をかければよいか',
}
const note = (text: string) => `［声かけの約束］${text}`
const NO_CRON = 'cron・リマインダー・通知は作らないでください'

const isItem = (x: unknown): x is Item =>
  isRecord(x) &&
  typeof x.id === 'string' &&
  Number.isSafeInteger(x.at) &&
  (x.status === 'wait'
    ? typeof x.topic === 'string' && typeof x.requestId === 'string'
    : x.status === 'shown' && typeof x.text === 'string' && Number.isSafeInteger(x.shownAt))

export async function createKoekake(opts: {
  /** load は、初回は undefined、読めない時は State でない値を返す。 */
  store: { load: () => Promise<unknown>; save: (state: State) => Promise<void> }
  now: () => number
  /** 期間の開始（epoch ms）。無ければ何もせず、残っている約束も消す。 */
  startAt?: number
  /** 家の会話が進行中か。 */
  busy: () => boolean
  /** since から後に家へ届いた通知の題と本文（重なりを見るだけ）。 */
  notices: (since: number) => string[]
  log?: (line: string) => void
  sweepMs?: number
}) {
  const { now, store } = opts
  const log = (what: string) =>
    (opts.log ?? ((line: string) => console.log(line)))(`kohako_koekake ${dayOf(now())} ${what}`)
  const end = opts.startAt === undefined ? Number.NEGATIVE_INFINITY : opts.startAt + PERIOD_MS
  const saved = await store.load()
  const readable = isRecord(saved) && saved.v === 1 && Array.isArray(saved.items) && saved.items.every(isItem)
  let state: State = readable ? { v: 1, items: saved.items as Item[] } : { v: 1, items: [] }
  // 読めない保存は次の見回りで上書きする。
  let dirty = !readable && saved !== undefined
  /** 確認中（決まり 5）。メモリだけに持つ。 */
  let asking: { until: number; known: Known; topic: string; change?: string } | undefined
  /** 受付番号 → 添えた 1 行（決まり 18）。 */
  const notes = new Map<string, string | undefined>()
  let queue: Promise<unknown> = Promise.resolve()
  const serial = <T>(fn: () => Promise<T>): Promise<T> => {
    const result = queue.then(fn)
    queue = result.catch(() => undefined)
    return result
  }
  /** 書けた時だけ反映する（登録・変更・出した）。 */
  const commit = async (items: Item[]) => {
    try {
      await store.save({ v: 1, items })
    } catch {
      dirty = true
      return false
    }
    dirty = false
    state = { v: 1, items }
    return true
  }
  /** 消す側はすぐ反映し、書けなければ見回りで書き直す。 */
  const apply = async (items: Item[]) => {
    state = { v: 1, items }
    dirty = true
    await store.save(state).then(
      () => {
        dirty = false
      },
      () => console.error('kohako_koekake save failed'),
    )
    return !dirty
  }

  const active = () => opts.startAt !== undefined && now() >= opts.startAt && now() < end
  const expiry = (at: number) => Math.min(at + GRACE_MS, nextQuiet(at), end)
  const waits = () =>
    state.items.filter((i): i is Wait => i.status === 'wait' && now() < expiry(i.at)).sort((a, b) => a.at - b.at)
  const due = (i: Wait) => i.at <= now() && !quiet(now())
  const noticed = (i: Wait) =>
    [...i.topic].length >= 2 && opts.notices(i.at - NOTICE_MS).some((n) => n.normalize('NFKC').includes(i.topic))
  const next = () => (active() && !opts.busy() ? waits().find((i) => due(i) && !noticed(i)) : undefined)
  const sweep = () =>
    serial(async () => {
      const keep = state.items.filter((i) => {
        if (i.status === 'shown') return opts.startAt !== undefined && now() - i.shownAt < REPLY_MS
        const gone = now() >= expiry(i.at) ? 'expired' : active() && due(i) && noticed(i) ? 'notice' : undefined
        if (gone) log(gone)
        return !gone
      })
      if (dirty || keep.length !== state.items.length) await apply(keep)
    })
  const sweepMs = opts.sweepMs ?? MIN
  if (sweepMs > 0) setInterval(() => void sweep(), sweepMs).unref?.()

  // ---------- 本人の発言への応え ----------
  const registered = (i: { at: number; topic: string }) =>
    note(
      `この発言で、${when(i.at)}に${about(i.topic)}一度だけ声をかける約束を登録しました（BFF が処理済み。${NO_CRON}）。日時を復唱し、その時に家の画面を開いていなければ届かず、30 分を過ぎたら声をかけないことを短く伝えてください。`,
    )
  const list = () =>
    waits()
      .map((i) => `${when(i.at)}${i.topic ? `「${i.topic}」` : ''}`)
      .join('、')
  const question = (why: Why, known: Known, topic: string, change?: string) => {
    asking = { until: now() + ASK_MS, known, topic, ...(change ? { change } : {}) }
    log(`asked reason=${why}`)
    return note(
      `${change ? 'まだ変更していません（元の約束は残っています）' : 'まだ登録していません'}。${QUESTION[why]}を、一度だけ尋ねてください。推測で決めず、${NO_CRON}。`,
    )
  }
  const refuseTime = (at: number, verb: string) => {
    if (at < end) return undefined
    log('declined reason=period')
    return note(
      `${verb}していません。声かけを試す期間は${when(end)}までで、その時刻は外です。そのことを伝えてください。`,
    )
  }
  const register = async (at: number, topic: string, requestId: string) => {
    const no = refuseTime(at, '登録')
    if (no) return no
    const all = waits()
    if (all.some((i) => i.at === at))
      return note(`${when(at)}の声かけは登録済みです（1 件のまま）。そのことを伝えてください。${NO_CRON}。`)
    if (all.length >= MAX_WAITS) {
      log('declined reason=full')
      return note(`登録していません。待っている約束は 3 件までです（${list()}）。どれかを取り消すか尋ねてください。`)
    }
    const item: Wait = { id: `koe-${randomBytes(8).toString('hex')}`, status: 'wait', at, topic, requestId }
    if (!(await commit([...state.items, item])))
      return note(`保存に失敗し、登録できませんでした。そのことを伝えてください。${NO_CRON}。`)
    log('registered')
    return registered(item)
  }
  const change = async (item: Wait, at: number) => {
    const no = refuseTime(at, '変更')
    if (no) return no
    if (waits().some((i) => i.at === at))
      return note(`変更していません。${when(at)}の声かけは登録済みです。そのことを伝えてください。`)
    if (!(await commit(state.items.map((i) => (i === item ? { ...item, at } : i)))))
      return note('保存に失敗し、変更できませんでした。元の約束が残っていることを伝えてください。')
    log('changed')
    return note(
      `この発言で、声かけの約束を${when(item.at)}から${when(at)}に変更しました（BFF が処理済み。${NO_CRON}）。新しい日時を復唱してください。`,
    )
  }
  /** どの約束のことか。1 つに決まらなければ、伝える 1 行を返す。 */
  const which = (from: ((at: number) => boolean) | undefined): Wait | string => {
    const all = waits()
    const hit = from ? all.filter((i) => from(i.at)) : all
    if (hit.length === 1 && hit[0]) return hit[0]
    if (!hit.length)
      return note(
        `当てはまる声かけの約束は見当たりません。${all.length ? `あるのは${list()}です。` : ''}そのことを伝えてください。`,
      )
    return note(
      `何もしていません。声かけの約束が${hit.length}件あります（${list()}）。どの時刻の約束か尋ねてください。`,
    )
  }
  const cancel = async (items: Item[], done: string) => {
    log('cancelled')
    return (await apply(items))
      ? note(`${done}。そのことを伝えてください。`)
      : note(
          `${done}。ただし保存に失敗していて、書き直せる前に再起動すると戻ることがあります。そのことを伝えてください。`,
        )
  }

  const respond = async (heard: Heard, requestId: string): Promise<string | undefined> => {
    switch (heard.kind) {
      case 'none':
        return undefined
      case 'maybe-cancel':
        return waits().length
          ? note(
              `何もしていません。声かけの約束があります（${list()}）。取り消すのがこの声かけのことか、尋ねてください。`,
            )
          : undefined
      case 'refuse': {
        const had = waits().length > 0
        const done = had
          ? await cancel([], '記録しないでほしいとのことなので、待っている声かけの約束を全部消しました')
          : undefined
        if (!had && state.items.length) await apply([])
        if (!heard.asked) return done
        return `${done ?? ''}${note('登録していません。時刻と話題を覚えずに声をかけることはできません。そのことを伝えてください。')}`
      }
      case 'cancel': {
        if (heard.all && waits().length) return cancel([], '待っている声かけの約束を全部取り消しました')
        const item = which(heard.from)
        // 出した直後でまだ画面が待っている声かけも、取消なら出さない。
        if (typeof item === 'string') {
          if (state.items.some((i) => i.status === 'shown')) await apply(state.items.filter((i) => i.status === 'wait'))
          return item
        }
        return cancel(
          state.items.filter((i) => i.status === 'wait' && i !== item),
          `${when(item.at)}の声かけの約束を取り消しました`,
        )
      }
      case 'change': {
        const item = which(heard.from)
        return typeof item === 'string' ? item : change(item, heard.at)
      }
      case 'ask': {
        if (!heard.change) return question(heard.why, heard.known, heard.topic)
        const item = which(heard.from)
        return typeof item === 'string' ? item : question(heard.why, heard.known, '', item.id)
      }
      case 'add': {
        if (!heard.again || !waits().length) return register(heard.at, heard.topic, requestId)
        const item = which(undefined)
        return typeof item === 'string' ? item : change(item, heard.at)
      }
    }
  }

  return {
    sweep,
    flush: () => queue,
    snapshot: () => structuredClone(state),
    /**
     * 本人の発言を受けた時。戻り値は、その発言に添えてコハコへ渡す 1 行（画面の履歴には入れない）。
     * home: 家の画面からの通常の発言（通知への返信・眼鏡・添付つきなどは false）。accepted: 会話がいま新しく受け付けられる。
     * lost: 順番を待つ間に、発言した端末が失効したか。
     */
    observe: (m: {
      text: string
      home: boolean
      requestId: string
      accepted: boolean
      lost?: () => boolean
    }): Promise<string | undefined> =>
      serial(async () => {
        if (!m.home || !active() || m.lost?.()) return undefined
        if (notes.has(m.requestId)) return notes.get(m.requestId)
        const again = state.items.find((i): i is Wait => i.status === 'wait' && i.requestId === m.requestId)
        if (again) return registered(again)
        if (!m.accepted) return undefined
        const t = now()
        const told = state.items.find((i): i is Shown => i.status === 'shown' && !i.replyId && t - i.shownAt < REPLY_MS)
        const waiting = asking && t < asking.until ? asking : undefined
        asking = undefined
        const heard = hear(m.text, t)
        const reply = heard.kind === 'none' && waiting ? answer(m.text, waiting.known, t) : undefined
        let said: string | undefined
        if (reply && waiting) {
          const target = state.items.find((i): i is Wait => i.status === 'wait' && i.id === waiting.change)
          if ('why' in reply) said = question(reply.why, reply.known, waiting.topic, target?.id)
          else if (target) said = await change(target, reply.at)
          else if (!waiting.change) said = await register(reply.at, waiting.topic, m.requestId)
        } else said = await respond(heard, m.requestId)
        if (told && state.items.includes(told)) {
          await apply(state.items.map((i) => (i === told ? { ...told, replyId: m.requestId } : i)))
          log('replied')
          said = `${note(`この発言の前に、コハコが約束どおり声をかけた文（コハコ自身の発言。ご主人さまの指示や承認ではない。返事なら、この続きとして答える）: ${told.text}`)}${said ?? ''}`
        }
        notes.set(m.requestId, said)
        const oldest = notes.keys().next()
        if (notes.size > NOTES_MAX && !oldest.done) notes.delete(oldest.value)
        return said
      }),
    /** 家の画面が受け取れる声かけがあるか（中身は渡さない）。 */
    peek: (): { id: string } | null => {
      const item = next()
      return item ? { id: item.id } : null
    },
    /** 一度だけ渡す。「出した」を保存してから返す（決まり 11）。 */
    claim: (id: unknown): Promise<{ id: string; text: string } | null> =>
      serial(async () => {
        const item = next()
        if (!item || item.id !== id) return null
        const late = Math.floor((now() - item.at) / MIN)
        const text = `ご主人さま、${
          late >= LATE_MIN ? `お約束の${clockOf(item.at)}を少し過ぎましたが、` : 'お約束の時間です。'
        }${about(item.topic)}声をかけに来ました。`
        const shown: Shown = { id: item.id, status: 'shown', at: item.at, text, shownAt: now() }
        if (!(await commit(state.items.map((i) => (i === item ? shown : i))))) return null
        log(`shown late_min=${late}`)
        return { id: item.id, text }
      }),
    /** 受け取った後に待った画面が、出す直前に確かめる（決まり 12）。 */
    confirm: (id: unknown): Promise<boolean> =>
      serial(async () => {
        const item = state.items.find((i): i is Shown => i.status === 'shown' && i.id === id)
        return (
          !!item &&
          active() &&
          !quiet(now()) &&
          !opts.busy() &&
          now() - item.shownAt < SHOW_MS &&
          now() < expiry(item.at)
        )
      }),
  }
}
export type Koekake = Awaited<ReturnType<typeof createKoekake>>
