// 画面に出す文字の幅・折り返し・置き換え。IS01 の字体は CP932 の範囲だけなので、出せない文字はここで置き換える。

const cp932 = new Set()
{
  const decoder = new TextDecoder('shift_jis')
  for (let hi = 0x81; hi <= 0xfc; hi++) {
    if (hi > 0x9f && hi < 0xe0) continue
    for (let lo = 0x40; lo <= 0xfc; lo++) {
      if (lo === 0x7f) continue
      const s = decoder.decode(Uint8Array.of(hi, lo))
      const cp = s.codePointAt(0)
      if (s.length === 1 && cp !== 0xfffd && !(cp >= 0xe000 && cp <= 0xf8ff)) cp932.add(s)
    }
  }
  for (let cp = 0xff61; cp <= 0xff9f; cp++) cp932.add(String.fromCodePoint(cp))
}

const REPLACE = new Map(
  Object.entries({
    '〜': '～', '−': '－', '—': '―', '–': '-', '‐': '-', '‑': '-', '‖': '∥', '•': '・', '‣': '・',
    '✅': '○', '✔': '○', '✓': '○', '❌': '×', '✖': '×', '⚠': '▲', '\u00a0': ' ', '\u3000': '\u3000',
  }),
)

// 広い字体のある端末（PC など）では、絵文字なども置き換えずに出す。
let wide = false
export const useWideFont = (on) => {
  wide = on
}

/** 端末を操作する文字を消し、字体に無い文字を置き換える。返り値に制御文字は改行しか残らない。 */
export function sanitize(text) {
  let out = ''
  for (const ch of String(text).replace(/\r\n?/g, '\n').replace(/\t/g, '  ').normalize('NFC')) {
    const cp = ch.codePointAt(0)
    if (ch === '\n' || (cp >= 0x20 && cp < 0x7f)) out += ch
    else if (!wide && REPLACE.has(ch)) out += REPLACE.get(ch)
    else if (/[\p{Cc}\p{Cf}\p{Mn}\p{Me}\p{Cs}]/u.test(ch) || (cp >= 0x1f3fb && cp <= 0x1f3ff)) continue
    else if (wide || cp932.has(ch)) out += ch
    else {
      const base = ch.normalize('NFKD').replace(/\p{M}/gu, '')
      out += /^[\x20-\x7e]+$/.test(base) ? base : charWidth(ch) === 2 ? '〓' : '?'
    }
  }
  return out
}

/** 端末での桁数。曖昧な幅の文字は tmux と同じ 1 桁。 */
export function charWidth(ch) {
  const c = ch.codePointAt(0)
  return (c >= 0x1100 && c <= 0x115f) || (c >= 0x2e80 && c <= 0x303e) || (c >= 0x3041 && c <= 0xa4cf) ||
    (c >= 0xac00 && c <= 0xd7a3) || (c >= 0xf900 && c <= 0xfaff) || (c >= 0xfe30 && c <= 0xfe6f) ||
    (c >= 0xff01 && c <= 0xff60) || (c >= 0xffe0 && c <= 0xffe6) || (c >= 0x20000 && c <= 0x3fffd) ||
    /\p{Emoji_Presentation}/u.test(ch)
    ? 2
    : 1
}

export function width(text) {
  let n = 0
  for (const ch of text) n += charWidth(ch)
  return n
}

/** 桁数で折り返す。全角を行の境目で割らない。 */
export function wrap(text, cols) {
  const lines = []
  for (const line of text.split('\n')) {
    let cur = '', used = 0
    for (const ch of line) {
      const w = charWidth(ch)
      if (used + w > cols) {
        lines.push(cur)
        cur = ''
        used = 0
      }
      cur += ch
      used += w
    }
    lines.push(cur)
  }
  return lines
}

export function clip(text, cols) {
  let out = '', used = 0
  for (const ch of text) {
    const w = charWidth(ch)
    if (used + w > cols) break
    out += ch
    used += w
  }
  return out
}
