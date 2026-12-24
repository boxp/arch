/**
 * BOXP-1403: VRChat の OSC から、許可した接触 1 種（真偽）だけを読む（仕様 vault Projects/kohako-home/vrchat-room-spec.md「接触の信号」）。
 * ほかの宛名と値は種類だけを返し、呼び出し側にも渡さない。
 */
const TARGET = '/avatar/parameters/KohakoRoomTouch'
const CHATTER_MS = 500
const STUCK_MS = 10_000

export type Kind = 'T' | 'F' | 'change' | 'wrongtype' | 'other' | 'broken'

/** 0 で終わり 4 の倍数に詰めた文字列と、その次の位置。 */
function oscString(b: Buffer, pos: number, end: number): [string, number] | null {
  const zero = b.indexOf(0, pos)
  if (zero < 0 || zero >= end) return null
  const next = pos + 4 * (Math.floor((zero - pos) / 4) + 1)
  return next > end ? null : [b.toString('latin1', pos, zero), next]
}

export function parseOsc(b: Buffer, pos = 0, end = b.length, depth = 0): Kind[] {
  const address = oscString(b, pos, end)
  if (!address) return ['broken']
  if (address[0] === '#bundle') {
    let p = address[1] + 8
    if (depth >= 4 || p > end) return ['broken']
    const out: Kind[] = []
    while (p < end) {
      const size = p + 4 <= end ? b.readInt32BE(p) : 0
      p += 4
      if (size <= 0 || p + size > end) return [...out, 'broken']
      out.push(...parseOsc(b, p, p + size, depth + 1))
      p += size
    }
    return out
  }
  const types = address[0].startsWith('/') ? oscString(b, address[1], end) : null
  if (!types?.[0].startsWith(',')) return ['broken']
  if (address[0] === '/avatar/change') return ['change']
  if (address[0] !== TARGET) return ['other']
  return [types[0] === ',T' ? 'T' : types[0] === ',F' ? 'F' : 'wrongtype']
}

/** 重複・境目の震え・「離れた」の欠落をならして、接触を数える。 */
export class TouchSignal {
  state: 'unknown' | 'on' | 'off' = 'unknown'
  touches = 0
  lastTouchAt: number | undefined
  private onAt = 0

  /** 数えた接触なら true。 */
  input(kind: Kind, now: number): boolean {
    if (this.state === 'on' && now - this.onAt >= STUCK_MS) this.state = 'unknown'
    if (kind === 'change') this.state = 'unknown'
    else if (kind === 'F') this.state = 'off'
    else if (kind === 'T' && this.state !== 'on') {
      this.state = 'on'
      this.onAt = now
      if (this.lastTouchAt !== undefined && now - this.lastTouchAt < CHATTER_MS) return false
      this.touches++
      this.lastTouchAt = now
      return true
    }
    return false
  }
}
