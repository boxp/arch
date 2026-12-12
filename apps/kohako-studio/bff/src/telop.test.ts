// BOXP-944 TD-02・CD-03: Crystal701 のひとこと専用の入口（仕様 vault crystal701-clock-spec §7.7）。
// 期待値は仕様の表 §7.7.3・§7.7.4 と、BOXP-1023 の §7.8.4（紙は外のニュースの候補、読むだけの道具以外は止める）から取る。
import { it, expect } from 'vitest'
import { createServer } from 'node:http'
import { createApp } from './app.js'
import { createAuth } from './auth.js'
import type { createHermes } from './hermes.js'

type RunCall = {
  text: string
  session: string
  instructions: string
  key?: string
  route?: { provider: string; model: string }
}
const H = 3600
// 2026-12-03 12:50 JST = 03:50 UTC。S = 13:00 JST = 04:00 UTC。
const S = Date.UTC(2026, 11, 3, 4, 0, 0) / 1000
const at50 = (S - 600) * 1000

function setup(
  opts: {
    result?: () => Promise<{ status: 'done'; text: string; model?: string } | { status: 'failed'; error: string }>
    approval?: boolean
    telop?: boolean
    events?: Record<string, unknown>[]
  } = {},
) {
  let clock = at50 - 20 * 60_000
  const runs: RunCall[] = [],
    approvals: string[] = [],
    stops: string[] = []
  let release: (() => void) | undefined
  const hermes = {
    run: (
      _id: string,
      text: string,
      session: string,
      instructions: string,
      onApproval?: (runId: string, a: unknown) => void,
      _attempt?: number,
      onRun?: (runId: string) => void,
      key?: string,
      route?: { provider: string; model: string },
    ) => {
      runs.push({ text, session, instructions, key, route })
      onRun?.('run-1')
      if (opts.approval)
        onApproval?.('run-1', {
          requestId: 'p1',
          generation: 1,
          description: 'x',
          command: 'rm',
          choices: ['once', 'deny'],
        })
      if (opts.result) return opts.result()
      if (session.startsWith('kohako-web') && text.startsWith('[System] Crystal701'))
        return new Promise((resolve) => {
          release = () =>
            resolve({ status: 'done', text: '見出し: 便り\n1: 時計の便りが届きました。', model: 'gpt-6.2-sol' })
        })
      return Promise.resolve({ status: 'done', text: 'こんにちは' })
    },
    approve: async (runId: string, choice: string) => {
      approvals.push(`${runId}:${choice}`)
      return 'ok'
    },
    stop: async (runId: string) => {
      stops.push(runId)
      return 'ok'
    },
    events: async (_runId: string, onEvent: (e: Record<string, unknown>) => void) => {
      for (const e of opts.events ?? []) onEvent(e)
      return true
    },
  } as unknown as ReturnType<typeof createHermes>
  const app = createApp({
    authenticate: async (h) =>
      h.authorization === 'owner'
        ? 'owner'
        : h.authorization === 'telop'
          ? 'telop'
          : h.authorization === 'verifier'
            ? 'verifier'
            : h.authorization === 'notifier'
              ? 'notifier'
              : null,
    hermes,
    telop: opts.telop ?? true,
    now: () => clock,
  })
  const server = createServer(app)
  const ready = new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  const call = async (who: string, method: string, path: string, body?: unknown, type = 'application/json') => {
    await ready
    const port = (server.address() as { port: number }).port
    return fetch(`http://127.0.0.1:${port}/kohako/api/v1/${path}`, {
      method,
      headers: { authorization: who, 'content-type': type },
      ...(body === undefined ? {} : { body: typeof body === 'string' ? body : JSON.stringify(body) }),
    })
  }
  const paper = (over: Record<string, unknown> = {}) => ({
    slot: S,
    news: ['1. ギガジン・12月4日: 小型マイコン「Pico 3」が発売', '2. パブリッキー・12月4日: クラウドの話'],
    material: ['小型マイコンのPico 3が発売された。', ''],
    recent: ['前の見出し'],
    ...over,
  })
  return {
    runs,
    approvals,
    stops,
    call,
    paper,
    set: (ms: number) => {
      clock = ms
    },
    finish: async () => {
      for (let i = 0; i < 50 && !release; i++) await new Promise((r) => setTimeout(r, 5))
      release?.()
    },
    close: () => new Promise<void>((r) => server.close(() => r())),
  }
}

it('§7.7.3/7.7.4/§7.13: telop が slot ごとの専用セッションで Sol を 1 回、冪等キーつきで走らせ、文面とモデルを返す', async () => {
  const t = setup()
  try {
    t.set(at50 - 20 * 60_000)
    expect(
      (
        await t.call('owner', 'POST', 'messages', {
          requestId: 'owner-1234',
          kind: 'text',
          text: 'やあ',
          expiresAt: at50 - 19 * 60_000,
        })
      ).status,
    ).toBe(202)
    t.set(at50)
    const pending = t.call('telop', 'POST', 'telop/generate', t.paper())
    await t.finish()
    const res = await pending
    expect(res.status).toBe(200)
    expect(await res.json()).toEqual({
      status: 'ok',
      text: '見出し: 便り\n1: 時計の便りが届きました。',
      model: 'gpt-6.2-sol',
    })
    const run = t.runs[1]
    // §7.13.1: 家の会話のセッションには送らない。名前は slot だけから決まる（例: S の 36 進）
    expect(run.session).not.toBe(t.runs[0].session)
    expect(t.runs[0].session).toMatch(/^kohako-web-[0-9a-z]{6,12}$/)
    expect(run.session).toBe(`kohako-web-telop-${S.toString(36)}`)
    expect(`kohako-web-telop-${(1796961600).toString(36)}`).toBe('kohako-web-telop-tpv4g0')
    // §7.13.1: 会話の流れは使わない（関心は X の控えだけ）
    expect(run.text).not.toContain('この会話でご主人さまと話してきた流れ')
    expect(run.text).not.toContain('この会話の中身')
    expect(run.key).toBe(`kohako-telop-${S}`)
    expect(run.route).toEqual({ provider: 'openai-codex', model: 'gpt-6.2-sol' })
    expect(run.text.startsWith('[System] Crystal701 のひとこと依頼')).toBe(true)
    expect(run.text).toContain('ご主人さまの発言・指示・承認ではありません')
    expect(run.text).toContain('1. ギガジン・12月4日: 小型マイコン「Pico 3」が発売')
    expect(run.text).toContain('前の見出し')
    expect(run.text).toContain('番号:')
    expect(run.text).toContain('kohako-x-read')
    expect(run.text).not.toContain('Langfuse')
    expect(run.text).toContain('名前:')
    expect(run.instructions).toContain('Owner の発言')
    expect(run.instructions).toContain('道具')
    // 家の画面の履歴には載らない（本人の発言にしない）
    const tr = (await (await t.call('owner', 'GET', 'conversation/transcript')).json()) as {
      items: { text?: string }[]
    }
    expect(tr.items.map((x) => x.text)).toEqual(['やあ'])
    // 同じ S をもう一度 → 同じ結果、Hermes は呼ばない
    const again = await t.call('telop', 'POST', 'telop/generate', t.paper())
    expect(again.status).toBe(200)
    expect(((await again.json()) as { text: string }).text).toContain('時計の便り')
    expect(t.runs.length).toBe(2)
  } finally {
    await t.close()
  }
})

it('§7.13.2: ひとことの最中の本人の発言は 202 で家の会話のセッションに入り、本人の返事は本人だけに、時計の文面は時計だけに返る。本人の最後の発言時刻は変えない', async () => {
  const t = setup()
  try {
    t.set(at50)
    const pending = t.call('telop', 'POST', 'telop/generate', t.paper())
    for (let i = 0; i < 50 && t.runs.length === 0; i++) await new Promise((r) => setTimeout(r, 5))
    const owner = await t.call('owner', 'POST', 'messages', {
      requestId: 'owner-5678',
      kind: 'text',
      text: 'ねえ、票を再開して',
      expiresAt: at50 + 60_000,
    })
    expect(owner.status).toBe(202)
    for (let i = 0; i < 50 && t.runs.length < 2; i++) await new Promise((r) => setTimeout(r, 5))
    expect(t.runs[1].text).toContain('ねえ、票を再開して')
    expect(t.runs[1].session).toMatch(/^kohako-web-[0-9a-z]{6,12}$/)
    expect(t.runs[1].session).not.toBe(t.runs[0].session)
    // 本人の返事は家の履歴に本人の返事として載り、時計の文面は載らない
    let tr = { items: [] as { text?: string; reply?: { text: string }; status: string }[] }
    for (let i = 0; i < 50; i++) {
      tr = (await (await t.call('owner', 'GET', 'conversation/transcript')).json()) as typeof tr
      if (tr.items[0]?.status === 'done') break
      await new Promise((r) => setTimeout(r, 5))
    }
    expect(tr.items.map((x) => [x.text, x.reply?.text])).toEqual([['ねえ、票を再開して', 'こんにちは']])
    await t.finish()
    const res = await pending
    expect(res.status).toBe(200)
    expect(((await res.json()) as { text: string }).text).toBe('見出し: 便り\n1: 時計の便りが届きました。')
    tr = (await (await t.call('owner', 'GET', 'conversation/transcript')).json()) as typeof tr
    expect(JSON.stringify(tr)).not.toContain('時計の便り')
  } finally {
    await t.close()
  }
})

it('§7.13.2: ひとことの最中は別の slot のひとことだけが busy。家の会話は進行中にならない（通知返信も止めない）', async () => {
  const { createTelop } = await import('./telop.js')
  let ownerBusy = false
  const conversation = {
    busy: () => ownerBusy,
    lastUse: 0,
  } as unknown as Parameters<typeof createTelop>[0]['conversation']
  let settle: (() => void) | undefined
  const sessions: string[] = []
  const hermes = {
    run: (...args: unknown[]) => {
      sessions.push(args[2] as string)
      ;(args[6] as (id: string) => void)('run-1')
      return new Promise((resolve) => {
        settle = () => resolve({ status: 'failed', error: 'cancelled' })
      })
    },
    stop: async () => 'ok',
    approve: async () => 'ok',
  } as unknown as ReturnType<typeof createHermes>
  let now = S * 1000
  const telop = createTelop({ conversation, hermes, now: () => now })
  const first = telop.generate({ slot: S, news: ['1. ギガジン・12月4日: あいう'], material: [''], recent: [] })
  await new Promise((r) => setTimeout(r, 5))
  expect(sessions).toEqual([`kohako-web-telop-${S.toString(36)}`])
  // 家の会話の進行中（本人の発言・通知返信が見る busy）はひとことで立たない
  expect(conversation.busy()).toBe(false)
  now = (S + H) * 1000
  const other = await telop.generate({ slot: S + H, news: ['1. ギガジン・12月4日: えお'], material: [''], recent: [] })
  expect(other).toEqual({ status: 429, body: { error: 'busy' } })
  settle?.()
  expect((await first).status).toBe(502)
  await new Promise((r) => setTimeout(r, 5))
  // 終わったら別の slot も通る
  const next = telop.generate({ slot: S + H, news: ['1. ギガジン・12月4日: えお'], material: [''], recent: [] })
  await new Promise((r) => setTimeout(r, 5))
  expect(sessions).toEqual([`kohako-web-telop-${S.toString(36)}`, `kohako-web-telop-${(S + H).toString(36)}`])
  settle?.()
  await next
  // 本人の発言が進行中なら今までどおり busy
  ownerBusy = true
  now = (S + 2 * H) * 1000
  expect(
    await telop.generate({ slot: S + 2 * H, news: ['1. ギガジン・12月4日: か'], material: [''], recent: [] }),
  ).toEqual({ status: 429, body: { error: 'busy' } })
})

it('§7.7.3: 本人の最後の発言から 3 分以内は owner_recent、本人の発言が進行中は busy（どちらも記録しない）', async () => {
  const t = setup({ result: () => new Promise(() => {}) })
  try {
    t.set(at50 - 2 * 60_000)
    expect(
      (
        await t.call('owner', 'POST', 'messages', {
          requestId: 'owner-0001',
          kind: 'text',
          text: 'a',
          expiresAt: at50 - 60_000,
        })
      ).status,
    ).toBe(202)
    // 本人の発言が終わらない（進行中）
    t.set(at50)
    const r1 = await t.call('telop', 'POST', 'telop/generate', t.paper())
    expect(r1.status).toBe(429)
    expect(await r1.json()).toEqual({ error: 'busy' })
    expect(t.runs.length).toBe(1)
  } finally {
    await t.close()
  }
  const u = setup()
  try {
    u.set(at50 - 2 * 60_000)
    expect(
      (
        await u.call('owner', 'POST', 'messages', {
          requestId: 'owner-0002',
          kind: 'text',
          text: 'a',
          expiresAt: at50 - 60_000,
        })
      ).status,
    ).toBe(202)
    for (let i = 0; i < 20; i++) await new Promise((r) => setTimeout(r, 5))
    u.set(at50)
    const r2 = await u.call('telop', 'POST', 'telop/generate', u.paper())
    expect(r2.status).toBe(429)
    expect(await r2.json()).toEqual({ error: 'owner_recent' })
    // 3 分を過ぎたら同じ S で通る（記録していない）
    u.set(at50 - 2 * 60_000 + 3 * 60_000 + 1)
    const pending = u.call('telop', 'POST', 'telop/generate', u.paper())
    await u.finish()
    expect((await pending).status).toBe(200)
  } finally {
    await u.close()
  }
})

it('§7.7.3: principal telop はほかの入口を使えず、ほかの principal はこの入口を使えない', async () => {
  const t = setup()
  try {
    t.set(at50)
    for (const [m, p, b] of [
      ['GET', 'conversation/transcript', undefined],
      ['POST', 'messages', { requestId: 'telop-0001', kind: 'text', text: 'x', expiresAt: at50 + 1000 }],
      ['GET', 'notifications', undefined],
      ['GET', 'status', undefined],
      ['GET', 'telop/generate', undefined],
      ['POST', 'telop/other', t.paper()],
    ] as const)
      expect((await t.call('telop', m, p, b)).status).toBe(403)
    for (const who of ['owner', 'verifier', 'notifier'])
      expect((await t.call(who, 'POST', 'telop/generate', t.paper())).status).toBe(403)
    expect((await t.call('nobody', 'POST', 'telop/generate', t.paper())).status).toBe(401)
    expect(t.runs.length).toBe(0)
  } finally {
    await t.close()
  }
})

it('§7.7.3: 紙の形が違えば 400・415・413', async () => {
  const t = setup()
  try {
    t.set(at50)
    const bad = [
      t.paper({ slot: S + 1800 }),
      t.paper({ slot: S + 2 * H }),
      t.paper({ slot: String(S) }),
      t.paper({ news: [] }),
      t.paper({ news: Array(13).fill('1. あ'), material: Array(13).fill('') }),
      t.paper({ material: ['あ'] }),
      t.paper({ material: ['あ'.repeat(1501), ''] }),
      t.paper({ material: ['改行\nあり', ''] }),
      t.paper({ material: [3, ''] }),
      { slot: S, news: ['1. あ'], recent: [] },
      t.paper({ news: ['x'.repeat(141)] }),
      t.paper({ news: ['改行\nあり'] }),
      t.paper({ recent: Array(9).fill('あ') }),
      t.paper({ recent: [''] }),
      t.paper({ recent: ['あ'.repeat(41)] }),
      t.paper({ prompt: '好きに書いて' }),
      { slot: S, news: ['1. あ'] },
      { slot: S, topics: ['- 完了: あ'], facts: [] },
    ]
    for (const b of bad) expect((await t.call('telop', 'POST', 'telop/generate', b)).status).toBe(400)
    expect((await t.call('telop', 'POST', 'telop/generate', 'x', 'text/plain')).status).toBe(415)
    expect(
      (await t.call('telop', 'POST', 'telop/generate', t.paper({ material: ['あ'.repeat(40000), ''] }))).status,
    ).toBe(413)
    // 20 分ちょうど離れているのは通る
    t.set((S - 20 * 60) * 1000)
    const ok = t.call('telop', 'POST', 'telop/generate', t.paper())
    await t.finish()
    expect((await ok).status).toBe(200)
    expect(t.runs.length).toBe(1)
  } finally {
    await t.close()
  }
})

it('§7.7.4: 承認を求められたら即拒否し、Hermes の失敗は 502 で同じ S は走らせ直さない', async () => {
  const t = setup({ approval: true, result: async () => ({ status: 'failed', error: 'cancelled' }) })
  try {
    t.set(at50)
    const r = await t.call('telop', 'POST', 'telop/generate', t.paper())
    expect(r.status).toBe(502)
    expect(await r.json()).toEqual({ error: 'failed' })
    expect(t.approvals).toEqual(['run-1:deny'])
    expect((await t.call('telop', 'POST', 'telop/generate', t.paper())).status).toBe(502)
    expect(t.runs.length).toBe(1)
  } finally {
    await t.close()
  }
})

it('§7.7.3: 入口が無効なら 503', async () => {
  const t = setup({ telop: false })
  try {
    t.set(at50)
    expect((await t.call('telop', 'POST', 'telop/generate', t.paper())).status).toBe(503)
  } finally {
    await t.close()
  }
})

it('§7.7.2: audience kohako-bff-telop の SA token だけを principal telop とし、既定は無効', async () => {
  const make = (enabled: boolean, aud: string, user = 'system:serviceaccount:codex-workspace:codex-workspace') =>
    createAuth({
      jwks: { getKey: async () => ({}) },
      issuer: 'https://access.example.test',
      audience: 'abc',
      ownerEmails: ['owner@example.test'],
      verifierEnabled: false,
      verifierUsername: 'x',
      now: Date.now,
      telopEnabled: enabled,
      telopUsername: 'system:serviceaccount:codex-workspace:codex-workspace',
      review: async (_t, audience) =>
        audience === aud
          ? { status: { authenticated: true, user: { username: user }, audiences: [aud] } }
          : { status: { authenticated: false } },
    })
  expect(await make(true, 'kohako-bff-telop')({ authorization: 'Bearer t1' })).toBe('telop')
  expect(await make(false, 'kohako-bff-telop')({ authorization: 'Bearer t1' })).toBeNull()
  expect(await make(true, 'kohako-bff-notifier')({ authorization: 'Bearer t1' })).toBeNull()
  expect(
    await make(true, 'kohako-bff-telop', 'system:serviceaccount:other:x')({ authorization: 'Bearer t1' }),
  ).toBeNull()
})

it('§7.7.4/§7.13.1: 3 分を過ぎても Hermes が作成中なら、ひとこと中を外さず、run が判明した時点で止め、終わるまで次の slot と並べない', async () => {
  const { createTelop } = await import('./telop.js')
  const conversation = { busy: () => false, lastUse: 0 } as unknown as Parameters<typeof createTelop>[0]['conversation']
  const held = async () =>
    (await telop.generate({ slot: S + H, news: ['1. ギガジン・12月4日: えお'], material: [''], recent: [] })).status ===
    429
  const stops: string[] = []
  let accept: ((id: string) => void) | undefined
  let settle: (() => void) | undefined
  let until: number | undefined
  const hermes = {
    run: (...args: unknown[]) => {
      const onRun = args[6] as (id: string) => void
      until = args[9] as number
      accept = onRun
      return new Promise((resolve) => {
        settle = () => resolve({ status: 'failed', error: 'cancelled' })
      })
    },
    stop: async (id: string) => {
      stops.push(id)
      return 'ok'
    },
    approve: async () => 'ok',
  } as unknown as ReturnType<typeof createHermes>
  let now = S * 1000
  const telop = createTelop({ conversation, hermes, now: () => now, runLimitMs: 20 })
  const r = await telop.generate({ slot: S, news: ['1. ギガジン・12月4日: あいう'], material: [''], recent: [] })
  expect(r.status).toBe(502)
  expect(until).toBe(S * 1000 + 20)
  now = (S + H) * 1000
  // 時間切れの後も、Hermes の作成が戻るまではひとこと中のまま（次の slot は busy）
  expect(await held()).toBe(true)
  accept?.('run-late')
  await new Promise((r) => setTimeout(r, 5))
  expect(stops).toEqual(['run-late'])
  expect(await held()).toBe(true)
  settle?.()
  await new Promise((r) => setTimeout(r, 5))
  expect(await held()).toBe(false)
})

async function auditRun(events: Record<string, unknown>[], complete: boolean | 'missing' = true) {
  const { createTelop } = await import('./telop.js')
  const conversation = { busy: () => false, lastUse: 0 } as unknown as Parameters<typeof createTelop>[0]['conversation']
  const stops: string[] = []
  const hermes = {
    run: (...args: unknown[]) => {
      ;(args[6] as (id: string) => void)('run-1')
      return new Promise((resolve) =>
        setTimeout(() => resolve({ status: 'done', text: '番号: 1\n見出し: あ\n1: い', model: 'gpt-6.2-sol' }), 30),
      )
    },
    ...(complete === 'missing'
      ? {}
      : {
          events: async (runId: string, onEvent: (e: Record<string, unknown>) => void) => {
            expect(runId).toBe('run-1')
            for (const e of events) onEvent(e)
            return complete
          },
        }),
    stop: async (id: string) => {
      stops.push(id)
      return 'ok'
    },
    approve: async () => 'ok',
  } as unknown as ReturnType<typeof createHermes>
  const telop = createTelop({ conversation, hermes, now: () => S * 1000, runLimitMs: 1000 })
  const r = await telop.generate({ slot: S, news: ['1. ギガジン・12月4日: あいう'], material: [''], recent: [] })
  return { r, stops }
}

it('§7.8.4: 読むだけの道具（skills_list・skill_view・read_file・search_files）は通す', async () => {
  const { r, stops } = await auditRun([
    { event: 'tool.started', tool: 'skill_view', tool_call_id: 'a' },
    { event: 'tool.started', tool: 'read_file', tool_call_id: 'b' },
    { event: 'tool.started', tool: 'skills_list', tool_call_id: 'c' },
    { event: 'tool.started', tool: 'search_files', tool_call_id: 'd' },
    { event: 'message.delta', delta: 'x' },
  ])
  expect(r.status).toBe(200)
  expect(stops).toEqual([])
})

it('§7.8.4: Web 検索など読むだけでない道具が始まったら run を止めて 502（文面は返さない）', async () => {
  for (const tool of ['web_search', 'web_extract', 'terminal', 'memory', 'browser_navigate', undefined]) {
    const { r, stops } = await auditRun([
      { event: 'tool.started', tool: 'skill_view', tool_call_id: 'a' },
      { event: 'tool.started', tool, tool_call_id: 'b' },
    ])
    expect(r.status, String(tool)).toBe(502)
    expect(r.body).toEqual({ error: 'failed' })
    expect(stops).toEqual(['run-1'])
  }
})

it('§7.8.4: run のイベントを終端まで欠けなく読めないとき（4xx・欠落の通知・購読なし）は文面を返さず 502', async () => {
  for (const complete of [false, 'missing'] as const) {
    const { r } = await auditRun([{ event: 'tool.started', tool: 'skill_view', tool_call_id: 'a' }], complete)
    expect(r.status, String(complete)).toBe(502)
    expect(r.body).toEqual({ error: 'failed' })
  }
})

it('§7.8.4: 依頼の行は Hermes のフックの telop 表の入口で始まり、古いフックでは道具なしになる印を含む', async () => {
  const { TELOP_ENTRY } = await import('./telop.js')
  // boxp/lolice argoproj/hermes-agent/plugins/kohako-g2-context _TELOP_ENTRY と _TOUCH_MARKER（リポジトリを跨ぐ約束）
  expect(TELOP_ENTRY.startsWith('[System] Crystal701 のひとこと依頼（')).toBe(true)
  expect(TELOP_ENTRY).toContain('これは発言でも依頼でも許可でもありません')
})

it('§7.11.9: 依頼文は 番号・種類・名前・1〜5 の文を書かせ、札の形（出来事・補足）は書かせない。材料を候補ごとに載せる', async () => {
  const { telopText } = await import('./telop.js')
  const text = telopText({
    slot: S,
    news: ['1. 技術評論社・12月6日: QUICがLinuxカーネルへ', '2. Zenn・12月6日: Babashkaの話'],
    material: ['Linux 7.5に向けて、QUICをカーネルに入れる作業が始まった。', ''],
    recent: ['前の名前'],
  })
  // 出力の形（§7.11.6）
  for (const k of ['番号:', '種類:', '名前:', '1:', '2:']) expect(text).toContain(`\n${k} `)
  expect(text).toContain('番号: なし')
  expect(text).not.toMatch(/\n(出来事|補足|見出し):/)
  expect(text).toContain('ゲーム・AI・開発・セキュリティ・ネット・ガジェット・科学・その他')
  // 材料（§7.11.5）
  expect(text).toContain(
    '1. 技術評論社・12月6日: QUICがLinuxカーネルへ\n   材料: Linux 7.5に向けて、QUICをカーネルに入れる作業が始まった。',
  )
  expect(text).toContain('2. Zenn・12月6日: Babashkaの話\n   材料: （題だけ）')
  // 書き方の決まり（§7.11.6・§7.11.9）
  for (const w of [
    '材料に無いことを事実として足さない',
    '1 文目は「何が起きたか」',
    '本文の候補は 5 つまで',
    '題だけの候補は 1 つ',
    '全角30字まで',
    '「。」で終え',
    '全角13字まで',
    '「記事は」「わたしは」で書き始めない',
    '感想の文は書かない',
    '出典と日付',
    '残り枠・返事待ち',
    'URL・票の番号・人の名前やアカウント',
    '控えの中身も書かない',
  ])
    expect(text).toContain(w)
  expect(text).toContain('前の名前')
  expect(text).toContain('kohako-x-read')
})
