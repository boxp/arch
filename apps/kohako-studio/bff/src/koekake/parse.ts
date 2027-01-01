/**
 * BOXP-1568: 本人の発言から「◯時に声をかけて」だけを読み取る（仕様 vault Projects/kohako-home-koekake/spec.md の決まり 2〜5・8〜10・14）。
 * 決まった言い方だけを拾い、時刻が 1 つに決まらなければ確認（ask）にする。AI は使わない。ここは状態を持たない。
 */
import { redactSecrets } from '../secrets.js'

const MIN = 60_000
const HOUR = 60 * MIN
const DAY = 24 * HOUR
const JST = 9 * HOUR
export const TOPIC_MAX = 20
/** これより長い発言の中の頼みは、貼り付けかもしれないので確認する。 */
const LONG = 200

/** その時刻の日の、JST 0 時。 */
export const dayStart = (t: number) => Math.floor((t + JST) / DAY) * DAY - JST
const hourOf = (t: number) => Math.floor((t - dayStart(t)) / HOUR)
/** 決まり 6: JST 02:00〜08:59。 */
export const quiet = (t: number) => hourOf(t) >= 2 && hourOf(t) < 9

export type Why = 'which-time' | 'no-time' | 'ampm' | 'day' | 'past' | 'quiet' | 'many' | 'repeat' | 'reminder' | 'long'
/** 確認の返事と合わせる、もう分かっている部分。 */
export type Known = { day?: string; part?: string; clock?: string; at?: number }
/** その時刻の約束を指しているか（「15時の声かけ」）。 */
type Pick = (at: number) => boolean
export type Heard =
  | { kind: 'none' | 'maybe-cancel' }
  | { kind: 'add'; at: number; topic: string; again: boolean }
  | { kind: 'change'; at: number; from?: Pick }
  | { kind: 'ask'; why: Why; known: Known; topic: string; change: boolean; from?: Pick }
  | { kind: 'cancel'; all: boolean; from?: Pick }
  | { kind: 'stop' }
  /** 何をとは言わない「止めて」。声かけのことかは、前の話で決める（決まり 21）。 */
  | { kind: 'bare'; stop: boolean }
  | { kind: 'refuse'; asked: boolean }

// ---------- 時刻 ----------
const DAY_RE =
  '今日|本日|今夜|今晩|明日|あした|あす|明後日|あさって|\\d{1,2}月\\d{1,2}日|\\d{1,2}/\\d{1,2}|(?:今週の?|来週の?|再来週の?)?[月火水木金土日]曜日?|今週|来週|再来週|来月|\\d{1,2}日(?![間後前])'
const PART_RE = '午前|午後|[AP]M|早朝|朝|お?昼|夕方|深夜|夜|晩'
const CLOCK_RE = '\\d{1,2}:\\d{2}|\\d{1,2}時(?!間)(?:半|\\d{1,2}分)?|正午'
const REL_RE =
  '(?:(?<rh>\\d{1,2})時間(?:(?<rhalf>半)|(?<rhm>\\d{1,2})分)?|(?<rm>\\d{1,3})分)(?:後|(?:経|た)?ったら|したら)'
/** 名前つきの組は 1 つの正規表現に 1 回しか置けないので、読み直しは TIME で行う。 */
const bare = (s: string) => s.replace(/\?<\w+>/g, '?:')
const ABS_RE = `(?:(?<day>${DAY_RE})(?:\\([月火水木金土日]\\))?[のは、]?)?(?:(?<part>${PART_RE})の?)?(?<clock>${CLOCK_RE})(?:の(?<before>\\d{1,3})分前)?`
const TIME_RE = `(?<![\\d:/])(?:${REL_RE}|${ABS_RE})`
const TIME = new RegExp(`^${TIME_RE}$`, 'i')
const TIMES = new RegExp(bare(TIME_RE), 'gi')
const has = (text: string) => text.search(TIMES) >= 0

type Time = { at: number } | { why: Why; known: Known }
type Parts = Known & { before?: string }

/** 日の言葉 → JST 0 時。undefined は日が書かれていない、null はどの日か決められない。 */
function dayOf(word: string | undefined, now: number): number | null | undefined {
  if (!word) return undefined
  const today = dayStart(now)
  const ahead = /^(?:明日|あした|あす)$/.test(word) ? 1 : /^(?:明後日|あさって)$/.test(word) ? 2 : 0
  // 夜中の「今日」「明日」は、寝て起きた後の日とも取れる。
  if (ahead || /^(?:今日|本日|今夜|今晩)$/.test(word)) return hourOf(now) < 6 ? null : today + ahead * DAY
  const week = /^([月火水木金土日])曜/.exec(word)
  if (week) {
    const gap = ('日月火水木金土'.indexOf(week[1] ?? '') - new Date(now + JST).getUTCDay() + 7) % 7
    return gap ? today + gap * DAY : null
  }
  const date = /^(?:(\d{1,2})[月/])?(\d{1,2})日?$/.exec(word)
  if (!date) return null
  const y = new Date(now + JST).getUTCFullYear()
  const month = date[1] ? Number(date[1]) : new Date(now + JST).getUTCMonth() + 1
  for (const year of date[1] ? [y, y + 1] : [y]) {
    const d = new Date(Date.UTC(year, month - 1, Number(date[2])))
    if (d.getUTCMonth() !== month - 1 || d.getUTCDate() !== Number(date[2])) continue
    if (d.getTime() - JST >= today) return d.getTime() - JST
  }
  return null
}

/** 時の読み方の候補（その日の 0 時からの時間）。空は決められない。 */
function hours(h: number, part: string | undefined, colon: boolean): number[] {
  switch (part?.toUpperCase()) {
    case '午前':
    case 'AM':
      return h < 12 ? [h] : []
    case '午後':
    case 'PM':
      return h < 12 ? [h + 12] : h > 12 && h < 24 ? [h] : []
    case '朝':
    case '早朝':
      return h >= 4 && h < 12 ? [h] : []
    case '昼':
    case 'お昼':
      return h === 11 || h === 12 ? [h] : h >= 1 && h <= 4 ? [h + 12] : h > 12 && h < 17 ? [h] : []
    case '夕方':
      return h >= 3 && h <= 7 ? [h + 12] : h >= 15 && h < 20 ? [h] : []
    case '夜':
    case '晩':
      return h >= 6 && h <= 12 ? [h + 12] : h >= 18 && h <= 24 ? [h] : []
    case '深夜':
      return h === 24 ? [24] : []
    default:
      if (h > 26) return []
      return colon || h === 0 || h >= 12 ? [h] : [h, h + 12]
  }
}

function resolve(p: Parts, now: number): Time {
  const { day, clock } = p
  const part = p.part ?? (day && /^今[夜晩]$/.test(day) ? '夜' : undefined)
  const keep: Known = { ...(day ? { day } : {}), ...(p.part ? { part: p.part } : {}), ...(clock ? { clock } : {}) }
  const date = dayOf(day, now)
  if (date === null) return { why: 'day', known: { ...keep, day: undefined } }
  if (!clock) return { why: 'no-time', known: keep }
  const onlyDay: Known = day ? { day } : {}
  const m = clock === '正午' ? ['', '12'] : /^(\d+)(?:(:)(\d+)|時(?:(半)|(\d+)分)?)$/.exec(clock)
  if (!m) return { why: 'no-time', known: onlyDay }
  const h = Number(m[1])
  const minutes = m[4] ? 30 : Number(m[3] ?? m[5] ?? 0)
  if (minutes > 59) return { why: 'no-time', known: onlyDay }
  // 0 時は、日が無ければ次の 0 時。「明日の0時」は今夜とも明日の夜とも取れる。
  if (h === 0 && day && !/\d/.test(day)) return { why: 'day', known: { ...keep, day: undefined } }
  const read = hours(h, part, m[2] === ':')
  if (!read.length) return { why: 'ampm', known: { ...onlyDay, clock } }
  const today = dayStart(now)
  const base = date ?? (h === 0 && !part ? today + DAY : today)
  const at = (b: number, hour: number) => b + hour * HOUR + minutes * MIN - Number(p.before ?? 0) * MIN
  const first = read.map((x) => at(base, x))
  // 午前午後も日も無ければ、24 時間以内の読み方を全部比べる（20 時の「10時」は今夜とも明朝とも取れる）。
  const all = read.length > 1 && date === undefined ? [...first, ...read.map((x) => at(base + DAY, x))] : first
  const open = all.filter((t) => t > now && (date !== undefined || read.length === 1 || t - now < DAY))
  const good = open.filter((t) => !quiet(t))
  if (good.length > 1) return { why: 'ampm', known: { ...onlyDay, clock } }
  const only = good[0]
  if (only !== undefined && first.includes(only)) return { at: only }
  if (only === undefined && open.length) return { why: 'quiet', known: onlyDay }
  return { why: 'past', known: onlyDay }
}

function read(text: string, now: number): Time {
  const g = TIME.exec(text)?.groups
  if (!g) return { why: 'no-time', known: {} }
  if (g.rh || g.rm) {
    const ahead = Number(g.rh ?? 0) * 60 + (g.rhalf ? 30 : Number(g.rhm ?? 0)) + Number(g.rm ?? 0)
    // 言った時刻より早くならないよう、分に切り上げる。
    const at = Math.ceil((now + ahead * MIN) / MIN) * MIN
    if (at <= now) return { why: 'past', known: {} }
    return quiet(at) ? { why: 'quiet', known: {} } : { at }
  }
  return resolve({ day: g.day, part: g.part, clock: g.clock, before: g.before }, now)
}

/** 「15時の声かけ」が指す約束か。午前午後が無ければ両方の読み方を許す。 */
function picker(text: string | undefined, now: number): Pick | undefined {
  const g = text ? TIME.exec(text)?.groups : undefined
  const clock = g?.clock
  if (!clock) return undefined
  const m = clock === '正午' ? ['', '12'] : /^(\d+)(?:(:)(\d+)|時(?:(半)|(\d+)分)?)$/.exec(clock)
  const minutes = m?.[4] ? 30 : Number(m?.[3] ?? m?.[5] ?? 0)
  const day = dayOf(g?.day, now)
  const read = hours(Number(m?.[1]), g?.part, m?.[2] === ':').map((h) => (h % 24) * 60 + minutes)
  return (at) => read.includes((at - dayStart(at)) / MIN) && (day === undefined || day === null || dayStart(at) === day)
}

// ---------- 文の下ごしらえ ----------
const KANJI = '一二三四五六七八九'
const number = (s: string) => {
  const [tens, ones] = s.includes('十') ? s.split('十') : ['', s]
  const digit = (x: string | undefined) => KANJI.indexOf(x || '?') + 1
  return String((s.includes('十') ? digit(tens) || 1 : 0) * 10 + digit(ones))
}
/** 引用・コード・引用行を隠す（決まり 3）。隠した中身は、話題を戻す時にだけ使う。 */
function prepare(raw: string) {
  const hidden: string[] = []
  let text = raw
    .normalize('NFKC')
    .replace(/```[\s\S]*?(?:```|$)|`[^`\n]*`/g, '\n')
    .replace(/^[ \t]*>.*$/gm, '')
  const mask = (_: string, inner: string) => String.fromCodePoint(0xe000 + hidden.push(inner) - 1)
  for (let before = ''; before !== text && hidden.length < 1000; ) {
    before = text
    text = text.replace(/[「『“"]([^「」『』“”"]*)[」』”"]/g, mask)
  }
  text = text
    .replace(/[「『“]([\s\S]*)$/, mask)
    .replace(/[^\S\n]+/g, '')
    .replace(/[一二三四五六七八九十]{1,3}(?=時|分)/g, number)
  const restore = (s: string): string =>
    s.replace(/[\ue000-\uf8ff]/g, (c) => restore(hidden[(c.codePointAt(0) ?? 0) - 0xe000] ?? ''))
  return { text, restore }
}

// ---------- 言い方 ----------
const CALL = '(?:声[をも]?(?:かけ|掛け)|話しかけ|話し掛け)'
const POLITE =
  '(?:ください|下さい|ませんか|ますか|くれ(?:ると(?:助かる|うれしい|嬉しい|ありがたい)|る|ます|ない|ません)?|もらえ(?:ると(?:助かる|うれしい|嬉しい|ありがたい)|る|ます|ない|ません)?|いただけ(?:ます|ません)?|ほしい|欲しい|おいて|です|お願い|(?:いた)?します|よろしく|頼む|か|な|ね|よ|、)'
const REQUEST = new RegExp(`${CALL}(?:て${POLITE}*|[を、]?(?:お願い(?:できる|できます)?|頼む|よろしく)${POLITE}*)$`)
const ABOUT = '(?:のこと|の件|の話題|の話|について|の用事|の予定)'
const SELF = '(?:私|わたし|僕|ぼく|俺|おれ|自分|こちら|ご主人(?:様|さま))[にへ]'
const FILL = `(?:${SELF}|[一1][度回言]|ちょっと|軽く|また|[^、]{1,30}?${ABOUT}[でをにもは]?|[^、]{1,20}?(?:って|(?:だ|です)よ?と)|、)`
const AIM = new RegExp(
  `^(?<pre>.*?)(?<time>${bare(TIME_RE)})(?:頃|ごろ|くらい|ぐらい|ちょうど|きっかり)?(?:に|で|、|になったら)?(?<fill>${FILL}*)$`,
  'i',
)
const PERSON =
  '(?:さん|くん|君|ちゃん|様|さま|氏|先生|部長|課長|店長|店員|父|母|妻|夫|兄|姉|弟|妹|彼|彼女|子供|子ども|友達|友人|同僚|上司|みんな|皆|誰か)'
const TO_PERSON = new RegExp(`${PERSON}(?:には?|にも|へ|が|は)、?$`)
/** 時刻の代わりに言いそうな、決められない言葉。 */
const VAGUE = new RegExp(
  `(?:^|、|${ABOUT}[でをにもは]?|(?:あと|後)で|そのうち|から|ので|(?:前|後|まで|過ぎ|すぎ|よう|あと|時|とき|頃|ころ|うち|際|途中|合間|今|今度|週|曜|日)に|(?:時間|時刻|時|頃|ころ)に?(?:なっ|来|き)たら|(?:終わっ|着い|始まっ)たら|(?:${DAY_RE}|${PART_RE})(?:の(?:${PART_RE}))?[には]?)$`,
  'i',
)
const EXAMPLE = /例えば|たとえば|例[:)、]|例文|みたい[にな]|もし|仮に|(?:って|と)(?:言|頼|入力|送)/
const REWRITE =
  /訳して|翻訳|英語[にで]|日本語[にで]|要約|校正|添削|言い換え|書き換え|読み上げ|次の文|この文|という(?:文|発言|言葉|言い方|台詞|セリフ)/
const REMIND = /リマインド|リマインダ|通知(?:して|も|を)|知らせて|アラーム|タイマー/
const REPEAT = /毎[日朝晩夜週月回時]|平日|いつも|(?:おき|ごと)に/
const OTHER_DAY = /明日|あした|明後日|あさって|今週|来週|来月|\d月\d{1,2}日|[月火水木金土日]曜/
const AGAIN = /やっぱり?|やはり/

const NOUN =
  '(?:声かけ|声掛け|声を(?:かけ|掛け)る(?:の|時間|時刻|約束)|話しかけ(?:る(?:の|時間|時刻))?)(?:の(?:約束|時間|時刻|予定))?'
const END = '(?:ください|下さい|お願い|(?:いた)?します|です|いい|ね|よ|な|、)*$'
const CHANGE = new RegExp(
  `(?:(?<from>${bare(TIME_RE)})の)?${NOUN}(?:は|を|、)?(?:(?<old>${bare(TIME_RE)})から)?(?<to>${bare(TIME_RE)})(?:頃|ごろ)?[にへで](?:変更し?|変え|ずらし|し|直し|延期し?|遅らせ|早め|お願い)[てを]?${END}`,
  'i',
)
const CHANGE_WORD = new RegExp(`${NOUN}.*(?:変更|変え|ずらし|延期|遅らせ|早め)(?:し?て|したい|たい)?${END}`)
const CANCEL = new RegExp(
  `(?:(?<from>${bare(TIME_RE)})の)?${NOUN}(?:は|を|も)?(?:もう|全部|すべて|全て|一旦|いったん|やっぱり|、)*(?:やめ(?:て|たい|る|ます)?|取り?消(?:して|し|す)?|キャンセル(?:して|で|する)?|なし(?:で|にして)?|中止(?:して|で|に)?|いらない|要らない|不要|しなくて(?:いい|大丈夫|結構))${END}`,
  'i',
)
const DONT = new RegExp(`^(?<head>.*?)${CALL}(?:て(?:こ|来)?)?(?:ないで|なくて(?:も)?(?:いい|大丈夫|結構)?)${END}`)
/** 決まり 21: 試行そのものを止める言い方。 */
const STOP = new RegExp(
  `^(?:コハコ(?:さん|ちゃん)?|もう|やっぱり?|、)*(?:${NOUN}の?(?:お?試し|試行|機能|仕組み|テスト)(?:を|は)?(?:もう|今すぐ|、)*(?:止め|やめ|停止し?|終わり?(?:に(?:し|する)|っ)?|終了し?|中止し?)|${NOUN}(?:を|は)?(?:もう|今すぐ|、)*(?:止め|停止し?|ストップし?))(?:て|たい|よう)?${END}`,
)
/** 何をとは言わず、発言の全部がこれだけの時。 */
const BARE = new RegExp(
  `^(?:コハコ(?:さん|ちゃん)?|もう(?:いいから|いい)?|やっぱり?|ごめん(?:ね)?|ちょっと|今すぐ|それ(?:は|を)?|、)*(?:(?<stop>止めて|とめて|停止(?:して)?|ストップ(?:して)?)|(?:やめて|辞めて|中止(?:して)?))(?:おいて|ほしい|欲しい|くれる?)?${END}`,
)
const NEVER = new RegExp(`(?:もう|二度と).*${CALL}(?:て(?:こ|来)?)?ないで${END}`)
const ALL = /全部|すべて|全て|二度と|もう(?:声|話しかけ)/
const PROMISE_CANCEL = new RegExp(`約束.*(?:取り?消し?て?|キャンセル(?:して|で)?|なし(?:で|にして)?)${END}`)
/** 決まり 10。「財布を忘れて困った」を拾わないよう、言い切りの形だけ。 */
const REFUSE = [
  /今日は.{0,6}(?:ログ|記録).{0,3}(?:なし|無し|しない|不要|要らない|いらない)/,
  /(?:記録|ログ|メモ)(?:に|には|へ|から|は)?(?:し|残さ|載せ|書か|入れ|付け|つけ)(?:ない|なくて)/,
  /(?:残さ|保存し|覚え|メモら)(?:ないで|なくて(?:も)?(?:いい|良い|大丈夫|結構))/,
  new RegExp(`忘れて(?:ほしい|欲しい|くれ)?${END}`),
]

// ---------- 話題（決まり 14） ----------
const UNSAFE =
  /BOXP-?\d|承認|許可|:\/\/|[\w.+-]+@[\w-]+\.|(?<!\d)0\d{1,4}-?\d{1,4}-?\d{3,4}(?!\d)|パスワード|パスコード|暗証番号|口座番号|カード番号|マイナンバー|合言葉|シークレット|APIキー|秘密鍵|[A-Za-z0-9_+/=-]{24,}|\p{Cc}/iu
function topicOf(pre: string, fill: string, restore: (s: string) => string): string {
  const about = new RegExp(`([^、]{1,40})${ABOUT}`)
  const rest = pre
    .replace(new RegExp(`(?:${bare(TIME_RE)})(?:頃|ごろ)?(?:から|まで|に|は|の|、)?`, 'gi'), '')
    .replace(new RegExp(`^(?:${AGAIN.source}|、)*(?:(?:${DAY_RE})[はのに、]*)?`), '')
  const found =
    about.exec(fill)?.[1] ??
    /^(.{1,20}?)(?:だよ?|ですよ?)?(?:って|と)/.exec(fill)?.[1] ??
    about.exec(rest)?.[1] ??
    /([^、]{1,30}?)(?:が?ある(?:から|ので)|(?:だ|です)から|なので)、?$/.exec(rest)?.[1] ??
    ''
  const topic = restore(found)
    .replace(/[「」『』“”"\n]/g, '')
    .trim()
    .replace(/(?<=.)[はがを]$/, '')
  return UNSAFE.test(topic) || redactSecrets(topic) !== topic ? '' : [...topic].slice(0, TOPIC_MAX).join('')
}

// ---------- 読み分け ----------
type Ask = Extract<Heard, { kind: 'ask' }>
type Add = Extract<Heard, { kind: 'add' }>
const ask = (why: Why, known: Known = {}, topic = '', change = false, from?: Pick): Ask => ({
  kind: 'ask',
  why,
  known,
  topic,
  change,
  ...(from ? { from } : {}),
})

function request(line: string, text: string, now: number, restore: (s: string) => string): Ask | Add | undefined {
  const m = REQUEST.exec(line)
  if (!m || EXAMPLE.test(line)) return undefined
  const head = line.slice(0, m.index)
  if (TO_PERSON.test(head)) return undefined
  const g = AIM.exec(head)?.groups
  const pre = g?.pre ?? '',
    time = g?.time ?? '',
    fill = g?.fill ?? ''
  // 「15時に会議があるから田中の件で」のように、時刻が別の用事のものなら当てはめない。
  if (g && !/から|ので|けど|が?ある|行[くっ]/.test(fill)) {
    if (TO_PERSON.test(pre)) return undefined
    const topic = topicOf(pre, fill, restore)
    if (new RegExp(`(?:${bare(TIME_RE)})(?:頃|ごろ)?に?(?:と|や|か|から|も|、)$`, 'i').test(pre))
      return ask('many', {}, topic)
    if (/(?:に|には|が|へ|を)$/.test(pre) || /[^\d]:(?!\/\/)/.test(pre)) return ask('which-time', {}, topic)
    const t = read(time, now)
    const named = TIME.exec(time)?.groups
    if (named?.clock && !named.day && OTHER_DAY.test(text.replace(time, '')))
      return ask('day', { clock: named.clock, ...(named.part ? { part: named.part } : {}) }, topic)
    return 'at' in t ? { kind: 'add', at: t.at, topic, again: AGAIN.test(pre) } : ask(t.why, t.known, topic)
  }
  if (has(head) && !/[にへ]$/.test(head)) return ask('which-time', {}, topicOf(head, '', restore))
  if (!VAGUE.test(head)) return undefined
  const only = new RegExp(`(?<day>${DAY_RE})?の?(?<part>${PART_RE})?[には]?$`, 'i').exec(head)?.groups
  const known = { ...(only?.day ? { day: only.day } : {}), ...(only?.part ? { part: only.part } : {}) }
  return ask('no-time', known, topicOf(head, '', restore))
}

/** 本人の 1 つの発言を読み分ける。 */
export function hear(raw: string, now: number): Heard {
  const { text, restore } = prepare(raw)
  if (REWRITE.test(text)) return { kind: 'none' }
  const lines = text
    .split(/[。!?\n]/)
    .filter(Boolean)
    .map((l) => l.slice(-LONG))
  const asked = lines.flatMap((l) => request(l, text, now, restore) ?? [])
  if (REFUSE.some((r) => lines.some((l) => r.test(l)))) return { kind: 'refuse', asked: asked.length > 0 }
  for (const line of lines) {
    if (EXAMPLE.test(line)) continue
    if (STOP.test(line) || (NEVER.test(line) && !TO_PERSON.test(DONT.exec(line)?.groups?.head ?? '')))
      return { kind: 'stop' }
    const c = CANCEL.exec(line)
    const dont = DONT.exec(line)
    if (c || (dont && !TO_PERSON.test(dont.groups?.head ?? ''))) {
      const from = picker(c?.groups?.from ?? dont?.groups?.head?.match(TIMES)?.[0], now)
      return { kind: 'cancel', all: ALL.test(line), ...(from ? { from } : {}) }
    }
    const g = CHANGE.exec(line)?.groups
    if (g?.to) {
      const from = picker(g.from ?? g.old, now)
      const t = read(g.to, now)
      return 'at' in t ? { kind: 'change', at: t.at, ...(from ? { from } : {}) } : ask(t.why, t.known, '', true, from)
    }
    if (CHANGE_WORD.test(line)) return ask('no-time', {}, '', true)
  }
  const one = asked[0]
  const bareWord = BARE.exec(lines.join('、'))
  if (bareWord) return { kind: 'bare', stop: !!bareWord.groups?.stop }
  if (!one) return lines.some((l) => PROMISE_CANCEL.test(l)) ? { kind: 'maybe-cancel' } : { kind: 'none' }
  if (asked.length > 1) return ask('many')
  if (REPEAT.test(text)) return ask('repeat', {}, one.topic)
  if (REMIND.test(text)) {
    // 「15時にリマインドして、声もかけて」の時刻は 1 つだけなら、声かけを選ばれた時に使う。
    const times = text.match(TIMES) ?? []
    const t = one.kind === 'add' ? one : times.length === 1 ? read(times[0], now) : undefined
    return ask('reminder', t && 'at' in t ? { at: t.at } : one.kind === 'ask' ? one.known : {}, one.topic)
  }
  if (raw.length > LONG) return ask('long', {}, one.topic)
  return one
}

/** 「リマインダーと声かけのどちらか」への返事。 */
const BY_VOICE = new RegExp(`^(?:コハコの)?(?:声かけ|声掛け|声をかけ(?:る|て))(?:の?(?:ほう|方))?[でがに]?${END}`)
const ANSWER = new RegExp(
  `^(?:じゃあ?|では|それなら|やっぱり?|はい|うん|えっと|、)*(?:(?<rel>${bare(REL_RE)})|(?:(?<day>${DAY_RE})[のは、]?)?(?:(?<part>${PART_RE})の?)?(?<clock>${CLOCK_RE})?)(?:頃|ごろ|くらい|ぐらい)?[にでが]?(?:${CALL}て)?(?:お願い|(?:いた)?します|いい|です|だ|ね|よ|かな|して|ください|、)*$`,
  'i',
)
/** 確認への返事。時刻（や日・午前午後）だけの発言なら、分かっている部分と合わせて読む。undefined は返事ではない。 */
export function answer(raw: string, known: Known, now: number): Time | undefined {
  const { text } = prepare(raw)
  if (BY_VOICE.test(text.replace(/[。!?\n]+/g, '、'))) {
    if (known.at === undefined) return resolve(known, now)
    return known.at > now ? { at: known.at } : { why: 'past', known: {} }
  }
  const g = ANSWER.exec(text.replace(/[。!?\n]+/g, '、'))?.groups
  if (!g || !(g.rel || g.day || g.part || g.clock)) return undefined
  if (g.rel) return read(g.rel, now)
  // 新しい時刻を言われたら、前の午前・午後は引き継がない。
  const part = g.part ?? (g.clock ? undefined : known.part)
  return resolve({ day: g.day ?? known.day, part, clock: g.clock ?? known.clock }, now)
}

// ---------- コハコの返答（決まり 21） ----------
/** 「15時に」のように、声をかける時刻として言われた時刻。「15時からの」「15時の」は用事の時刻。 */
const AIMED = new RegExp(
  `(${bare(TIME_RE)})\\)?(?:頃|ごろ|くらい|ぐらい|ちょうど|きっかり)?(?=[にでとや、]|(?:${CALL})|$)`,
  'gi',
)
/** 返答の時刻と約束のずれを許す長さ。「30分後」は、返答を書くまでに過ぎた分だけずれる。 */
const SLACK = 5 * MIN
/** その行で約束している時刻。「15時と18時に」は両方、ほかの時刻が混ざる時は最後。 */
function aims(line: string): string[] {
  const all = [...line.matchAll(AIMED)]
  const last = all.at(-1)
  if (!last) return []
  const found = [last[1] ?? '']
  for (let i = all.length - 1; i > 0; i--) {
    const a = all[i - 1],
      b = all[i]
    if (!a || !b || !/^に?も?[と、や]+$/.test(line.slice(a.index + a[0].length, b.index))) break
    found.push(a[1] ?? '')
  }
  return found
}
/** 返答の時刻が、その約束の時刻を指しているか。言い方の幅は広めに取る（夜中の「今夜0時半」など）。 */
function points(time: string, at: number, now: number): boolean {
  const g = TIME.exec(time)?.groups
  if (!g) return false
  if (g.rh || g.rm) {
    const ahead = Number(g.rh ?? 0) * 60 + (g.rhalf ? 30 : Number(g.rhm ?? 0)) + Number(g.rm ?? 0)
    return Math.abs(at - now - ahead * MIN) <= SLACK
  }
  const m = g.clock === '正午' ? ['', '12'] : /^(\d+)(?:(:)(\d+)|時(?:(半)|(\d+)分)?)$/.exec(g.clock ?? '')
  const h = Number(m?.[1])
  const read = hours(h, g.part, m?.[2] === ':')
  const minutes = (m?.[4] ? 30 : Number(m?.[3] ?? m?.[5] ?? 0)) - Number(g.before ?? 0)
  const day = dayOf(g.day, now)
  const start = dayStart(at)
  return (
    (read.length ? read : [h, h + 12]).some(
      (x) => (((x * 60 + minutes) % 1440) + 1440) % 1440 === (at - start) / MIN,
    ) &&
    (day === undefined || day === null || start === day || (start === day + DAY && at - start < 2 * HOUR))
  )
}
const PROMISE =
  /(?:声[をも]?(?:お)?(?:かけ|掛け)(?:し|いたし)?|お声(?:が|か)け(?:し|いたし)|話しかけ)(?:ます|に(?:来|き|参り|まいり|伺い|うかがい)ます|ておきます)(?!か|ん|せん|と(?:言|い|お|.*(?:ません|ない))|ので、?(?:いつ|何時))/
/** 「言ってもらえれば」のような条件つきの説明は約束ではない。「15時になったら」は時刻なので条件と見ない。 */
const CONDITION = /れば|たら|なら|場合|とき|時(?:は|に)は?、?(?:いつでも|教え)|いつでも|ことも|例えば|たとえば/
const promised = (line: string) =>
  PROMISE.test(line) &&
  !CONDITION.test(line.replace(/(?:時間|時刻|時|分|頃|ころ)に?なったら/g, '')) &&
  !TO_PERSON.test(line.slice(0, line.search(PROMISE)))
const linesOf = (reply: string) => prepare(reply).text.split(/[。!?\n]/)
/** コハコの返答が、本人に声をかけると約束しているか。引用・コードの中は見ない。 */
export const promises = (reply: string): boolean => linesOf(reply).some(promised)
/** 約束しているのに、それに当たる登録（ats）が無いか。時刻を言っていなければ、登録が 1 件も無い時だけ。 */
export function unkept(reply: string, ats: number[], now: number): boolean {
  let before: string[] = []
  return linesOf(reply).some((line) => {
    const here = aims(line.slice(0, promised(line) ? line.search(PROMISE) : undefined))
    const times = here.length ? here : /その(?:時|とき|頃|ころ)/.test(line) ? before : []
    if (here.length) before = here
    if (!promised(line)) return false
    return times.length ? times.some((t) => !ats.some((at) => points(t, at, now))) : !ats.length
  })
}
