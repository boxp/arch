// BOXP-1218: 検証用会話のモデル指定。期待値は vault Projects/kohako-home/model-trial-spec.md の
// 「検証用会話のモデル指定」の例 V1〜V9 から書いている（実装からは写していない）。
import { it, expect } from 'vitest'
import { createServer } from 'node:http'
import { createApp } from './app.js'
import { readConfig } from './config.js'
import type { createHermes } from './hermes.js'
import { parseVerifyModels } from './verify-models.js'

type Run = { session: string; route: unknown }
const both = 'openai-codex:gpt-6.2-sol,openai-codex:gpt-6.3-astra'

async function serve(
  verifyModels: string | undefined,
  fn: (call: Call, runs: Run[]) => Promise<void>,
  now: () => number = Date.now,
) {
  const runs: Run[] = []
  const hermes = {
    run: async (...args: unknown[]) => {
      runs.push({ session: args[2] as string, route: args[8] })
      return { status: 'done', text: 'ok' }
    },
    watch: async () => ({ status: 'done', text: 'ok' }),
    approve: async () => 'ok',
    stop: async () => 'ok',
  } as unknown as ReturnType<typeof createHermes>
  const server = createServer(
    createApp({
      authenticate: async (h) =>
        h.authorization === 'owner' ? 'owner' : h.authorization === 'verifier' ? 'verifier' : null,
      hermes,
      verifyModels: parseVerifyModels(verifyModels),
      now,
    }),
  )
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  try {
    const port = (server.address() as { port: number }).port,
      base = `http://127.0.0.1:${port}/kohako/api/v1/`
    const call: Call = (who, path, model, body) =>
      fetch(base + path, {
        method: body ? 'POST' : 'GET',
        headers: {
          authorization: who,
          'content-type': 'application/json',
          ...(model !== undefined ? { 'x-kohako-model': model } : {}),
        },
        ...(body ? { body: JSON.stringify(body) } : {}),
      })
    await fn(call, runs)
  } finally {
    server.closeAllConnections()
    await new Promise<void>((resolve) => server.close(() => resolve()))
  }
}
type Call = (who: string, path: string, model?: string, body?: object) => Promise<Response>
const msg = (requestId: string, at = Date.now()) => ({ requestId, kind: 'text', text: 'hello', expiresAt: at + 60000 })
const settle = () => new Promise((r) => setTimeout(r, 50))

it('V1: 未設定なら header 無しの検証用会話は今までどおりモデル指定なし', async () => {
  await serve(undefined, async (call, runs) => {
    expect((await call('verifier', 'messages', undefined, msg('v1-000001'))).status).toBe(202)
    await settle()
    expect(runs).toHaveLength(1)
    expect(runs[0].session).toMatch(/^kohako-verify-[0-9a-z]{6,12}$/)
    expect(runs[0].route).toBeUndefined()
  })
})

it('V2: 未設定で header を付けると 400 model_not_allowed', async () => {
  await serve(undefined, async (call, runs) => {
    const res = await call('verifier', 'messages', 'gpt-6.3-astra', msg('v2-000001'))
    expect(res.status).toBe(400)
    expect(await res.json()).toEqual({ error: 'model_not_allowed' })
    expect(runs).toHaveLength(0)
  })
})

// BOXP-1559: 会話の名前の時刻は 36 進数なので、末尾がモデルの印（m0〜m3）と同じ文字になる時刻がある。
// 時計を止め、その時刻でも名前の全体が仕様どおり（header 無しは時刻だけ、モデル指定は時刻＋印）かを見る。
it.each(['myc1rfm0', 'myc1rfm1', 'myc1rfm2', 'myc1rfm3', 'myc1rfzz'])(
  'V3〜V5: モデルごとに別 session で、run にそのモデルを付ける。header 無しは既定の検証用会話（開始時刻 %s）',
  async (started) => {
    const at = Number.parseInt(started, 36)
    await serve(
      both,
      async (call, runs) => {
        expect((await call('verifier', 'messages', 'gpt-6.3-astra', msg('v3-000001', at))).status).toBe(202)
        await settle()
        expect((await call('verifier', 'messages', 'gpt-6.2-sol', msg('v4-000001', at))).status).toBe(202)
        await settle()
        expect((await call('verifier', 'messages', undefined, msg('v5-000001', at))).status).toBe(202)
        await settle()
        expect(runs).toEqual([
          { session: `kohako-verify-${started}m1`, route: { provider: 'openai-codex', model: 'gpt-6.3-astra' } },
          { session: `kohako-verify-${started}m0`, route: { provider: 'openai-codex', model: 'gpt-6.2-sol' } },
          { session: `kohako-verify-${started}`, route: undefined },
        ])
        // Hermes 側の検証用 session の判定（kohako-verify-[0-9a-z]{6,12}）に収まる。
        for (const r of runs) expect(r.session).toMatch(/^kohako-verify-[0-9a-z]{6,12}$/)
      },
      () => at,
    )
  },
)

it('V6・V7: 本人の header 付き、設定に無いモデル、空の値は 400', async () => {
  await serve(both, async (call, runs) => {
    for (const [who, model] of [
      ['owner', 'gpt-6.3-astra'],
      ['verifier', 'gpt-6.1-sol'],
      ['verifier', ''],
    ] as const) {
      const res = await call(who, 'messages', model, msg(`v6-${who}-${model || 'empty'}`.slice(0, 40)))
      expect(res.status, `${who} ${model}`).toBe(400)
      expect(await res.json()).toEqual({ error: 'model_not_allowed' })
    }
    expect((await call('owner', 'conversation', 'gpt-6.3-astra')).status).toBe(400)
    expect(runs).toHaveLength(0)
  })
})

it('V9: モデルの会話の受付番号は、そのモデルの header でだけ照会できる', async () => {
  await serve(both, async (call) => {
    expect((await call('verifier', 'messages', 'gpt-6.3-astra', msg('v9-000001'))).status).toBe(202)
    await settle()
    expect((await call('verifier', 'requests/v9-000001', 'gpt-6.3-astra')).status).toBe(200)
    expect((await call('verifier', 'requests/v9-000001')).status).toBe(404)
    expect((await call('verifier', 'requests/v9-000001', 'gpt-6.2-sol')).status).toBe(404)
  })
})

it('V8: 設定の形が正しくなければ読み取りで失敗する（BFF は起動しない）', () => {
  expect(parseVerifyModels(undefined)).toEqual([])
  expect(parseVerifyModels('')).toEqual([])
  expect(parseVerifyModels(both)).toEqual([
    { provider: 'openai-codex', model: 'gpt-6.2-sol' },
    { provider: 'openai-codex', model: 'gpt-6.3-astra' },
  ])
  for (const bad of [
    'openai-codex:gpt-6.2-sol,openai-codex:gpt-6.2-sol',
    'openai-codex:bad model',
    'gpt-6.2-sol',
    'openai-codex:',
    ':gpt-6.2-sol',
    'a:b,a:c,a:d,a:e,a:f',
    'openai-codex:gpt-6.2-sol,',
  ])
    expect(() => parseVerifyModels(bad), bad).toThrow('invalid verify models configuration')
})

it('V8: readConfig は KOHAKO_VERIFY_MODELS が正しくない時に失敗し、正しければ読む', () => {
  const env = {
    KOHAKO_ACCESS_TEAM_DOMAIN: 'https://access.example.test',
    KOHAKO_ACCESS_AUD: 'abc123',
    KOHAKO_OWNER_EMAILS: 'owner@example.test',
  }
  expect(() => readConfig({ ...env, KOHAKO_VERIFY_MODELS: 'nope' })).toThrow('invalid verify models configuration')
  expect(readConfig({ ...env, KOHAKO_VERIFY_MODELS: both }).verifyModels).toHaveLength(2)
  expect(readConfig(env).verifyModels).toEqual([])
})
