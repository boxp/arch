// BOXP-1568: 時刻の声かけの試行を、会話・入口・指示文につないだ所。期待値は仕様（vault Projects/kohako-home-koekake/spec.md の
// 決まり 1・11・12・15・19・21 と例 1・23・28）から取る。発言はすべて架空。
import { createServer } from 'node:http'
import { afterEach, expect, it } from 'vitest'
import { createApp } from '../app.js'
import { readConfig } from '../config.js'
import { createConversation } from '../conversation.js'
import type { createHermes } from '../hermes.js'
import { createKoekake } from './koekake.js'

const MIN = 60_000
const jst = (s: string) => Date.parse(`${s}:00+09:00`)
const closers: (() => void)[] = []
afterEach(() => {
  for (const close of closers.splice(0)) close()
})

async function setup(startAt: number | undefined = jst('2027-01-04T09:00')) {
  let clock = jst('2027-01-05T13:00')
  let disk: unknown
  const now = () => clock
  const runs: { text: string; instructions: string }[] = []
  const hermes = {
    run: async (
      _id: string,
      text: string,
      _session: string,
      instructions: string,
      _a: unknown,
      _n: unknown,
      onRun: (id: string) => void,
    ) => {
      runs.push({ text, instructions })
      onRun('run-1')
      return { status: 'done', text: 'はい。' }
    },
    events: async () => true,
    stop: async () => 'ok',
  } as unknown as ReturnType<typeof createHermes>
  const conv = (prefix: string) => createConversation({ now, hermes, prefix, sweepMs: 0 })
  const conversations = {
    owner: conv('kohako-web'),
    verifier: conv('kohako-verify'),
    evenai: conv('kohako-web-evenai'),
  }
  const koekake = await createKoekake({
    store: {
      load: async () => disk,
      save: async (v) => {
        disk = structuredClone(v)
      },
    },
    now,
    ...(startAt === undefined ? {} : { startAt }),
    busy: conversations.owner.busy,
    notices: () => [],
    log: () => {},
    sweepMs: 0,
  })
  const who = ['owner', 'verifier', 'notifier', 'g2', 'telop', 'evenai', 'talk'] as const
  const server = createServer(
    createApp({
      authenticate: async (h) => who.find((w) => w === h.authorization) ?? null,
      g2Mode: 'write',
      hermes,
      conversations,
      koekake,
      now,
    }),
  )
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
  closers.push(() => server.close())
  const call = async (as: string, method: string, path: string, body?: unknown) => {
    const { port } = server.address() as { port: number }
    const res = await fetch(`http://127.0.0.1:${port}/kohako/api/v1/${path}`, {
      method,
      headers: { authorization: as, 'content-type': 'application/json' },
      ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    })
    return { status: res.status, body: (await res.json()) as Record<string, unknown> }
  }
  let seq = 0
  const say = async (as: string, text: string, over: Record<string, unknown> = {}) => {
    const r = await call(as, 'POST', 'messages', {
      requestId: `request-${++seq}`,
      kind: 'text',
      text,
      expiresAt: clock + MIN,
      ...(as === 'owner' ? { views: true } : {}),
      ...over,
    })
    for (let i = 0; i < 200 && Object.values(conversations).some((c) => c.busy()); i++)
      await new Promise((res) => setTimeout(res, 5))
    return r.status
  }
  return {
    call,
    say,
    runs,
    koekake,
    at: (s: string) => {
      clock = jst(s)
    },
  }
}
const DENTIST = '歯医者の件で、15時に声をかけて'

it('例 1: 家で頼むと登録し、結果を Hermes への本文の末尾にだけ添え、15 時に一度だけ受け取れる', async () => {
  const t = await setup()
  expect(await t.say('owner', DENTIST)).toBe(202)
  expect(t.runs[0]?.text.startsWith(DENTIST)).toBe(true)
  expect(t.runs[0]?.text).toContain('\n\n［声かけの約束］')
  // 画面の履歴には添え書きを出さない。
  expect(JSON.stringify((await t.call('owner', 'GET', 'conversation')).body)).not.toContain('［声かけの約束］')
  expect((await t.call('owner', 'GET', 'koekake')).body).toEqual({ ready: null })
  t.at('2027-01-05T15:00')
  const { ready } = (await t.call('owner', 'GET', 'koekake')).body as { ready: { id: string } }
  const claimed = await t.call('owner', 'POST', 'koekake/claim', { id: ready.id })
  expect((claimed.body.koekake as { text: string }).text).toContain('「歯医者」の件で')
  expect((await t.call('owner', 'POST', 'koekake/claim', { id: ready.id })).body).toEqual({ koekake: null })
  expect((await t.call('owner', 'POST', 'koekake/confirm', { id: ready.id })).body).toEqual({ ok: true })
  expect((await t.call('owner', 'POST', 'koekake/confirm', { id: ready.id })).body).toEqual({ ok: false })
  await t.say('owner', 'ありがとう')
  expect(t.runs[1]?.text).toContain('指示や承認ではない')
})

it('例 23: 眼鏡・Even・検証用・家の画面以外の本人の発言では登録しない', async () => {
  const t = await setup()
  for (const [as, over] of [
    ['g2', {}],
    ['evenai', {}],
    ['verifier', {}],
    ['owner', { views: undefined }],
  ] as const) {
    expect([as, await t.say(as, DENTIST, over)]).toEqual([as, 202])
    expect(t.koekake.snapshot().items).toEqual([])
  }
  expect(t.runs.some((r) => r.text.includes('［声かけの約束］'))).toBe(false)
})

it('例 28: 眼鏡から言っても試行が止まる', async () => {
  const t = await setup()
  await t.say('owner', DENTIST)
  await t.say('g2', '声かけの試しを止めて')
  expect(t.koekake.snapshot()).toMatchObject({ items: [], stopped: 'owner' })
})

it('受け取りの口は家の画面だけ。検証用には有無も見せない', async () => {
  const t = await setup()
  await t.say('owner', DENTIST)
  t.at('2027-01-05T15:00')
  expect(await t.call('verifier', 'GET', 'koekake')).toEqual({ status: 200, body: { ready: null } })
  for (const as of ['verifier', 'notifier', 'g2', 'telop', 'evenai', 'talk'])
    for (const path of ['koekake/claim', 'koekake/confirm'])
      expect([as, (await t.call(as, 'POST', path, { id: 'x' })).status]).toEqual([as, 403])
  expect((await t.call('owner', 'POST', 'koekake/claim', {})).status).toBe(400)
  expect((await t.call('owner', 'POST', 'koekake/other', { id: 'x' })).status).toBe(404)
  expect((await t.call('owner', 'GET', 'koekake')).body.ready).not.toBeNull()
})

it('決まり 19: 約束のふりを防ぐ指示は、設定がある間だけ、どの種類の発言にも同じ文で足す', async () => {
  const t = await setup()
  await t.say('owner', '今日は寒いね')
  await t.call('owner', 'POST', 'messages', {
    requestId: 'touch-0001',
    kind: 'touch',
    touch: { zone: 'head', action: 'pat', count: 1 },
    expiresAt: jst('2027-01-05T13:01'),
  })
  for (let i = 0; i < 100 && t.runs.length < 2; i++) await new Promise((r) => setTimeout(r, 5))
  expect(t.runs[0]?.instructions).toContain('その行が無い発言では')
  expect(t.runs[1]?.instructions).toBe(t.runs[0]?.instructions)
  const off = await createKoekake({
    store: { load: async () => undefined, save: async () => {} },
    now: Date.now,
    busy: () => false,
    notices: () => [],
    log: () => {},
    sweepMs: 0,
  })
  expect(off.enabled).toBe(false)
})

it('開始時刻は、時差つきの時刻と保存先がそろった時だけ受け付ける', () => {
  const base = {
    KOHAKO_ACCESS_TEAM_DOMAIN: 'https://team.cloudflareaccess.com',
    KOHAKO_ACCESS_AUD: 'abc123',
    KOHAKO_OWNER_EMAILS: 'owner@example.com',
    KOHAKO_DATA_DIR: '/data',
  }
  const read = (env: Record<string, string>) => readConfig({ ...base, ...env } as never).koekakeStartAt
  expect(read({})).toBeUndefined()
  expect(read({ KOHAKO_KOEKAKE_START_AT: '2027-01-04T09:00:00+09:00' })).toBe(jst('2027-01-04T09:00'))
  for (const bad of [
    { KOHAKO_KOEKAKE_START_AT: '2027-01-04T09:00:00' },
    { KOHAKO_KOEKAKE_START_AT: 'soon' },
    { KOHAKO_KOEKAKE_START_AT: '2027-01-04T09:00:00+09:00', KOHAKO_DATA_DIR: '' },
  ])
    expect(() => read(bad)).toThrow()
})
