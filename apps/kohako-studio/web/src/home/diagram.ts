import type { DiagramReply, DiagramRequest } from './diagram.worker'
import type { MediaLoader } from './notemedia'

/**
 * BOXP-1441: Mermaid のコードを図にする。描くのは Worker の中、本文に置くのは画像（SVG の中のスクリプト・リンク・
 * 外部の参照はブラウザーが動かさない）。元の文はコードのまま残し、コメントの位置と指紋を変えない。
 */
const TIMEOUT_MS = 20000

/** 画像として置けるよう、幅と高さを決めた SVG にする。 */
export function sizedSvg(svg: string, width: number, height: number): string {
  return svg.replace(/^<svg\b[^>]*>/, (tag) =>
    tag.replace(/\s(?:width|height)="[^"]*"/g, '').replace(/^<svg/, `<svg width="${width}" height="${height}"`),
  )
}

export function drawDiagrams(body: HTMLElement, media: MediaLoader, signal: AbortSignal) {
  const blocks = Array.from(body.querySelectorAll<HTMLPreElement>('pre.np-diagram'))
  if (!blocks.length) return
  const waiting = new Map<number, (reply: DiagramReply) => void>()
  let worker: Worker | undefined
  const stop = () => {
    worker?.terminate()
    worker = undefined
    for (const [id, done] of waiting) done({ id })
    waiting.clear()
  }
  signal.addEventListener('abort', stop, { once: true })
  const render = (request: DiagramRequest) =>
    new Promise<DiagramReply>((resolve) => {
      if (!worker) {
        worker = new Worker(new URL('./diagram.worker.ts', import.meta.url), { type: 'module' })
        worker.onmessage = (event: MessageEvent<DiagramReply>) => waiting.get(event.data.id)?.(event.data)
        worker.onerror = stop
      }
      const timer = window.setTimeout(stop, TIMEOUT_MS)
      waiting.set(request.id, (reply) => {
        window.clearTimeout(timer)
        waiting.delete(request.id)
        resolve(reply)
      })
      worker.postMessage(request)
    })
  blocks.forEach((pre, id) => {
    media.near(pre, async () => {
      const code = pre.querySelector('code')
      if (!code || signal.aborted) return
      const reply = await render({ id, source: code.textContent ?? '', width: pre.clientWidth || 360 })
      if (signal.aborted) return
      const tools = document.createElement('div')
      tools.className = 'np-diagram-tools'
      const fail = () => {
        pre.classList.remove('drawn')
        const notice = document.createElement('span')
        notice.className = 'np-media-error'
        notice.textContent = '図を描けませんでした（Mermaid の書き方を確認してください）'
        tools.replaceChildren(notice)
      }
      pre.after(tools)
      if (!reply.svg || !reply.width || !reply.height) return fail()
      const url = URL.createObjectURL(
        new Blob([sizedSvg(reply.svg, reply.width, reply.height)], { type: 'image/svg+xml' }),
      )
      signal.addEventListener('abort', () => URL.revokeObjectURL(url), { once: true })
      const image = document.createElement('img')
      image.alt = '図（元の文は「元の文を見る」で読めます）'
      image.width = reply.width
      image.height = reply.height
      image.addEventListener('error', () => {
        image.remove()
        fail()
      })
      image.src = url
      pre.prepend(image)
      pre.classList.add('drawn')
      const toggle = (name: string, on: string, off: string) => {
        const button = document.createElement('button')
        button.type = 'button'
        button.className = 'secondary'
        button.textContent = on
        button.setAttribute('aria-pressed', 'false')
        button.addEventListener('click', () => {
          const pressed = pre.classList.toggle(name)
          button.textContent = pressed ? off : on
          button.setAttribute('aria-pressed', String(pressed))
        })
        return button
      }
      // 本文の幅にそのまま収まる図は、大きくしても変わらない。
      if (reply.width > pre.clientWidth) tools.append(toggle('large', '図を大きく', '幅に収める'))
      tools.append(toggle('source', '元の文を見る', '元の文を隠す'))
    })
  })
}
