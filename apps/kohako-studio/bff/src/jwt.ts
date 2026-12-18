import { createPublicKey, verify } from 'node:crypto'
import type { JwksProvider } from './jwks.js'
export type JwtResult =
  | { ok: true; email: string; exp: number }
  | { ok: false; reason: 'malformed' | 'algorithm' | 'key' | 'signature' | 'claims' | 'owner' }
type Checked = { ok: true; claims: Record<string, unknown> } | Extract<JwtResult, { ok: false }>
/** Access の JWT の署名・発行元・audience・期限を確かめて claims を返す（誰かの判定は呼ぶ側）。 */
async function checkAccessJwt(
  token: string,
  { jwks, issuer, audience, now }: { jwks: JwksProvider; issuer: string; audience: string; now: () => number },
): Promise<Checked> {
  const bad = (reason: Extract<JwtResult, { ok: false }>['reason']) => ({ ok: false as const, reason })
  if (token.length > 8192) return bad('malformed')
  const parts = token.split('.')
  if (parts.length !== 3 || parts.some((x) => !x || !/^[A-Za-z0-9_-]+$/.test(x))) return bad('malformed')
  try {
    const header = JSON.parse(Buffer.from(parts[0], 'base64url').toString())
    const claims = JSON.parse(Buffer.from(parts[1], 'base64url').toString())
    if (header?.alg !== 'RS256') return bad('algorithm')
    if (typeof header.kid !== 'string' || !header.kid) return bad('key')
    const jwk = await jwks.getKey(header.kid)
    if (jwk?.kty !== 'RSA') return bad('key')
    if (
      !verify(
        'RSA-SHA256',
        Buffer.from(`${parts[0]}.${parts[1]}`),
        createPublicKey({ key: jwk, format: 'jwk' }),
        Buffer.from(parts[2], 'base64url'),
      )
    )
      return bad('signature')
    const current = now() / 1000
    if (
      !claims ||
      typeof claims !== 'object' ||
      claims.iss !== issuer ||
      !(claims.aud === audience || (Array.isArray(claims.aud) && claims.aud.includes(audience))) ||
      typeof claims.exp !== 'number' ||
      !Number.isFinite(claims.exp) ||
      current >= claims.exp ||
      (claims.nbf !== undefined &&
        (typeof claims.nbf !== 'number' || !Number.isFinite(claims.nbf) || claims.nbf > current + 60)) ||
      (claims.iat !== undefined &&
        (typeof claims.iat !== 'number' || !Number.isFinite(claims.iat) || claims.iat > current + 60))
    )
      return bad('claims')
    return { ok: true, claims }
  } catch {
    return bad('malformed')
  }
}
export async function verifyAccessJwt(
  token: string,
  o: { jwks: JwksProvider; issuer: string; audience: string; ownerEmails: string[]; now: () => number },
): Promise<JwtResult> {
  const r = await checkAccessJwt(token, o)
  if (!r.ok) return r
  const { email, exp } = r.claims
  if (typeof email !== 'string' || !o.ownerEmails.includes(email.toLowerCase())) return { ok: false, reason: 'owner' }
  return { ok: true, email: email.toLowerCase(), exp: exp as number }
}
/**
 * BOXP-1304: Access の service token で通った要求の JWT（端末用）。`common_name` が設定の client id と一致する時だけ通す。
 * 本人の JWT（email つき）は通さない。
 */
export async function verifyAccessServiceJwt(
  token: string,
  o: { jwks: JwksProvider; issuer: string; audience: string; clientId: string; now: () => number },
): Promise<boolean> {
  if (!o.clientId) return false
  const r = await checkAccessJwt(token, o)
  return r.ok && r.claims.common_name === o.clientId && r.claims.email === undefined
}
