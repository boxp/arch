// Cloudflare Access の端末用ログイン（cloudflared の token/transfer.go・encrypt.go）の受け渡しだけを写した模擬。
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
const require = createRequire(new URL('../../../docker/codex-workspace/kohako-cui/src/', import.meta.url))
const nacl = require('tweetnacl')

export const ORIGIN = 'https://kohako-home.example'
const ORIGIN_REAL = 'https://kohako-home.b0xp.io'
export const STORE = 'https://store.example/'
export const AUD = 'ab'.repeat(32)
/** 家の案内口（/kohako/cli）は、本物の nginx.conf に書かれた決まりをそのまま読んで使う。 */
const conf = readFileSync(new URL('../../../apps/kohako-studio/nginx.conf', import.meta.url), 'utf8')
export function cliGate(url) {
  const block = /location = \/kohako\/cli \{([\s\S]*?)\n    \}/.exec(conf)?.[1] ?? ''
  const args = Object.fromEntries(new URL(url).search.slice(1).split('&').map((p) => p.split('=')))
  const rules = [...block.matchAll(/if \(\$arg_(\w+) !~ "(.+?)"\) \{ return 400; \}/g)]
  const target = /return 302 "(.+?)";/.exec(block)?.[1]
  if (!target || rules.length !== 2 || rules.some(([, name, re]) => !new RegExp(re).test(args[name] ?? ''))) return null
  return target.replace(/\$arg_(\w)/g, (_, name) => args[name])
}
const part = (o) => Buffer.from(JSON.stringify(o)).toString('base64url')
export const jwt = (claims) => `${part({ alg: 'RS256' })}.${part(claims)}.c2ln`

/** 本人が approve(url, claims) を呼ぶまで、証明の受け渡し口は 404 を返す。 */
export function createFakeAccess({ now, origin = ORIGIN, store = STORE, aud = AUD }) {
  const boxes = new Map()
  const access = {
    calls: [], down: 0, broken: false, issued: [],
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
    /** ブラウザで開く。signedIn は家にログイン済みか。証明が渡れば 'transferred'、普通の家が開くだけなら 'home'。 */
    browse(url, { signedIn = true, claims } = {}) {
      let u = new URL(url)
      for (let i = 0; i < 5; i++) {
        if (u.origin !== origin) return 'outside'
        if (u.pathname === '/cdn-cgi/access/cli') {
          // 本物は redirect_url が家のもので無いと 400（2026-12-26 に確認）。
          const q = u.searchParams, raw = q.get('redirect_url') ?? '', back = URL.canParse?.(raw) === false ? null : new URL(raw)
          if (back?.origin !== origin && back?.origin !== ORIGIN_REAL) return 'invalid'
          if (q.get('aud') !== aud || q.get('edge_token_transfer') !== 'true' || q.get('send_org_token') !== 'true') return 'invalid'
          if (back.searchParams.get('token') !== q.get('token') || back.searchParams.get('aud') !== aud) return 'invalid'
          if (signedIn) {
            access.approve(u.href, claims)
            return 'transferred'
          }
          u = new URL(`/?aud=${aud}&token=${encodeURIComponent(q.get('token'))}&isCLI=true&send_org_token=true`, origin)
        } else if (!signedIn) signedIn = true // 本人ログインを通すと、元の URL に戻る。
        else if (u.pathname === '/kohako/cli') {
          const next = cliGate(u.href)
          if (!next) return 'invalid'
          u = new URL(next, origin)
        } else return 'home'
      }
      return 'loop'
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
        if (access.broken) return new Response('AAAA', { headers: { 'service-public-key': 'AAAA' } })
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
