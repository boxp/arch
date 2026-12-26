// BOXP-1441: Mermaid の文を図（SVG の文字列）にする。画面の HTML には触れない。
import mermaid from 'mermaid'

mermaid.initialize({ securityLevel: 'strict' })

export type DiagramRequest = { id: number; source: string; width: number }
export type DiagramReply = { id: number; svg?: string; width?: number; height?: number }

/** 狭い幅向けの並べ方の目安（px）。 */
const NARROW = 360

self.onmessage = async (event: MessageEvent<DiagramRequest>) => {
  const { id, source, width } = event.data
  const reply = (data: DiagramReply) => self.postMessage(data)
  try {
    const wide = await mermaid.render(`np-diagram-${id}`, source)
    const narrow =
      wide.width > width
        ? await mermaid.render(`np-diagram-${id}`, source, { availableWidth: NARROW }).catch(() => wide)
        : wide
    // 本文の幅に収めた時に字が大きい（元の幅が狭い）方を出す。
    const best = narrow.width < wide.width ? narrow : wide
    reply({ id, svg: best.svg, width: best.width, height: best.height })
  } catch {
    reply({ id })
  }
}
