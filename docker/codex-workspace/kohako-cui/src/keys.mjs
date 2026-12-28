// 端末から届いたバイト列を操作に分ける。
import { StringDecoder } from 'node:string_decoder'

const SEQ = {
  '[A': 'up', '[B': 'down', '[C': 'right', '[D': 'left', OA: 'up', OB: 'down', OC: 'right', OD: 'left',
  '[5~': 'pageup', '[6~': 'pagedown', '[H': 'home', '[F': 'end', '[1~': 'home', '[4~': 'end', '[3~': 'delete',
}
const PASTE_END = '\x1b[201~'

/** feed(bytes) は {text} か {key} の列を返す。貼り付けの改行は送信にしない。 */
export function createKeys() {
  const utf8 = new StringDecoder('utf8')
  let rest = '', pasting = false
  const parse = (flush) => {
    const out = []
    let text = ''
    const push = (key) => {
      if (text) out.push({ text })
      text = ''
      if (key) out.push({ key })
    }
    while (rest) {
      if (pasting) {
        const end = rest.indexOf(PASTE_END)
        // 終わりの印の途中までが届いている時は、その分を残して待つ。
        let keep = 0
        if (end < 0) for (let n = 1; n < PASTE_END.length; n++) if (rest.endsWith(PASTE_END.slice(0, n))) keep = n
        const body = end < 0 ? rest.slice(0, rest.length - keep) : rest.slice(0, end)
        // biome-ignore lint/suspicious/noControlCharactersInRegex: 貼り付けから端末の制御文字を除く
        text += body.replace(/\r\n?/g, '\n').replace(/[\x00-\x09\x0b-\x1f\x7f]/g, (c) => (c === '\t' ? '  ' : ''))
        rest = end < 0 ? rest.slice(rest.length - keep) : rest.slice(end + PASTE_END.length)
        if (end < 0) break
        pasting = false
        continue
      }
      const c = rest[0]
      if (c === '\x1b') {
        // biome-ignore lint/suspicious/noControlCharactersInRegex: ESC で始まる列を読む
        const m = /^\x1b(\[[0-9;?]*[A-Za-z~]|O[A-Za-z])/.exec(rest)
        if (m) {
          rest = rest.slice(m[0].length)
          if (m[1] === '[200~') pasting = true
          else push(SEQ[m[1]])
          continue
        }
        // biome-ignore lint/suspicious/noControlCharactersInRegex: 列の途中かを見る
        if (!flush && /^\x1b(\[[0-9;?]*|O)?$/.test(rest)) break
        rest = rest.slice(1)
        push('escape')
        continue
      }
      rest = rest.slice(1)
      const code = c.charCodeAt(0)
      if (c === '\r') push('enter')
      else if (c === '\n') push('newline')
      else if (c === '\t') push('tab')
      else if (code === 0x7f || code === 8) push('backspace')
      else if (code < 0x20) push(code ? `ctrl-${String.fromCharCode(code + 96)}` : undefined)
      else text += c
    }
    push()
    return out
  }
  return {
    feed: (bytes) => {
      rest += utf8.write(bytes)
      return parse(false)
    },
    /** ESC だけが届いて続きが来ない時に呼ぶ。 */
    flush: () => (pasting ? [] : parse(true)),
    get waiting() {
      return rest !== '' && !pasting
    },
  }
}
