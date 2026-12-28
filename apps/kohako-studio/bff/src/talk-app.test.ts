// BOXP-1326: 話しかけの試行を会話・入口につないだ所。期待値は仕様（vault Projects/kohako-home-proactive-talk/spec.md の
// 決まり 2〜4・11・13〜15 と例 1・3・11）から取る。
import { createServer } from 'node:http'
import { expect, it } from 'vitest'
import { createApp } from './app.js'
import { createAuth } from './auth.js'
import { readConfig } from './config.js'
import { createConversation } from './conversation.js'
import type { createHermes } from './hermes.js'
import { createTalk } from './talk.js'

const MIN = 60_000
const jst = (s: string) => Date.parse(`${s}:00+09:00`)
const START = jst('2026-12-20T09:00')

async function setup(startAt: number | undefined = START) {
  let clock = jst('2026-12-20T20:00')
  let disk: unknown
  const now = () => clock
  const runs: { text: string; session: string; model: unknown }[] = []
  const hermes = {
    run: async (
      _id: string,
      text: string,
      session: string,
      _i: string,
      _a: unknown,
      _n: unknown,
      onRun: (id: string) => void,
      _key: unknown,
      route: unknown,
    ) => {
      runs.push({ text, session, model: route })
      onRun('run-1')
      return { status: 'done', text: 'お大事になさってください。' }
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
  const talk = await createTalk({
    store: {
      load: async () => disk,
      save: async (v) => {
        disk = structuredClone(v)
      },
    },
    now,
    startAt,
    source: conversations.owner.talkSource,
    lastUse: () => conversations.owner.lastUse,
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
      talk,
      now,
    }),
  )
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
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
    // 返答まで終わるのを待つ。
    for (let i = 0; i < 200 && Object.values(conversations).some((c) => c.busy()); i++)
      await new Promise((res) => setTimeout(res, 5))
    return r.status
  }
  return {
    call,
    say,
    runs,
    at: (s: string) => {
      clock = jst(s)
    },
    disk: () => JSON.stringify(disk) ?? '',
    close: () => new Promise<void>((r) => server.close(() => r())),
  }
}
type T = Awaited<ReturnType<typeof setup>>
const user = async (t: T) => {
  const r = await t.call('talk', 'POST', 'talk/material', {})
  return r.body.judge as { id: string; user: string } | null
}
const answer = JSON.stringify({
  decision: 'talk',
  topic: '喉の調子',
  keywords: ['喉'],
  quote: '喉が痛い',
  message: 'ご主人さま、喉の調子はどうですか？',
})

it('例 1・3: 発言 → 判定 → 家が 1 回だけ受け取る → 短い返事に元の話しかけを添える（いつもの会話・モデルのまま）', async () => {
  const t = await setup()
  try {
    expect(await t.say('owner', '喉が痛い')).toBe(202)
    t.at('2026-12-21T10:00')
    const j = await user(t)
    expect(j?.user).toContain('喉が痛い')
    expect((await t.call('talk', 'POST', 'talk/decision', { id: j?.id, result: answer })).body).toEqual({
      outcome: 'talk',
    })
    t.at('2026-12-21T11:00')
    const { ready } = (await t.call('owner', 'GET', 'talk')).body as { ready: { id: string } }
    expect(ready).toEqual({ id: j?.id })
    expect((await t.call('owner', 'POST', 'talk/claim', ready)).body).toEqual({
      talk: { id: j?.id, text: 'ご主人さま、喉の調子はどうですか？' },
    })
    expect((await t.call('owner', 'POST', 'talk/claim', ready)).body).toEqual({ talk: null })
    expect((await t.call('owner', 'GET', 'talk')).body).toEqual({ ready: null })
    expect((await t.call('owner', 'POST', 'talk/confirm', ready)).body).toEqual({ ok: true })
    t.at('2026-12-21T11:10')
    await t.say('owner', 'まだちょっと')
    const sent = t.runs.at(-1)
    expect(sent?.text).toMatch(/^まだちょっと\n\n［家の話しかけ］.*コハコ自身の発言.*喉の調子はどうですか？$/)
    expect(sent?.session).toMatch(/^kohako-web-[a-z0-9]+$/)
    expect(sent?.model).toBeUndefined()
    // 履歴の本人の発言には混ぜない。話しかけも履歴（本人の会話）には入らない。
    const { items } = (await t.call('owner', 'GET', 'conversation/transcript')).body as { items: { text: string }[] }
    expect(items.map((i) => i.text)).toEqual(['喉が痛い', 'まだちょっと'])
    t.at('2026-12-21T11:20')
    await t.say('owner', 'ありがとう')
    expect(t.runs.at(-1)?.text).toBe('ありがとう')
  } finally {
    await t.close()
  }
})

it('例 11・決まり 3: 家の通常の発言のほか（眼鏡・Even・検証用・現場・なでる・家の画面でない送信）は材料に入らない', async () => {
  const t = await setup()
  try {
    expect(await t.say('g2', '眼鏡で喉が痛い')).toBe(202)
    expect(await t.say('evenai', 'Evenで喉が痛い')).toBe(202)
    expect(await t.say('verifier', '検証で喉が痛い')).toBe(202)
    expect(await t.say('owner', '画面なしで喉が痛い', { views: undefined })).toBe(202)
    expect(await t.say('owner', '', { kind: 'visit', text: undefined, views: undefined })).toBe(202)
    expect(
      await t.say('owner', '', {
        kind: 'touch',
        text: undefined,
        views: undefined,
        touch: { zone: 'head', action: 'pat', count: 1 },
      }),
    ).toBe(202)
    t.at('2026-12-21T10:00')
    expect((await t.call('talk', 'POST', 'talk/material', {})).body).toEqual({ judge: null, reason: 'empty' })
  } finally {
    await t.close()
  }
})

it('決まり 4: 眼鏡・Even から言った記録拒否でも、その日の家の発言は材料に入らない', async () => {
  for (const as of ['g2', 'evenai']) {
    const t = await setup()
    try {
      await t.say('owner', '喉が痛い')
      await t.say(as, '今日は記録なしで')
      t.at('2026-12-21T10:00')
      expect(await user(t)).toBeNull()
    } finally {
      await t.close()
    }
  }
})

it('検証用の発言では止まらず、本人の停止は効く（発言・ボタン）', async () => {
  const t = await setup()
  try {
    await t.say('owner', '喉が痛い')
    await t.say('verifier', 'もう話しかけないで')
    expect(t.disk()).not.toContain('"stopped":true')
    await t.say('owner', 'もう話しかけないで')
    expect(t.runs.at(-1)?.text).toContain('止めました')
    expect(t.disk()).toContain('"stopped":true')
    await t.say('owner', '話しかけを再開して')
    expect(t.disk()).toContain('"stopped":false')
    expect((await t.call('owner', 'POST', 'talk/stop', {})).status).toBe(200)
    expect(t.disk()).toContain('"stopped":true')
  } finally {
    await t.close()
  }
})

it('入口ごとの権限: 中継は材料と判定だけ、家は見る・受け取る・止めるだけ。ほかは 403', async () => {
  const t = await setup()
  try {
    for (const as of ['owner', 'verifier', 'notifier', 'g2', 'telop', 'evenai'])
      for (const p of ['talk/material', 'talk/decision'])
        expect([as, p, (await t.call(as, 'POST', p, {})).status]).toEqual([as, p, 403])
    for (const as of ['notifier', 'g2', 'telop', 'evenai', 'talk'])
      for (const [m, p] of [
        ['GET', 'talk'],
        ['POST', 'talk/claim'],
        ['POST', 'talk/confirm'],
        ['POST', 'talk/stop'],
      ])
        expect([as, p, (await t.call(as, m, p, m === 'POST' ? {} : undefined)).status]).toEqual([as, p, 403])
    for (const p of ['conversation/transcript', 'notifications', 'me', 'board'])
      expect((await t.call('talk', 'GET', p)).status).toBe(403)
    expect((await t.call('talk', 'POST', 'messages', {})).status).toBe(403)
    expect((await t.call('verifier', 'GET', 'talk')).body).toEqual({ ready: null })
    expect((await t.call('verifier', 'POST', 'talk/claim', { id: 'x' })).status).toBe(403)
    expect((await t.call('verifier', 'POST', 'talk/stop', {})).status).toBe(403)
    expect((await t.call('verifier', 'POST', 'talk/confirm', { id: 'x' })).status).toBe(403)
  } finally {
    await t.close()
  }
})

it('中継の token は audience kohako-bff-talk だけで、試行の設定が無ければ通さない', async () => {
  const sa = 'system:serviceaccount:codex-workspace:codex-workspace'
  const auth = (talkEnabled: boolean, issued: string) =>
    createAuth({
      jwks: {} as never,
      issuer: 'https://x',
      audience: 'a',
      ownerEmails: ['a@example.com'],
      verifierEnabled: true,
      verifierUsername: sa,
      talkEnabled,
      talkUsername: sa,
      now: () => 0,
      review: async (_t, aud) => ({
        status: { authenticated: aud === issued, user: { username: sa }, audiences: [aud] },
      }),
    })({ authorization: 'Bearer abc' })
  expect(await auth(true, 'kohako-bff-talk')).toBe('talk')
  expect(await auth(false, 'kohako-bff-talk')).toBeNull()
  expect(await auth(true, 'kohako-bff-verifier')).toBe('verifier')
})

it('決まり 1: 開始時刻は時差つきの形だけを受け、保存先が要る。未設定なら無効', () => {
  const env = (v?: string, dir: string | undefined = '/data') =>
    readConfig({ ...(v === undefined ? {} : { KOHAKO_TALK_START_AT: v }), ...(dir ? { KOHAKO_DATA_DIR: dir } : {}) })
  expect(env('2026-12-20T09:00:00+09:00').talkStartAt).toBe(START)
  expect(env().talkStartAt).toBeUndefined()
  expect(env('').talkStartAt).toBeUndefined()
  for (const bad of ['2026-12-20', '2026-12-20T09:00:00', 'soon', '2026-13-40T09:00:00Z'])
    expect(() => env(bad)).toThrow('invalid talk configuration')
  expect(() => env('2026-12-20T09:00:00+09:00', '')).toThrow('invalid talk configuration')
})
