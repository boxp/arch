/// <reference types="vite/client" />
import * as pdfjs from 'pdfjs-dist/legacy/build/pdf.mjs'
import workerUrl from 'pdfjs-dist/legacy/build/pdf.worker.min.mjs?worker&url'

pdfjs.GlobalWorkerOptions.workerSrc = workerUrl

// Canvas のみ。リンク・フォーム・スクリプトを扱う viewer は作らない。
export async function drawPdf(
  bytes: ArrayBuffer,
  body: HTMLElement,
  toc: HTMLElement,
  toggle: HTMLButtonElement,
  signal: AbortSignal,
  fail: () => void,
) {
  if (signal.aborted) return
  const task = pdfjs.getDocument({
    data: new Uint8Array(bytes),
    useWorkerFetch: false,
    useWasm: false,
    enableXfa: false,
  })
  const visible = new Set<number>()
  const active = new Map<number, () => void>()
  const pages: HTMLElement[] = []
  let observer: IntersectionObserver | undefined, resize: ResizeObserver | undefined
  signal.addEventListener(
    'abort',
    () => {
      observer?.disconnect()
      resize?.disconnect()
      for (const cancel of active.values()) cancel()
      active.clear()
      void task.destroy()
    },
    { once: true },
  )
  const pdf = await task.promise
  if (signal.aborted) return
  const first = await pdf.getPage(1)
  if (signal.aborted) return
  const initial = first.getViewport({ scale: 1 })
  const list = document.createDocumentFragment()
  const buttons = document.createDocumentFragment()
  for (let i = 0; i < pdf.numPages; i++) {
    const section = document.createElement('section'),
      box = document.createElement('div'),
      label = document.createElement('p')
    label.textContent = `${i + 1} / ${pdf.numPages}`
    box.style.aspectRatio = `${initial.width} / ${initial.height}`
    section.dataset.index = String(i)
    section.append(label, box)
    pages.push(box)
    list.append(section)
    const li = document.createElement('li'),
      b = document.createElement('button')
    b.type = 'button'
    b.textContent = `${i + 1} ページ`
    b.onclick = () => {
      toc.hidden = true
      toggle.setAttribute('aria-expanded', 'false')
      body.scrollTop += section.getBoundingClientRect().top - body.getBoundingClientRect().top
    }
    li.append(b)
    buttons.append(li)
  }
  body.replaceChildren(list)
  toc.replaceChildren(buttons)
  toggle.hidden = false

  function paint(i: number) {
    const box = pages[i]
    let cancelled = false,
      render: ReturnType<typeof first.render> | undefined
    const canvas = document.createElement('canvas')
    active.set(i, () => {
      cancelled = true
      render?.cancel()
      canvas.remove()
      canvas.width = canvas.height = 0
    })
    void pdf
      .getPage(i + 1)
      .then(async (page) => {
        if (cancelled) return
        const size = page.getViewport({ scale: 1 })
        box.style.aspectRatio = `${size.width} / ${size.height}`
        const scale = Math.min(
          (box.clientWidth * Math.min(devicePixelRatio, 2)) / size.width,
          Math.sqrt(4000000 / (size.width * size.height)),
          8192 / Math.max(size.width, size.height),
        )
        const viewport = page.getViewport({ scale })
        canvas.width = Math.ceil(viewport.width)
        canvas.height = Math.ceil(viewport.height)
        canvas.style.cssText = 'display:block;width:100%;height:100%'
        canvas.setAttribute('aria-label', `${i + 1} ページ`)
        box.append(canvas)
        render = page.render({ canvas, viewport, annotationMode: pdfjs.AnnotationMode.DISABLE })
        await render.promise
        if (!cancelled) canvas.dataset.ready = 'true'
      })
      .catch(() => {
        if (!cancelled) fail()
      })
  }
  function update() {
    const wanted = new Set<number>()
    for (const n of visible) for (const i of [n - 1, n, n + 1]) if (pages[i]) wanted.add(i)
    for (const [i, cancel] of active)
      if (!wanted.has(i)) {
        cancel()
        active.delete(i)
      }
    for (const i of wanted) if (!active.has(i)) paint(i)
  }
  observer = new IntersectionObserver(
    (entries) => {
      if (signal.aborted) return
      for (const e of entries) {
        const i = Number((e.target as HTMLElement).dataset.index)
        if (e.isIntersecting) visible.add(i)
        else visible.delete(i)
      }
      update()
    },
    { root: body },
  )
  for (const section of body.children) observer.observe(section)
  const contentWidth = () => {
    const style = getComputedStyle(body)
    return body.clientWidth - Number.parseFloat(style.paddingLeft) - Number.parseFloat(style.paddingRight)
  }
  let width = contentWidth()
  resize = new ResizeObserver(() => {
    if (signal.aborted || width === contentWidth()) return
    width = contentWidth()
    for (const cancel of active.values()) cancel()
    active.clear()
    update()
  })
  resize.observe(body)
  // 選択したページ、または改版後に照合が必要な時だけ文字層を読む。
  return async (n: number) => {
    const page = await pdf.getPage(n)
    const view = page.getViewport({ scale: 1 })
    const { items } = await page.getTextContent()
    return items.flatMap((item) => {
      if (!('str' in item)) return []
      const [x, y] = view.convertToViewportPoint(item.transform[4], item.transform[5])
      return [{ text: item.str, x: x / view.width, y: y / view.height }]
    })
  }
}
