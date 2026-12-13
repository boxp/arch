/** BOXP-1236: 列の幅を変えても、本文の同じ位置を読み続ける。 */
export const wideLabel = (wide: boolean) => (wide ? '元に戻す' : '広げる')
export const positionAfterResize = (top: number, height: number, fraction: number, offset: number, max: number) =>
  Math.max(0, Math.min(max, top + height * fraction - offset))

export function attachPreviewWide(
  button: HTMLButtonElement,
  panel: HTMLElement,
  body: HTMLElement,
  className: string,
  initial = false,
  onChange?: (wide: boolean) => void,
) {
  const set = (wide: boolean) => {
    panel.classList.toggle(className, wide)
    button.textContent = wideLabel(wide)
    button.title = wideLabel(wide)
  }
  set(initial)
  button.addEventListener('click', () => {
    const bounds = body.getBoundingClientRect()
    // 先頭に見える段落や PDF のページ枠を基準にする。余白ならそのすぐ下を探す。
    // canvas は再描画時に交換されるため、常に残る親の枠を使う。
    const x = bounds.left + body.clientWidth / 2
    let anchor: Element | undefined
    for (const delta of [1, 8, 16, 32]) {
      anchor = body.ownerDocument
        .elementsFromPoint(x, bounds.top + delta)
        .find(
          (el) =>
            body.contains(el) &&
            el.matches('section[data-index] > div,p,li,h1,h2,h3,h4,h5,h6,pre,tr,img,textarea,summary'),
        )
      if (anchor) break
    }
    const rect = anchor?.getBoundingClientRect()
    const fraction = rect?.height ? Math.max(0, (bounds.top - rect.top) / rect.height) : 0
    const anchorOffset = rect ? Math.max(0, rect.top - bounds.top) : 0
    const oldMax = body.scrollHeight - body.clientHeight
    const wasEnd = oldMax > 0 && oldMax - body.scrollTop <= 1
    const oldTop = body.scrollTop
    const wide = !panel.classList.contains(className)
    set(wide)
    onChange?.(wide)
    const max = Math.max(0, body.scrollHeight - body.clientHeight)
    if (oldTop <= 0) body.scrollTop = 0
    else if (wasEnd) body.scrollTop = max
    else if (anchor) {
      const after = anchor.getBoundingClientRect()
      body.scrollTop = positionAfterResize(
        body.scrollTop + after.top - body.getBoundingClientRect().top,
        after.height,
        fraction,
        anchorOffset,
        max,
      )
    } else body.scrollTop = Math.min(oldTop, max)
  })
}
