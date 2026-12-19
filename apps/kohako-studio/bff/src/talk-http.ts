/**
 * BOXP-1326: 家のコハコが自分から話しかける試行の口（仕様 vault Projects/kohako-home-proactive-talk/spec.md）。
 * - 中継（principal talk）: 材料を取りに来る・判定を返す。ほかの身元は使えず、中継もこの 2 つ以外は使えない。
 * - 家の画面（principal owner）: 出せる話があるかを見る・1 回だけ受け取る・待った後に出す直前に確かめる・止める。眼鏡・Even は app.ts の許可一覧で 403。
 */
import type { IncomingMessage } from 'node:http'
import type { Talk } from './talk.js'
import { isRecord } from './untrusted.js'

type Json = (status: number, data: unknown) => void
const BODY_MAX = 16_384
const RELAY = ['talk/material', 'talk/decision']
const HOME = ['talk/claim', 'talk/confirm', 'talk/stop']
export const isTalkRoute = (route: string) => route === 'talk' || route.startsWith('talk/')

export async function handleTalk(
  req: IncomingMessage,
  route: string,
  principal: string,
  talk: Talk | undefined,
  json: Json,
) {
  const relay = RELAY.includes(route)
  if (principal === 'talk' ? !relay : relay || (principal !== 'owner' && principal !== 'verifier'))
    return json(403, { error: 'forbidden' })
  if (req.method === 'GET' && route === 'talk') {
    // 検証用の画面には本人の話を見せない（有無も渡さない）。
    return json(200, { ready: principal === 'owner' ? (talk?.peek() ?? null) : null })
  }
  if (principal === 'verifier') return json(403, { error: 'forbidden' })
  if (req.method !== 'POST' || !(relay || HOME.includes(route))) return json(404, { error: 'not_found' })
  if (!talk) return json(503, { error: 'talk_disabled' })
  if (!/^application\/json(?:;|$)/i.test(req.headers['content-type'] ?? '')) return json(415, { error: 'content_type' })
  const chunks: Buffer[] = []
  let size = 0
  for await (const chunk of req) {
    const b = Buffer.from(chunk)
    size += b.length
    if (size > BODY_MAX) return json(413, { error: 'too_large' })
    chunks.push(b)
  }
  let x: unknown
  try {
    x = JSON.parse(Buffer.concat(chunks).toString())
  } catch {
    return json(400, { error: 'invalid' })
  }
  if (!isRecord(x)) return json(400, { error: 'invalid' })
  if (route === 'talk/material') return json(200, await talk.material())
  if (route === 'talk/decision') {
    const r = await talk.decide(x)
    return json(r.status, r.body)
  }
  if (route === 'talk/claim') return json(200, { talk: await talk.claim(x.id) })
  if (route === 'talk/confirm') return json(200, { ok: await talk.confirm(x.id) })
  await talk.stop()
  return json(200, { status: 'ok' })
}
