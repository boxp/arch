// URL を端末の文字で QR にする。▀▄█ で 1 桁に上下 2 目盛りを入れ、白地に黒で塗る（配色の設定に左右されない 256 色の番号）。
import qrcode from 'qrcode-generator'

const ON = '\x1b[0;38;5;16;48;5;231m', OFF = '\x1b[0m'
const SIDE = 4, TOP = 2

/** 桁数はどの行も同じ（目盛り + 8）。行数は (目盛り + 4) / 2 の切り上げ。 */
export function qrLines(text) {
  const qr = qrcode(0, 'L')
  qr.addData(text, 'Byte')
  qr.make()
  const n = qr.getModuleCount()
  const dark = (r, c) => r >= 0 && r < n && c >= 0 && c < n && qr.isDark(r, c)
  const lines = []
  for (let r = -TOP; r < n + TOP; r += 2) {
    let line = ''
    for (let c = -SIDE; c < n + SIDE; c++) line += dark(r, c) ? (dark(r + 1, c) ? '█' : '▀') : dark(r + 1, c) ? '▄' : ' '
    lines.push(ON + line + OFF)
  }
  return lines
}
