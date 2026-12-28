// BOXP-1040 TD-02（A'、CD-10）: Even AI の adapter 用 principal evenai。
// 期待値は vault Projects/kohako-even-g2/custom-agent-spec.md「道具を使う版 A'」の表と例から書く。
import { afterEach, expect, it, vi } from 'vitest'
import { createServer } from 'node:http'
import { mkdtemp, readFile, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createAuth, EVENAI_TOKEN_AUDIENCE } from './auth.js'
import { createApp, evenaiInstructions, evenaiRoute, ownerTaskInstructions, studioInstructions } from './app.js'
import { readConfig } from './config.js'
import { createConversation, G2_ENTRY } from './conversation.js'
import type { createHermes } from './hermes.js'
import { locationGuide } from './location-share.js'

const EVENAI_USER = 'system:serviceaccount:even-g2-lab:kohako-evenai'
type Reviewer = NonNullable<Parameters<typeof createAuth>[0]['review']>
const pod =
  (username = EVENAI_USER, audiences = [EVENAI_TOKEN_AUDIENCE]): Reviewer =>
  async (_token, audience) => ({
    status: { authenticated: audiences.includes(audience), user: { username }, audiences },
  })
const auth = (over: Partial<Parameters<typeof createAuth>[0]> = {}) =>
  createAuth({
    jwks: { getKey: async () => ({}) },
    issuer: 'https://access.example.test',
    audience: 'abc',
    ownerEmails: ['owner@example.test'],
    verifierEnabled: true,
    verifierUsername: 'system:serviceaccount:codex-workspace:codex-workspace',
    evenaiUsername: EVENAI_USER,
    now: Date.now,
    review: pod(),
    ...over,
  })

it('evenai is the adapter pod token for audience kohako-bff-evenai only', async () => {
  expect(EVENAI_TOKEN_AUDIENCE).toBe('kohako-bff-evenai')
  expect(await auth()({ authorization: 'Bearer pod-token' })).toBe('evenai')
  // 無効（username 未設定）・別の Pod・別の audience・TokenReview 失敗は通さない。
  expect(await auth({ evenaiUsername: undefined })({ authorization: 'Bearer pod-token' })).toBeNull()
  expect(await auth({ evenaiUsername: '' })({ authorization: 'Bearer pod-token' })).toBeNull()
  for (const review of [
    pod('system:serviceaccount:even-g2-lab:kohako-g2-bff'),
    pod('system:serviceaccount:even-g2-lab:default'),
    pod(EVENAI_USER, ['kohako-bff-g2']),
    pod(EVENAI_USER, []),
    (async () => {
      throw Error('down')
    }) as Reviewer,
  ])
    expect(await auth({ review })({ authorization: 'Bearer pod-token' })).toBeNull()
  // G2 の audience の token は evenai にならない（g2 は無効なので null）。
  expect(await auth({ review: pod(EVENAI_USER, ['kohako-bff-g2']) })({ authorization: 'Bearer x' })).toBeNull()
})

it('validates the Even AI configuration', () => {
  const base = {
    KOHAKO_ACCESS_TEAM_DOMAIN: 'https://access.example.test',
    KOHAKO_ACCESS_AUD: 'abc123',
    KOHAKO_OWNER_EMAILS: 'owner@example.test',
  }
  // 未設定なら既定の SA（lolice の Deployment に env を足して家 BFF を入れ替えずに済むように）。空文字は無効。
  expect(readConfig(base).evenaiUsername).toBe(EVENAI_USER)
  expect(readConfig({ ...base, KOHAKO_EVENAI_USERNAME: '' }).evenaiUsername).toBe('')
  expect(readConfig({ ...base, KOHAKO_EVENAI_USERNAME: EVENAI_USER }).evenaiUsername).toBe(EVENAI_USER)
  expect(readConfig({ ...base, KOHAKO_EVENAI_USERNAME: 'system:serviceaccount:x:y' }).evenaiUsername).toBe(
    'system:serviceaccount:x:y',
  )
  for (const bad of ['kohako-evenai', 'system:serviceaccount:even-g2-lab:default', 'system:serviceaccount:x'])
    expect(() => readConfig({ ...base, KOHAKO_EVENAI_USERNAME: bad })).toThrow()
  // 家の Access 設定なしでは有効にしない（本人の承認・停止の場所が無い）。未設定・空文字は無効、値があれば起動しない。
  expect(readConfig({}).evenaiUsername).toBe('')
  expect(readConfig({ KOHAKO_EVENAI_USERNAME: '' }).evenaiUsername).toBe('')
  expect(() => readConfig({ KOHAKO_EVENAI_USERNAME: EVENAI_USER })).toThrow()
})

it('opens send, read, approve/deny, stop and the Even approvals list to evenai (BOXP-1309 決まり 2)', () => {
  expect(evenaiRoute('POST', 'messages')).toBe(true)
  expect(evenaiRoute('GET', 'requests/evenai-0001')).toBe(true)
  expect(evenaiRoute('POST', 'approvals')).toBe(true)
  expect(evenaiRoute('POST', 'requests/evenai-0001/cancel')).toBe(true)
  expect(evenaiRoute('GET', 'evenai/approvals')).toBe(true)
  for (const [m, r] of [
    ['GET', 'messages'],
    ['GET', 'approvals'],
    ['GET', 'requests/evenai-0001/cancel'],
    ['POST', 'evenai/approvals'],
    ['POST', 'requests/x/cancel'],
    ['POST', 'requests/evenai-0001/retry'],
    ['GET', 'requests/evenai-0001/activity/t1'],
    ['GET', 'conversation/transcript'],
    ['GET', 'status'],
    ['GET', 'notifications'],
    ['POST', 'transcriptions'],
    ['POST', 'attachments'],
    ['GET', 'kanban/board'],
    ['GET', 'requests/x'],
  ])
    expect(evenaiRoute(m, r)).toBe(false)
})

type Call = { id: string; input: unknown; session: string; instructions: string; key?: string }
type Approval = { description: string; command: string; choices: string[] }
function fakeHermes() {
  const calls: Call[] = [],
    watched: string[] = [],
    settle = new Map<string, (r: { status: 'done'; text: string } | { status: 'failed'; error: string }) => void>(),
    approvals = new Map<string, (runId: string, a: Approval | null) => void>()
  const approve = vi.fn(async () => 'ok' as const),
    stop = vi.fn(async (runId: string) => {
      settle.get(runId.slice(4))?.({ status: 'failed', error: 'cancelled' })
      return 'ok' as const
    })
  const hermes = {
    run: (
      id: string,
      input: unknown,
      session: string,
      instructions: string,
      onApproval: (runId: string, a: Approval | null) => void,
      _retry: unknown,
      onRun: (runId: string) => void,
      key?: string,
    ) => {
      calls.push({ id, input, session, instructions, key })
      approvals.set(id, onApproval)
      onRun(`run-${id}`)
      return new Promise((r) => settle.set(id, r))
    },
    // 再起動後の追跡: 保存済みの run ID の続きを見る（同じ結果待ち・承認の通知先を使う）。
    watch: (runId: string, onApproval: (runId: string, a: Approval | null) => void) => {
      const id = runId.slice(4)
      watched.push(runId)
      approvals.set(id, onApproval)
      return new Promise((r) => settle.set(id, r))
    },
    approve,
    stop,
  } as unknown as ReturnType<typeof createHermes>
  return {
    hermes,
    calls,
    watched,
    approve,
    stop,
    done: (id: string, text: string) => settle.get(id)?.({ status: 'done', text }),
    ask: (id: string) =>
      approvals.get(id)?.(`run-${id}`, { description: '実行', command: 'ls /tmp', choices: ['once', 'deny'] }),
  }
}
const servers: ReturnType<typeof createServer>[] = []
const dirs: string[] = []
afterEach(async () => {
  for (const s of servers.splice(0)) {
    s.closeAllConnections()
    await new Promise<void>((r) => s.close(() => r()))
  }
  await Promise.all(dirs.splice(0).map((dir) => rm(dir, { recursive: true, force: true })))
  vi.restoreAllMocks()
})
async function start(store?: string) {
  const h = fakeHermes()
  vi.spyOn(console, 'log').mockImplementation(() => {})
  const conv = (prefix: string, ignoreOrigin?: 'evenai') =>
    createConversation({
      now: Date.now,
      hermes: h.hermes,
      prefix,
      store,
      sweepMs: 0,
      activityDrainMs: 0,
      cancelSettleMs: 50,
      ignoreOrigin,
    })
  // BOXP-1074: server.ts と同じく Even 専用の会話を分ける。
  const conversations = {
    owner: conv('kohako-web', 'evenai'),
    verifier: conv('kohako-verify'),
    evenai: conv('kohako-web-evenai'),
  }
  await Promise.all([conversations.owner.restore(), conversations.evenai.restore()])
  const server = createServer(
    createApp({
      authenticate: async (x) =>
        ['owner', 'g2', 'verifier', 'evenai'].includes(String(x.authorization))
          ? (x.authorization as 'owner' | 'g2' | 'verifier' | 'evenai')
          : null,
      g2Mode: 'write',
      hermes: h.hermes,
      conversations,
    }),
  )
  servers.push(server)
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  const base = `http://127.0.0.1:${(server.address() as { port: number }).port}/kohako/api/v1/`
  const call = async (who: string, path: string, body?: object, method = body ? 'POST' : 'GET') => {
    const res = await fetch(base + path, {
      method,
      headers: { authorization: who, 'content-type': 'application/json' },
      ...(body ? { body: JSON.stringify(body) } : {}),
    })
    // biome-ignore lint/suspicious/noExplicitAny: 試験では応答の中身を緩く読む
    return { status: res.status, body: (await res.json()) as Record<string, any> }
  }
  const msg = (requestId: string, text = 'こんにちは', extra: object = {}) => ({
    requestId,
    kind: 'text',
    text,
    expiresAt: Date.now() + 60_000,
    ...extra,
  })
  return { ...h, call, msg, conversations }
}

it('runs an Even message in its own kohako-web-evenai session with the home rules (example 1, 5)', async () => {
  const t = await start()
  const first = await t.call('evenai', 'messages', t.msg('evenai-0001', '合言葉は blue lantern'))
  expect(first.status).toBe(202)
  expect(first.body).toMatchObject({ requestId: 'evenai-0001', origin: 'evenai', status: 'pending' })
  const start36 = t.conversations.evenai.sessionStartedAt.toString(36)
  expect(t.calls[0]).toMatchObject({
    session: `kohako-web-evenai-${start36}`,
    key: 'kohako-evenai-evenai-0001',
    // BOXP-1198 決まり 18: Even にも家と同じ位置の固定の指示文を足す。
    instructions: studioInstructions + ownerTaskInstructions + evenaiInstructions + locationGuide,
  })
  // 入口句（眼鏡の G2 表）は付けない。発言はそのまま。
  expect(JSON.stringify(t.calls[0].input)).not.toContain(G2_ENTRY)
  expect(JSON.stringify(t.calls[0].input)).toContain('合言葉は blue lantern')
  t.done('evenai-0001', '覚えました')
  await vi.waitFor(async () =>
    expect((await t.call('evenai', 'requests/evenai-0001')).body).toMatchObject({
      status: 'done',
      origin: 'evenai',
      reply: { text: '覚えました' },
    }),
  )
  // 2 往復目も同じ Even 専用 session。家の発言は家の session（混ざらない）。
  await t.call('evenai', 'messages', t.msg('evenai-0002', '合言葉は？'))
  expect(t.calls[1].session).toBe(`kohako-web-evenai-${start36}`)
  t.done('evenai-0002', 'blue lantern')
  await vi.waitFor(async () => expect((await t.call('evenai', 'requests/evenai-0002')).body.status).toBe('done'))
  await t.call('owner', 'messages', t.msg('home-0001', '家の発言'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(3))
  expect(t.calls[2].session).toBe(`kohako-web-${t.conversations.owner.sessionStartedAt.toString(36)}`)
  // 終わった Even の依頼は家の履歴に残さない。
  const transcript = (await t.call('owner', 'conversation/transcript')).body
  expect(transcript.items.map((x: { requestId: string }) => x.requestId)).toEqual(['home-0001'])
})

it('evenai approves, denies and stops its own requests like home, but not home requests (BOXP-1309 例 1・9)', async () => {
  const t = await start()
  await t.call('owner', 'messages', t.msg('home-0001', '家の依頼'))
  expect((await t.call('evenai', 'requests/home-0001')).status).toBe(404)
  t.done('home-0001', 'ok')
  await vi.waitFor(async () => expect((await t.call('owner', 'requests/home-0001')).body.status).toBe('done'))
  await t.call('evenai', 'messages', t.msg('evenai-0001', 'Ready にして'))
  t.ask('evenai-0001')
  const seen = (await t.call('evenai', 'requests/evenai-0001')).body
  expect(seen).toMatchObject({ status: 'approval', origin: 'evenai' })
  const approval = { requestId: 'evenai-0001', approvalId: seen.approval.approvalId }
  // 確認待ち欄は Even からも読める（Even 発だけ）。
  const list = (await t.call('evenai', 'evenai/approvals')).body.items
  expect(list.map((i: { requestId: string }) => i.requestId)).toEqual(['evenai-0001'])
  // 違う approvalId は家と同じく 409（今の承認待ちとだけ照合する）。
  expect(
    (await t.call('evenai', 'approvals', { ...approval, approvalId: '0123456789abcdef', choice: 'once' })).status,
  ).toBe(409)
  expect(t.approve).not.toHaveBeenCalled()
  // Even から一度だけ許可 → 家と同じ処理で Hermes へ。同じ答えの 2 回目は家と同じく先の結果を返すだけ（Hermes へは 1 回）、
  // 違う答え（家が後から拒否）は 409。
  expect((await t.call('evenai', 'approvals', { ...approval, choice: 'once' })).status).toBe(200)
  expect(t.approve).toHaveBeenCalledWith('run-evenai-0001', 'once', undefined, undefined)
  expect((await t.call('evenai', 'approvals', { ...approval, choice: 'once' })).status).toBe(200)
  expect((await t.call('owner', 'approvals', { ...approval, choice: 'deny' })).status).toBe(409)
  expect(t.approve).toHaveBeenCalledTimes(1)
  // Even から停止 → 家の停止ボタンと同じ処理。
  expect((await t.call('evenai', 'requests/evenai-0001/cancel', {})).status).toBe(202)
  expect(t.stop).toHaveBeenCalledWith('run-evenai-0001')
  // 家の依頼の承認・停止は Even からは見えない（404）。ほかの route は今までどおり 403。
  await t.call('owner', 'messages', t.msg('home-0002', '家の依頼'))
  t.ask('home-0002')
  const home = (await t.call('owner', 'requests/home-0002')).body
  expect(home.status).toBe('approval')
  const homeApproval = { requestId: 'home-0002', approvalId: home.approval.approvalId }
  for (const choice of ['once', 'deny'])
    expect((await t.call('evenai', 'approvals', { ...homeApproval, choice })).status).toBe(404)
  expect((await t.call('evenai', 'requests/home-0002/cancel', {})).status).toBe(404)
  expect((await t.call('evenai', 'evenai/approvals')).body.items).toEqual([])
  expect((await t.call('evenai', 'conversation/transcript')).status).toBe(403)
  expect((await t.call('evenai', 'status')).status).toBe(403)
  expect(t.approve).toHaveBeenCalledTimes(1)
})

it('the home screen still answers or stops an Even request; the glasses see it as home and cannot (example 2)', async () => {
  const t = await start()
  await t.call('evenai', 'messages', t.msg('evenai-0001', 'Ready にして'))
  t.ask('evenai-0001')
  // BOXP-1074: 家の通常の会話（進行中・履歴）には出さず、確認待ち欄（evenai/approvals）にだけ出す。
  const transcript = (await t.call('owner', 'conversation/transcript')).body
  expect(transcript.active).toBeNull()
  expect(transcript.items).toEqual([])
  const pending = (await t.call('owner', 'evenai/approvals')).body.items
  expect(pending).toHaveLength(1)
  expect(pending[0]).toMatchObject({ requestId: 'evenai-0001', status: 'approval', origin: 'evenai' })
  // 眼鏡からは Even の依頼は見えず、許可・拒否・停止もできない。
  expect((await t.call('g2', 'conversation/transcript')).body.active).toBeNull()
  expect((await t.call('g2', 'requests/evenai-0001')).status).toBe(404)
  const approval = { requestId: 'evenai-0001', approvalId: pending[0].approval.approvalId }
  expect((await t.call('g2', 'approvals', { ...approval, choice: 'deny' })).status).toBe(404)
  expect((await t.call('g2', 'requests/evenai-0001/cancel', {})).status).toBe(404)
  expect(t.approve).not.toHaveBeenCalled()
  // 家の本人は承認できる。
  expect((await t.call('owner', 'approvals', { ...approval, choice: 'once' })).status).toBe(200)
  expect(t.approve).toHaveBeenCalledWith('run-evenai-0001', 'once', undefined, undefined)
  // 家の本人は停止できる。
  expect((await t.call('owner', 'requests/evenai-0001/cancel', {})).status).toBe(202)
  await vi.waitFor(async () =>
    expect((await t.call('evenai', 'requests/evenai-0001')).body).toMatchObject({
      status: 'failed',
      error: 'cancelled',
    }),
  )
})

it('evenai sends one plain text up to 500 characters only, and is not blocked by home (example 3, BOXP-1074)', async () => {
  const t = await start()
  for (const bad of [
    t.msg('evenai-0001', 'x'.repeat(501)),
    t.msg('evenai-0001', '   '),
    t.msg('evenai-0001', 'x', { views: true }),
    t.msg('evenai-0001', 'x', { attachments: [] }),
    t.msg('evenai-0001', 'x', { via: 'voice' }),
    t.msg('evenai-0001', 'x', { location: {} }),
    { ...t.msg('evenai-0001'), kind: 'visit' },
    {
      requestId: 'evenai-0001',
      kind: 'touch',
      touch: { zone: 'head', action: 'pat', count: 1 },
      expiresAt: Date.now() + 1000,
    },
  ])
    expect((await t.call('evenai', 'messages', bad)).status).toBe(400)
  expect(t.calls).toEqual([])
  expect((await t.call('evenai', 'messages', t.msg('evenai-0001', 'x'.repeat(500)))).status).toBe(202)
  t.done('evenai-0001', 'ok')
  await vi.waitFor(async () => expect((await t.call('evenai', 'requests/evenai-0001')).body.status).toBe('done'))
  // BOXP-1074: 家が応答中でも Even は受け付ける（送信待ちは会話ごと）。Even の前の依頼が残っていれば 429。
  await t.call('owner', 'messages', t.msg('home-0001', '家の依頼'))
  expect((await t.call('evenai', 'messages', t.msg('evenai-0002'))).status).toBe(202)
  expect((await t.call('evenai', 'messages', t.msg('evenai-0003'))).body).toEqual({ error: 'busy' })
  expect((await t.call('evenai', 'messages', t.msg('evenai-0003'))).status).toBe(429)
})

it('keeps tracking an Even request across a home BFF restart so home can still answer or stop it (example 6)', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-evenai-'))
  dirs.push(dir)
  const t = await start(dir)
  await t.call('evenai', 'messages', t.msg('evenai-0001', 'Ready にして'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  t.ask('evenai-0001')
  await vi.waitFor(async () => expect((await t.call('evenai', 'requests/evenai-0001')).body.status).toBe('approval'))
  await t.conversations.evenai.flush()
  // 保存するのは追跡に要る項目だけ（Even の発言本文は保存しない）。BOXP-1074: Even 専用の会話のファイル。
  const saved = await readFile(join(dir, 'conversations-kohako-web-evenai.json'), 'utf8')
  expect(saved).toContain('run-evenai-0001')
  expect(saved).not.toContain('Ready にして')
  // 家 BFF だけ再起動（Hermes の run は動き続ける）。
  const again = await start(dir)
  expect(again.watched).toEqual(['run-evenai-0001'])
  again.ask('evenai-0001')
  const seen = (await again.call('evenai', 'requests/evenai-0001')).body
  expect(seen).toMatchObject({ requestId: 'evenai-0001', origin: 'evenai', status: 'approval' })
  // BOXP-1074: 家の通常の会話には出さず、確認待ち欄に出る（再起動前と同じ）。
  const transcript = (await again.call('owner', 'conversation/transcript')).body
  expect(transcript.active).toBeNull()
  expect(transcript.items).toEqual([])
  expect((await again.call('owner', 'evenai/approvals')).body.items).toHaveLength(1)
  // BOXP-1309: 再起動後も Even から家と同じく承認・停止できる（家の本人も今までどおり）。
  const approval = { requestId: 'evenai-0001', approvalId: seen.approval.approvalId }
  expect((await again.call('evenai', 'approvals', { ...approval, choice: 'once' })).status).toBe(200)
  expect(again.approve).toHaveBeenCalledWith('run-evenai-0001', 'once', undefined, undefined)
  expect((await again.call('owner', 'approvals', { ...approval, choice: 'deny' })).status).toBe(409)
  expect(again.approve).toHaveBeenCalledTimes(1)
  expect((await again.call('evenai', 'requests/evenai-0001/cancel', {})).status).toBe(202)
  expect(again.stop).toHaveBeenCalledWith('run-evenai-0001')
  // 再起動後も新しい run は作らず、保存済みの run の結果で終わる。
  await vi.waitFor(async () =>
    expect((await again.call('evenai', 'requests/evenai-0001')).body).toMatchObject({ status: 'failed' }),
  )
  expect(again.calls).toEqual([])
  await again.conversations.evenai.flush()
  await t.conversations.evenai.flush()
})

it('tells Kohako to treat Even utterances like home ones, including ticket decisions (BOXP-1309 決まり 3)', () => {
  expect(evenaiInstructions).not.toContain('承認も停止もできません')
  expect(evenaiInstructions).not.toContain('家（kohako-home）の画面でだけ')
  expect(evenaiInstructions).toContain('家での発言と同じ本人の指示')
  expect(evenaiInstructions).toContain('票の判断')
  // 危険な操作の前に具体的に示すのは家と同じく残す。
  expect(evenaiInstructions).toContain('何をするかを具体的に示してください')
})

it('tells Kohako to run a playback request at once and never replay an old one (BOXP-1505)', () => {
  expect(evenaiInstructions).toContain('kohako_phone_relay')
  expect(evenaiInstructions).toContain('verb=media')
  expect(evenaiInstructions).toContain('前に断られた依頼や終わった依頼を')
})
