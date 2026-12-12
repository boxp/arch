/**
 * BOXP-1207: 長いプレビュー（ノートのプレビュー・盤の票の欄）の先頭・末尾へ移るボタン。
 * 現行仕様: vault Projects/kohako-home/note-preview-spec.md「先頭・末尾へ移るボタン（BOXP-1207）」（J1〜J7）と
 * kanban-board-spec.md の同名の節。判定は DOM に触らない関数にし、面へ付ける部分も両方の面で同じ部品を使う。
 * 押しても履歴・URL・BFF・端末の保存には触らない（J6）。
 */

export type JumpDir = 'end' | 'start'

/** J1・J2: 出すか（本文が見える高さの 2 倍以上）と向き（真ん中より上なら末尾へ）。 */
export function jumpView(top: number, scrollHeight: number, clientHeight: number): JumpDir | null {
  const max = scrollHeight - clientHeight
  if (clientHeight <= 0 || max < clientHeight) return null
  return top < max / 2 ? 'end' : 'start'
}

/** J3: 押した後の送り位置。 */
export function jumpTarget(dir: JumpDir, scrollHeight: number, clientHeight: number): number {
  return dir === 'end' ? Math.max(0, scrollHeight - clientHeight) : 0
}

/** 見え方の文字（PC は 1 行、スマホは矢印と 2 字の 2 行、読み上げ名）。 */
export function jumpLabel(dir: JumpDir): { text: string; short: [string, string]; aria: string } {
  return dir === 'end'
    ? { text: '↓ 末尾へ', short: ['↓', '末尾'], aria: '末尾へ移動' }
    : { text: '↑ 先頭へ', short: ['↑', '先頭'], aria: '先頭へ移動' }
}

/** J4: 末尾へを押してから合わせ直す長さ。 */
export const FOLLOW_MS = 2000

/** J4: 「合わせない／合わせ直す（押してから 2 秒未満）」の 2 状態。 */
export class EndFollow {
  private until: number | null = null
  /** 押すたびに前の合わせ直しをやめ、末尾へなら押した時から数え直す。 */
  press(dir: JumpDir, now: number) {
    this.until = dir === 'end' ? now + FOLLOW_MS : null
  }
  /** 本人が触った・本文が入れ替わった・面が閉じた。 */
  stop() {
    this.until = null
  }
  shouldRealign(now: number): boolean {
    if (this.until === null) return false
    if (now < this.until) return true
    this.until = null
    return false
  }
}

/** 送る所 scroller とその兄弟のボタン button を結ぶ。ボタンの中身はここで作る。 */
export function attachJumpEnds(scroller: HTMLElement, button: HTMLButtonElement, now: () => number = Date.now) {
  const follow = new EndFollow()
  const arrow = document.createElement('span'),
    word = document.createElement('span'),
    he = document.createElement('span')
  arrow.className = 'je-a'
  arrow.setAttribute('aria-hidden', 'true')
  word.className = 'je-t'
  he.className = 'je-he'
  he.textContent = 'へ'
  button.replaceChildren(arrow, word)
  let dir: JumpDir | null = null
  // .je-on で足した本文の下の余白の高さ。出すかの判定（J1）は足す前の本文の高さで見る（足した余白で居残らない）。
  let extra = 0
  function measureExtra() {
    if (!scroller.classList.contains('je-on')) return 0
    const top = scroller.scrollTop
    const on = scroller.scrollHeight
    scroller.classList.remove('je-on')
    const off = scroller.scrollHeight
    scroller.classList.add('je-on')
    scroller.scrollTop = top
    return Math.max(0, on - off)
  }
  /** measure: 中身や大きさが変わったかもしれない時だけ余白を測り直す（送っただけなら前の値を使う）。 */
  function view(measure: boolean) {
    if (measure) extra = measureExtra()
    const sh = scroller.scrollHeight,
      h = scroller.clientHeight
    if (!jumpView(0, sh - extra, h)) return null
    return jumpView(scroller.scrollTop, sh, h)
  }

  function update(measure = true) {
    const next = view(measure)
    if (next === dir) return
    dir = next
    button.hidden = !next
    // 出している間だけ本文の下の余白を広げる（CSS の .je-on）。
    scroller.classList.toggle('je-on', !!next)
    extra = measureExtra()
    if (!next) return
    const l = jumpLabel(next)
    arrow.textContent = l.short[0]
    word.replaceChildren(l.short[1], he)
    button.setAttribute('aria-label', l.aria)
    button.title = l.aria
  }
  function realign() {
    if (follow.shouldRealign(now()))
      scroller.scrollTop = jumpTarget('end', scroller.scrollHeight, scroller.clientHeight)
    update()
  }
  // J5: 送った時・送る所や中身の大きさが変わった時（中身の要素を見る。送る所の高さは中身が伸びても変わらない）。
  const ro = typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(realign)
  const watchChildren = () => {
    if (!ro) return
    ro.disconnect()
    ro.observe(scroller)
    for (const c of Array.from(scroller.children)) ro.observe(c)
  }
  watchChildren()
  new MutationObserver(() => {
    // 本文が入れ替わった（描き直し・別のノートや票・閉じた）: 合わせ直しをやめ、新しい本文で J1・J2 を最初から見る。
    follow.stop()
    watchChildren()
    update()
  }).observe(scroller, { childList: true })
  scroller.addEventListener('scroll', () => update(false), { passive: true })
  for (const t of ['wheel', 'touchstart', 'pointerdown', 'keydown'])
    scroller.addEventListener(t, () => follow.stop(), { passive: true })
  button.addEventListener('click', () => {
    const d = view(true)
    if (!d) return
    follow.press(d, now())
    scroller.scrollTop = jumpTarget(d, scroller.scrollHeight, scroller.clientHeight)
    update()
  })
  update()
  return {
    update,
    /** 面が閉じた時。 */
    reset() {
      follow.stop()
      update()
    },
  }
}
