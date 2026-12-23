// BOXP-1388: chibi-asr を読み込み、届いた録音を順に読む Worker。モデルは家と同じサイトからだけ取り、chibi-runtime が
// サイズと SHA-256 を確かめてブラウザの Cache Storage に置く。録音と認識文は通信・保存・ログに出さない。
import { load } from 'chibi-runtime-asr/asr'
import { CHIBI_MODEL_BASE } from './chibi'
import type { AsrReply, AsrRequest } from './local-asr'

const scope = self as unknown as {
  location: { origin: string }
  onmessage: ((e: MessageEvent<AsrRequest>) => void) | null
  postMessage(message: AsrReply): void
}
type Recognizer = Awaited<ReturnType<typeof load>>
type Session = {
  pending: Int16Array[]
  finish: boolean
  /** 読み終えた発話。 */
  done: string
  shown: string
  listener?: ReturnType<Recognizer['listen']>
}
const sessions = new Map<number, Session>()
let recognizer: Recognizer | null = null,
  loading = false

function joined(list: Int16Array[]): Int16Array {
  const all = new Int16Array(list.reduce((n, c) => n + c.length, 0))
  let at = 0
  for (const c of list) {
    all.set(c, at)
    at += c.length
  }
  return all
}
type Heard = { utterances: { text: string }[]; partial?: string }
const textOf = (heard: Heard) => heard.utterances.map((u) => u.text).join('')

/** 届いている分をまとめて読む（遅い端末でも、たまった分を 1 回で読んで追いつく）。 */
function pump(id: number) {
  const s = sessions.get(id)
  if (!s || !recognizer) return
  try {
    s.listener ??= recognizer.listen()
    if (s.pending.length) {
      const heard = JSON.parse(s.listener.push(joined(s.pending.splice(0)))) as Heard
      s.done += textOf(heard)
      const text = s.done + (heard.partial ?? '')
      if (!s.finish && text !== s.shown) {
        s.shown = text
        scope.postMessage({ type: 'caption', id, text })
      }
    }
    if (!s.finish) return
    const started = performance.now(),
      text = s.done + textOf(JSON.parse(s.listener.finish()) as Heard)
    close(id)
    scope.postMessage({ type: 'final', id, text, ms: Math.round(performance.now() - started) })
  } catch {
    close(id)
    scope.postMessage({ type: 'failed', id })
  }
}
function close(id: number) {
  const s = sessions.get(id)
  sessions.delete(id)
  try {
    s?.listener?.free()
  } catch {
    // 認識の途中で壊れた時は、返せるものがない。
  }
}
/** 同じ順番待ちに並んだ録音の区切りを先に受け取ってから読む。 */
const scheduled = new Set<number>()
function schedule(id: number) {
  if (scheduled.has(id)) return
  scheduled.add(id)
  setTimeout(() => {
    scheduled.delete(id)
    pump(id)
  }, 0)
}
async function prepare() {
  if (recognizer || loading) return
  loading = true
  const started = performance.now(),
    loadMs = () => Math.round(performance.now() - started)
  try {
    recognizer = await load('chibi-asr', { base: new URL(CHIBI_MODEL_BASE, scope.location.origin).href })
    scope.postMessage({ type: 'ready', loadMs: loadMs() })
    for (const id of sessions.keys()) schedule(id)
  } catch {
    scope.postMessage({ type: 'loadFailed', loadMs: loadMs() })
  } finally {
    loading = false
  }
}
scope.onmessage = ({ data: m }) => {
  if (m.type === 'load') void prepare()
  else if (m.type === 'start') sessions.set(m.id, { pending: [], finish: false, done: '', shown: '' })
  else if (m.type === 'cancel') close(m.id)
  else {
    const s = sessions.get(m.id)
    if (!s) return
    if (m.type === 'push') s.pending.push(m.samples)
    else s.finish = true
    schedule(m.id)
  }
}
