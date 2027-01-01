/**
 * BOXP-1568: 頼まれた時刻の声かけを、家の画面が受け取る口（仕様 vault Projects/kohako-home-koekake/spec.md 決まり 11・12）。
 * 家の画面（principal owner）だけ。眼鏡・Even・登録した端末は app.ts 側の許可一覧で 403。
 */
import type { IncomingMessage } from 'node:http'
import { isRecord } from '../untrusted.js'
import type { Koekake } from './koekake.js'

const BODY_MAX = 1024
export const isKoekakeRoute = (route: string) => route === 'koekake' || route.startsWith('koekake/')

export async function handleKoekake(
  req: IncomingMessage,
  route: string,
  principal: string,
  koekake: Koekake | undefined,
  json: (status: number, data: unknown) => void,
) {
  // 検証用の画面には、本人の約束の有無も見せない。
  if (principal === 'verifier' && req.method === 'GET' && route === 'koekake') return json(200, { ready: null })
  if (principal !== 'owner') return json(403, { error: 'forbidden' })
  if (req.method === 'GET' && route === 'koekake') return json(200, { ready: koekake?.peek() ?? null })
  if (req.method !== 'POST' || !(route === 'koekake/claim' || route === 'koekake/confirm'))
    return json(404, { error: 'not_found' })
  if (!koekake) return json(503, { error: 'koekake_disabled' })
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
  if (!isRecord(x) || typeof x.id !== 'string') return json(400, { error: 'invalid' })
  return route === 'koekake/claim'
    ? json(200, { koekake: await koekake.claim(x.id) })
    : json(200, { ok: await koekake.confirm(x.id) })
}
