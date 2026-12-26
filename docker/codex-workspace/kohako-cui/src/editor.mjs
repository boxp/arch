// 入力欄。文字の列とカーソルだけを持つ（送信の判断はしない）。
import { charWidth, sanitize } from './text.mjs'

export function createEditor() {
  let chars = [], at = 0
  /** 表示行に分ける。各行は [開始, 終了)。送る本文は変えず、表示だけを置き換える。 */
  const rows = (cols) => {
    const out = []
    let start = 0, used = 0
    for (let i = 0; i < chars.length; i++) {
      if (chars[i] === '\n') {
        out.push([start, i])
        start = i + 1
        used = 0
        continue
      }
      const w = shownWidth(chars[i])
      if (used + w > cols) {
        out.push([start, i])
        start = i
        used = 0
      }
      used += w
    }
    out.push([start, chars.length])
    return out
  }
  const shown = (ch) => sanitize(ch)
  const shownWidth = (ch) => [...shown(ch)].reduce((n, c) => n + charWidth(c), 0)
  const rowOf = (rs) => {
    for (let i = rs.length - 1; i >= 0; i--) if (at >= rs[i][0]) return i
    return 0
  }
  const colOf = (from, to) => chars.slice(from, to).reduce((n, c) => n + shownWidth(c), 0)
  return {
    get text() {
      return chars.join('')
    },
    set text(v) {
      chars = [...v]
      at = chars.length
    },
    insert(text) {
      const add = [...text]
      chars = [...chars.slice(0, at), ...add, ...chars.slice(at)]
      at += add.length
    },
    backspace() {
      if (at > 0) chars.splice(--at, 1)
    },
    delete() {
      chars.splice(at, 1)
    },
    left() {
      if (at > 0) at--
    },
    right() {
      if (at < chars.length) at++
    },
    home() {
      while (at > 0 && chars[at - 1] !== '\n') at--
    },
    end() {
      while (at < chars.length && chars[at] !== '\n') at++
    },
    killToEnd() {
      let end = at
      while (end < chars.length && chars[end] !== '\n') end++
      chars.splice(at, end - at)
    },
    killToStart() {
      const end = at
      this.home()
      chars.splice(at, end - at)
    },
    /** 上下へ 1 行。動けなければ false（呼び出し側が会話のスクロールに使う）。 */
    vertical(step, cols) {
      const rs = rows(cols), r = rowOf(rs), next = rs[r + step]
      if (!next) return false
      const want = colOf(rs[r][0], at)
      let i = next[0], used = 0
      while (i < next[1] && used + shownWidth(chars[i]) <= want) used += shownWidth(chars[i++])
      at = i
      return true
    },
    view(cols) {
      const rs = rows(cols), r = rowOf(rs)
      return {
        lines: rs.map(([a, b]) => chars.slice(a, b).map(shown).join('')),
        row: r,
        col: colOf(rs[r][0], at),
      }
    },
  }
}
