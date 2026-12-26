// Cloudflare Access の端末用ログイン（cloudflared の token/transfer.go・encrypt.go）の受け渡しだけを写した模擬。
import { createRequire } from 'node:module'
const require = createRequire(new URL('../../../docker/codex-workspace/kohako-cui/src/', import.meta.url))
const nacl = require('tweetnacl')

export const ORIGIN = 'https://kohako-home.example'
export const STORE = 'https://store.example/'
export const AUD = 'ab'.repeat(32)
const part = (o) => Buffer.from(JSON.stringify(o)).toString('base64url')
export const jwt = (claims) => `${part({ alg: 'RS256' })}.${part(claims)}.c2ln`

/** 本人が approve(url, claims) を呼ぶまで、証明の受け渡し口は 404 を返す。 */
export function createFakeAccess({ now, origin = ORIGIN, store = STORE, aud = AUD }) {
  const boxes = new Map()
  const access = {
    calls: [], down: 0, issued: [],
    approve(url, claims = {}) {
      const key = new URL(url).searchParams.get('token')
      const token = jwt({ aud: [aud], exp: Math.floor(now() / 1000) + 86_400, ...claims })
      const pair = nacl.box.keyPair(), nonce = nacl.randomBytes(24)
      const plain = Buffer.from(JSON.stringify({ app_token: token, org_token: 'ORG-SECRET' }))
      const sealed = nacl.box(plain, nonce, new Uint8Array(Buffer.from(key, 'base64url')), pair.secretKey)
      boxes.set(key, { body: Buffer.concat([nonce, sealed]).toString('base64'), key: Buffer.from(pair.publicKey).toString('base64url') + '=' })
      access.issued.push(token)
      return token
    },
    fetch: async (url, init = {}) => {
      access.calls.push(url)
      if (access.down > 0) {
        access.down--
        throw new TypeError('fetch failed')
      }
      const u = new URL(url)
      const redirect = (location) => new Response('', { status: 302, headers: { location, date: new Date(now()).toUTCString() } })
      if (url.startsWith(`${store}transfer/`)) {
        const key = decodeURIComponent(u.pathname.split('/transfer/')[1])
        const box = boxes.get(key)
        boxes.delete(key)
        return box ? new Response(box.body, { headers: { 'service-public-key': box.key } }) : new Response('jwt not found', { status: 404 })
      }
      if (u.pathname === '/cdn-cgi/access/cli') return redirect(`${origin}/?aud=${aud}&token=${encodeURIComponent(u.searchParams.get('token'))}&isCLI=true&send_org_token=true`)
      if (!access.issued.includes(new Headers(init.headers).get('cf-access-token'))) return redirect(`https://team.cloudflareaccess.com/cdn-cgi/access/login/x?kid=${aud}&meta=m`)
      return new Response('{}', { status: 200 })
    },
  }
  return access
}
