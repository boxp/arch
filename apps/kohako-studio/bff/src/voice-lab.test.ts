// 期待値は現行仕様 Projects/kohako-home/voice-lab-1322-spec.md「本人限定の試聴ページ（TD-01）」の表から（BOXP-1322）。
import { afterEach, beforeEach, expect, it } from 'vitest'
import { createHash, generateKeyPairSync, sign } from 'node:crypto'
import { mkdir, mkdtemp, readdir, rm, writeFile } from 'node:fs/promises'
import { createServer, request, type Server } from 'node:http'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createApp } from './app.js'
import { createAuth } from './auth.js'
import { readConfig } from './config.js'
import { createVoiceLab } from './voice-lab.js'

const page = Buffer.from(`<!doctype html>${'声'.repeat(200_000)}`)
const other = Buffer.from('<!doctype html>違う内容')
const sha = (b: Buffer) => createHash('sha256').update(b).digest('hex')
const { privateKey, publicKey } = generateKeyPairSync('rsa', { modulusLength: 2048 })
const jwt = (email: string) => {
  const part = (v: unknown) => Buffer.from(JSON.stringify(v)).toString('base64url')
  const body = `${part({ alg: 'RS256', kid: 'k' })}.${part({ iss: 'https://access.example.test', aud: 'abc', email, exp: Date.now() / 1000 + 60 })}`
  return `${body}.${sign('RSA-SHA256', Buffer.from(body), privateKey).toString('base64url')}`
}
const owner = { 'cf-access-jwt-assertion': jwt('owner@example.test') }
const verifier = { authorization: 'Bearer verifier' }

let dir: string
let servers: Server[]
beforeEach(async () => {
  dir = await mkdtemp(join(tmpdir(), 'voice-lab-'))
  servers = []
})
afterEach(async () => {
  for (const s of servers) s.close()
  await rm(dir, { recursive: true, force: true })
})
const start = async (expected: string | undefined, as?: 'notifier' | 'g2' | 'evenai' | 'telop' | 'talk') => {
  const authenticate = createAuth({
    jwks: { getKey: async () => publicKey.export({ format: 'jwk' }) },
    issuer: 'https://access.example.test',
    audience: 'abc',
    ownerEmails: ['owner@example.test'],
    verifierEnabled: true,
    verifierUsername: 'sa',
    now: Date.now,
    review: async (token: string) => ({
      status: { authenticated: token === 'verifier', user: { username: 'sa' }, audiences: ['kohako-bff-verifier'] },
    }),
  })
  const server = createServer(
    createApp({
      authenticate: as ? async () => as : authenticate,
      g2Mode: 'write',
      voiceLab: await createVoiceLab(dir, expected),
      voiceG: await createVoiceLab(dir, sha(page), 'voice-g'),
    }),
  )
  servers.push(server)
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
  const a = server.address()
  if (!a || typeof a === 'string') throw Error('no address')
  return { port: a.port, url: `http://127.0.0.1:${a.port}/kohako/api/v1/voice-lab` }
}
const put = (url: string, body: Buffer, headers: Record<string, string> = verifier) =>
  fetch(url, { method: 'PUT', headers, body: new Uint8Array(body) })
const files = () => readdir(join(dir, 'voice-lab')).catch(() => [])

it('一致する内容を検証用が置くと、本人と検証用が全体を受け取り、共有キャッシュに残さない', async () => {
  const { url } = await start(sha(page))
  expect((await fetch(url, { headers: owner })).status).toBe(404)
  expect((await put(url, page)).status).toBe(201)
  for (const headers of [owner, verifier]) {
    const r = await fetch(url, { headers })
    expect(r.status).toBe(200)
    expect(r.headers.get('content-type')).toBe('text/html; charset=utf-8')
    expect(r.headers.get('cache-control')).toBe('private, no-store, no-transform')
    expect(r.headers.get('content-security-policy')).toContain("default-src 'none'")
    expect(r.headers.get('content-security-policy')).not.toContain('connect-src')
    expect(sha(Buffer.from(await r.arrayBuffer()))).toBe(sha(page))
  }
})
it('証明なし・不正な証明・本人でない証明は 401 で、中身を返さない', async () => {
  const { url } = await start(sha(page))
  await put(url, page)
  for (const headers of [
    {},
    { 'cf-access-jwt-assertion': 'bad' },
    { 'cf-access-jwt-assertion': jwt('other@example.test') },
    { authorization: 'Bearer wrong' },
  ] as Record<string, string>[]) {
    const r = await fetch(url, { headers })
    expect(r.status).toBe(401)
    expect(await r.text()).not.toContain('声')
    expect((await put(url, page, headers)).status).toBe(401)
  }
})
it.each(['notifier', 'g2', 'evenai', 'telop', 'talk'] as const)('%s は見ることも置くこともできない', async (as) => {
  await put((await start(sha(page))).url, page)
  const { url } = await start(sha(page), as)
  expect((await fetch(url)).status).toBe(403)
  expect((await put(url, page)).status).toBe(403)
})
it('違う内容は断り、前の内容を変えず、書きかけを残さない', async () => {
  const { url } = await start(sha(page))
  expect((await put(url, other)).status).toBe(400)
  expect(await files()).toEqual([])
  await put(url, page)
  expect((await put(url, page.subarray(0, 1000))).status).toBe(400)
  expect(await files()).toHaveLength(1)
  expect(sha(Buffer.from(await (await fetch(url, { headers: owner })).arrayBuffer()))).toBe(sha(page))
})
it('送信が途中で切れても書きかけを残さない', async () => {
  const { port, url } = await start(sha(page))
  await new Promise<void>((resolve) => {
    const r = request({
      port,
      path: new URL(url).pathname,
      method: 'PUT',
      headers: { ...verifier, 'content-length': page.length },
    })
    r.on('error', () => {})
    r.on('close', () => resolve())
    r.write(page.subarray(0, 100_000), () => setTimeout(() => r.destroy(), 50))
  })
  await expect.poll(files).toEqual([])
  expect((await fetch(url, { headers: owner })).status).toBe(404)
})
it.each([
  [{ 'content-length': String(64 * 1024 * 1024 + 1) }, 413],
  [{ 'transfer-encoding': 'chunked' }, 411],
])('大きすぎる・長さの無い PUT は何も書かない %o', async (headers, status) => {
  const { port, url } = await start(sha(page))
  const got = await new Promise<number | undefined>((resolve, reject) => {
    const r = request(
      { port, path: new URL(url).pathname, method: 'PUT', headers: { ...verifier, ...headers } },
      (res) => {
        resolve(res.statusCode)
        r.destroy()
      },
    )
    r.on('error', reject)
    r.write('x')
  })
  expect(got).toBe(status)
  expect(await files()).toEqual([])
})
it('本人は置けず、ほかの method は 405', async () => {
  const { url } = await start(sha(page))
  expect((await put(url, page, owner)).status).toBe(403)
  for (const method of ['POST', 'DELETE']) expect((await fetch(url, { method, headers: owner })).status).toBe(405)
})
it('設定が無ければ本人も検証用も 404 で、起動時に保存済みのファイルを消す', async () => {
  await put((await start(sha(page))).url, page)
  expect(await files()).toHaveLength(1)
  const { url } = await start(undefined)
  expect(await files()).toEqual([])
  expect((await fetch(url, { headers: owner })).status).toBe(404)
  expect((await put(url, page)).status).toBe(404)
})
it('配る版を変えて起動すると、前の版と書きかけを消す', async () => {
  await mkdir(join(dir, 'voice-lab'))
  await writeFile(join(dir, 'voice-lab', 'left.tmp'), 'x')
  await put((await start(sha(page))).url, page)
  const { url } = await start(sha(other))
  expect(await files()).toEqual([])
  expect((await fetch(url, { headers: owner })).status).toBe(404)
})
it('設定は小文字 64 桁の SHA-256 だけを受け付ける', () => {
  expect(readConfig({}).voiceLabSha256).toBeUndefined()
  expect(readConfig({ KOHAKO_DATA_DIR: '/data', KOHAKO_VOICE_LAB_SHA256: sha(page) }).voiceLabSha256).toBe(sha(page))
  for (const bad of ['x', sha(page).toUpperCase(), '../../etc/passwd'])
    expect(() => readConfig({ KOHAKO_DATA_DIR: '/data', KOHAKO_VOICE_LAB_SHA256: bad })).toThrow('invalid voice lab')
  expect(() => readConfig({ KOHAKO_VOICE_LAB_SHA256: sha(page) })).toThrow('invalid voice lab')
})

// BOXP-1348: tts-trial-voice-spec.md の配信例。実際の重みは使わない。
it('試聴が無効でも G は独立して配信し、本人の書込と別版を拒む', async () => {
  const lab = (await start(undefined)).url
  const url = lab.replace('voice-lab', 'voice-g')
  expect((await fetch(url, { headers: owner })).status).toBe(404)
  expect((await put(url, page, owner)).status).toBe(403)
  expect((await put(url, page)).status).toBe(201)
  expect((await put(url, other)).status).toBe(400)
  expect((await fetch(lab, { headers: owner })).status).toBe(404)
  for (const headers of [owner, verifier]) {
    const r = await fetch(url, { headers })
    expect(r.status).toBe(200)
    expect(r.headers.get('content-type')).toBe('application/octet-stream')
    expect(r.headers.get('cache-control')).toBe('private, no-store, no-transform')
    expect(sha(Buffer.from(await r.arrayBuffer()))).toBe(sha(page))
  }
  expect((await fetch(url)).status).toBe(401)
  expect((await fetch(url, { headers: { 'cf-access-jwt-assertion': jwt('other@example.test') } })).status).toBe(401)
})
it.each(['notifier', 'g2', 'evenai', 'telop', 'talk'] as const)('%s に G は配信しない', async (as) => {
  const url = (await start(undefined, as)).url.replace('voice-lab', 'voice-g')
  expect((await fetch(url)).status).toBe(403)
  expect((await put(url, page)).status).toBe(403)
})
