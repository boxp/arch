// BOXP-1074: Even AI の会話を家の通常会話と分ける。
// 期待値は vault Projects/kohako-even-g2/custom-agent-spec.md「家の通常会話と分ける（BOXP-1074）」の決まり・例と、
// Lean のモデル contract/evenai-split-model/（cases.txt）から取る。実装を読んで写さない。
import { readFileSync } from 'node:fs'
import { mkdtemp, rm } from 'node:fs/promises'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterEach, expect, it, vi } from 'vitest'
import { createApp } from './app.js'
import { createConversation } from './conversation.js'
import type { createHermes } from './hermes.js'

type Approval = { description: string; command: string; choices: string[] }
function fakeHermes() {
  const calls: { id: string; session: string; key?: string }[] = [],
    watched: string[] = [],
    settle = new Map<
      string,
      (r: { status: 'done'; text: string } | { status: 'failed' | 'unknown'; error: string }) => void
    >(),
    approvals = new Map<string, (runId: string, a: Approval | null) => void>()
  const approve = vi.fn(async () => 'ok' as const),
    stop = vi.fn(async (runId: string) => {
      settle.get(runId.slice(4))?.({ status: 'failed', error: 'cancelled' })
      return 'ok' as const
    })
  const hermes = {
    run: (
      id: string,
      _input: unknown,
      session: string,
      _instructions: string,
      onApproval: (runId: string, a: Approval | null) => void,
      _retry: unknown,
      onRun: (runId: string) => void,
      key?: string,
    ) => {
      calls.push({ id, session, key })
      approvals.set(id, onApproval)
      onRun(`run-${id}`)
      return new Promise((r) => settle.set(id, r))
    },
    watch: (runId: string, onApproval: (runId: string, a: Approval | null) => void) => {
      const id = runId.slice(4)
      watched.push(runId)
      approvals.set(id, onApproval)
      return new Promise((r) => settle.set(id, r))
    },
    approve,
    stop,
  } as unknown as ReturnType<typeof createHermes>
  let n = 0
  return {
    hermes,
    calls,
    watched,
    approve,
    stop,
    done: (id: string, text = 'ok') => settle.get(id)?.({ status: 'done', text }),
    // 照会の打ち切り（上流の終了は確かめられない）。
    lost: (id: string) => settle.get(id)?.({ status: 'unknown', error: 'hermes_timeout' }),
    ask: (id: string) =>
      approvals.get(id)?.(`run-${id}`, {
        description: '実行',
        command: `touch /tmp/x${++n}`,
        choices: ['once', 'deny'],
      }),
  }
}
const servers: ReturnType<typeof createServer>[] = []
const ledgers: { flush: () => Promise<void> }[] = []
const dirs: string[] = []
afterEach(async () => {
  await Promise.all(ledgers.splice(0).map((l) => l.flush()))
  for (const s of servers.splice(0)) {
    s.closeAllConnections()
    await new Promise<void>((r) => s.close(() => r()))
  }
  await Promise.all(dirs.splice(0).map((dir) => rm(dir, { recursive: true, force: true })))
  vi.restoreAllMocks()
})
type Reply = { requestId: string; runId: string; claimedAt: string }
// server.ts と同じ組み立て: 台帳を（会話を戻す前に）開き、家・Even の会話で共有する。
// 台帳の裏の照会は試験では短い間隔にする。replies: 通知の記録にある返信の run（台帳が無い時の変換に使う）。
async function start(store?: string, h = fakeHermes(), o: { replies?: Reply[]; probeMs?: number } = {}) {
  vi.spyOn(console, 'log').mockImplementation(() => {})
  const gates = await import('./gate-ledger.js')
  const ledger = gates.createGateLedger({ store, now: Date.now, hermes: h.hermes, probeMs: 0 })
  ledgers.push(ledger)
  await gates.openLedger(ledger, { store, now: Date.now, replies: () => o.replies ?? [] })
  const conv = (prefix: string, ignoreOrigin?: 'evenai', shared?: typeof ledger) =>
    createConversation({
      now: Date.now,
      hermes: h.hermes,
      prefix,
      store,
      sweepMs: 0,
      activityDrainMs: 0,
      cancelSettleMs: 50,
      ignoreOrigin,
      ledger: shared,
    })
  // 家の会話は分ける前の Even 発を数えない。
  const conversations = {
    owner: conv('kohako-web', 'evenai', ledger),
    verifier: conv('kohako-verify'),
    evenai: conv('kohako-web-evenai', undefined, ledger),
  }
  await Promise.all([conversations.owner.restore(), conversations.evenai.restore()])
  ledger.track(
    ({ conv, requestId }) =>
      (conv === 'kohako-web'
        ? conversations.owner
        : conv === 'kohako-web-evenai'
          ? conversations.evenai
          : undefined
      )?.get(requestId)?.status === 'pending',
  )
  ledger.probe()
  // 照会の繰り返しは会話を戻して track した後に始める。戻す前に照会が走ると（保存先が遅い時）、会話が追う run まで見てしまう。
  const probeMs = o.probeMs ?? 20
  if (probeMs > 0) setInterval(ledger.probe, probeMs).unref()
  const server = createServer(
    createApp({
      authenticate: async (x) =>
        ['owner', 'g2', 'verifier', 'evenai'].includes(String(x.authorization))
          ? (x.authorization as 'owner' | 'g2' | 'verifier' | 'evenai')
          : null,
      g2Mode: 'write',
      hermes: h.hermes,
      conversations,
      ledger,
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
  const msg = (requestId: string, text = 'こんにちは') => ({
    requestId,
    kind: 'text',
    text,
    expiresAt: Date.now() + 60_000,
  })
  const decide = (requestId: string, approvalId: string, choice: 'once' | 'deny') =>
    call('owner', 'approvals', { requestId, approvalId, choice })
  return { ...h, call, msg, decide, conversations, ledger, store }
}

it('home can talk while an Even request waits for approval, and Even never shows in the home transcript (example 1, 2)', async () => {
  const t = await start()
  expect((await t.call('evenai', 'messages', t.msg('evenai-0001', 'BOXP-1 を Ready にして'))).status).toBe(202)
  const start36 = t.conversations.evenai.sessionStartedAt.toString(36)
  expect(t.calls[0]).toMatchObject({ session: `kohako-web-evenai-${start36}`, key: 'kohako-evenai-evenai-0001' })
  t.ask('evenai-0001')
  // 家の送信は通り、家の session に入り、返事が出る。
  const home = await t.call('owner', 'messages', t.msg('home-0001', '今日の天気は？'))
  expect(home.status).toBe(202)
  expect(t.calls[1].session).toBe(`kohako-web-${t.conversations.owner.sessionStartedAt.toString(36)}`)
  t.done('home-0001', '晴れです')
  await vi.waitFor(async () => expect((await t.call('owner', 'requests/home-0001')).body.status).toBe('done'))
  // 家の履歴・進行中に Even は出ない。
  const transcript = (await t.call('owner', 'conversation/transcript')).body
  expect(transcript.items.map((x: { requestId: string }) => x.requestId)).toEqual(['home-0001'])
  expect(transcript.active).toBeNull()
  expect(JSON.stringify(transcript)).not.toContain('Ready にして')
  // 確認待ち欄（owner だけ）には Even の承認待ちが要約だけで出る。
  const list = (await t.call('owner', 'evenai/approvals')).body
  expect(list.items).toHaveLength(1)
  expect(list.items[0]).toMatchObject({ requestId: 'evenai-0001', origin: 'evenai', status: 'approval' })
  expect(list.items[0].approval.summary).toContain('touch /tmp/x1')
  expect(JSON.stringify(list)).not.toContain('Ready にして')
  for (const who of ['g2', 'verifier']) expect((await t.call(who, 'evenai/approvals')).status).toBe(403)
  // BOXP-1309: Even からも同じ欄を読める（Even 発だけ・同じ要約）。
  expect((await t.call('evenai', 'evenai/approvals')).body.items).toMatchObject([
    { requestId: 'evenai-0001', status: 'approval' },
  ])
  // 家で一度だけ許可 → Hermes へ届き、Even 側で結果が読める。家の履歴には残らない。
  expect((await t.decide('evenai-0001', list.items[0].approval.approvalId, 'once')).status).toBe(200)
  expect(t.approve).toHaveBeenCalledWith('run-evenai-0001', 'once', undefined, undefined)
  // 許可した操作の実行中は、停止だけができる項目として残る（例 27）。終われば消える。
  expect((await t.call('owner', 'evenai/approvals')).body.items.map((i: { status: string }) => i.status)).toEqual([
    'running',
  ])
  t.done('evenai-0001', 'Ready にしました')
  await vi.waitFor(async () => expect((await t.call('owner', 'evenai/approvals')).body.items).toEqual([]))
  await vi.waitFor(async () =>
    expect((await t.call('evenai', 'requests/evenai-0001')).body).toMatchObject({
      status: 'done',
      reply: { text: 'Ready にしました' },
    }),
  )
  const after = (await t.call('owner', 'conversation/transcript')).body
  expect(after.items.map((x: { requestId: string }) => x.requestId)).toEqual(['home-0001'])
})

it('Even is not blocked by home either, and busy is per conversation (example 5)', async () => {
  const t = await start()
  await t.call('owner', 'messages', t.msg('home-0001'))
  expect((await t.call('evenai', 'messages', t.msg('evenai-0001'))).status).toBe(202)
  // Even の前の依頼が残っていれば Even の次は 429。家の次も家の前の依頼で 429。
  expect((await t.call('evenai', 'messages', t.msg('evenai-0002'))).status).toBe(429)
  expect((await t.call('owner', 'messages', t.msg('home-0002'))).status).toBe(429)
  t.done('home-0001')
  await vi.waitFor(async () => expect((await t.call('owner', 'requests/home-0001')).body.status).toBe('done'))
  expect((await t.call('evenai', 'messages', t.msg('evenai-0002'))).status).toBe(429)
  expect((await t.call('owner', 'messages', t.msg('home-0002'))).status).toBe(202)
  // 同じ requestId の再送は同じ依頼（二重実行しない）、別の本文なら 409。
  expect((await t.call('evenai', 'messages', t.msg('evenai-0001'))).status).toBe(409)
  expect(t.calls.filter((c) => c.id === 'evenai-0001')).toHaveLength(1)
})

it('refuses once-approval while the other conversation runs an approved operation; deny and stop still work (example 3)', async () => {
  const t = await start()
  await t.call('owner', 'messages', t.msg('home-0001'))
  t.ask('home-0001')
  const homeApproval = (await t.call('owner', 'requests/home-0001')).body.approval.approvalId
  expect((await t.decide('home-0001', homeApproval, 'once')).status).toBe(200)
  await t.call('evenai', 'messages', t.msg('evenai-0001'))
  t.ask('evenai-0001')
  const evenApproval = (await t.call('owner', 'evenai/approvals')).body.items[0].approval.approvalId
  const refused = await t.decide('evenai-0001', evenApproval, 'once')
  expect(refused).toEqual({ status: 409, body: { error: 'operation_running' } })
  expect(t.approve).toHaveBeenCalledTimes(1)
  // 家の許可済みの run が終われば許可できる。
  t.done('home-0001')
  await vi.waitFor(async () => expect((await t.call('owner', 'requests/home-0001')).body.status).toBe('done'))
  expect((await t.decide('evenai-0001', evenApproval, 'once')).status).toBe(200)
  // 逆向き: Even の許可済みが実行中の間、家の許可は断るが拒否は通る。
  await t.call('owner', 'messages', t.msg('home-0002'))
  t.ask('home-0002')
  const second = (await t.call('owner', 'requests/home-0002')).body.approval.approvalId
  expect((await t.decide('home-0002', second, 'once')).body).toEqual({ error: 'operation_running' })
  expect((await t.decide('home-0002', second, 'deny')).status).toBe(200)
  // Even の依頼を家から停止できる。
  expect((await t.call('owner', 'requests/evenai-0001/cancel', {})).status).toBe(202)
  expect(t.stop).toHaveBeenCalledWith('run-evenai-0001')
})

it('the glasses and Even cannot reach the other side; Even reaches its own (example 8, BOXP-1309)', async () => {
  const t = await start()
  await t.call('owner', 'messages', t.msg('home-0001'))
  await t.call('evenai', 'messages', t.msg('evenai-0001'))
  t.ask('evenai-0001')
  const approvalId = (await t.call('owner', 'evenai/approvals')).body.items[0].approval.approvalId
  expect((await t.call('g2', 'requests/evenai-0001')).status).toBe(404)
  expect((await t.call('g2', 'approvals', { requestId: 'evenai-0001', approvalId, choice: 'deny' })).status).toBe(404)
  expect((await t.call('g2', 'requests/evenai-0001/cancel', {})).status).toBe(404)
  expect((await t.call('g2', 'conversation/transcript')).body.active).toMatchObject({ requestId: 'home-0001' })
  expect((await t.call('evenai', 'requests/home-0001')).status).toBe(404)
  expect(t.approve).not.toHaveBeenCalled()
  expect((await t.call('evenai', 'approvals', { requestId: 'evenai-0001', approvalId, choice: 'once' })).status).toBe(
    200,
  )
  expect((await t.call('evenai', 'requests/evenai-0001/cancel', {})).status).toBe(202)
})

it('keeps an Even approval across a home BFF restart without blocking home (example 6)', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-evenai-split-'))
  dirs.push(dir)
  const t = await start(dir)
  await t.call('evenai', 'messages', t.msg('evenai-0001', 'Ready にして'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  t.ask('evenai-0001')
  await vi.waitFor(async () => expect((await t.call('owner', 'evenai/approvals')).body.items).toHaveLength(1))
  await t.conversations.evenai.flush()
  const again = await start(dir)
  expect(again.watched).toEqual(['run-evenai-0001'])
  again.ask('evenai-0001')
  const items = (await again.call('owner', 'evenai/approvals')).body.items
  expect(items).toHaveLength(1)
  expect((await again.call('owner', 'messages', again.msg('home-0001'))).status).toBe(202)
  expect((await again.decide('evenai-0001', items[0].approval.approvalId, 'once')).status).toBe(200)
  await vi.waitFor(() => expect(again.calls.map((c) => c.id)).toEqual(['home-0001']))
  await again.conversations.evenai.flush()
  await again.conversations.owner.flush()
  await t.conversations.evenai.flush()
})

it('a pre-split Even request left in the home conversation is still tracked but does not block home (example 7)', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-evenai-legacy-'))
  dirs.push(dir)
  // 旧方式: Even 発を家の会話へ入れていた時の保存ファイル。
  const { writeFile } = await import('node:fs/promises')
  const now = Date.now()
  await writeFile(
    join(dir, 'conversations-kohako-web.json'),
    JSON.stringify({
      sessionStartedAt: now,
      lastUse: now,
      lastExchange: null,
      entries: [
        {
          requestId: 'evenai-0009',
          payloadHash: 'x',
          status: 'pending',
          createdAt: now,
          runId: 'run-evenai-0009',
          sessionId: `kohako-web-evenai-${now.toString(36)}`,
          kind: 'text',
          origin: 'evenai',
          resume: true,
        },
      ],
    }),
  )
  const t = await start(dir)
  expect(t.watched).toEqual(['run-evenai-0009'])
  t.ask('evenai-0009')
  expect((await t.call('owner', 'conversation/transcript')).body.active).toBeNull()
  expect((await t.call('owner', 'messages', t.msg('home-0001'))).status).toBe(202)
  const items = (await t.call('owner', 'evenai/approvals')).body.items
  expect(items.map((x: { requestId: string }) => x.requestId)).toEqual(['evenai-0009'])
  expect((await t.call('evenai', 'requests/evenai-0009')).body.status).toBe('approval')
  expect((await t.decide('evenai-0009', items[0].approval.approvalId, 'deny')).status).toBe(200)
  expect((await t.call('owner', 'requests/evenai-0009/cancel', {})).status).toBe(202)
  await t.conversations.owner.flush()
})

/**
 * モデルとの照合: Lean のモデルが出した出来事の並び（cases.txt）を家 BFF の入口に流し、各出来事の結果と並びの後の状態を比べる。
 * 状態は家 BFF の外から見える形にする（running・approved・denied はどれも pending、asking は approval、idle は依頼なし・終了）。
 */
it('agrees with the Lean model on the enumerated event sequences', async () => {
  const lines = readFileSync(new URL('../contract/evenai-split-model/cases.txt', import.meta.url), 'utf8')
    .trim()
    .split('\n')
  expect(lines.length).toBeGreaterThan(700)
  const shown = (s: string) => (s === 'idle' ? 'idle' : s === 'asking' ? 'approval' : 'pending')
  for (const line of lines) {
    const [seq, results, homeState, evenState] = line.split(' ')
    const t = await start()
    const current: Record<string, string> = {},
      approvalId: Record<string, string> = {}
    let n = 0
    const got: string[] = []
    for (const ev of seq.split(',')) {
      const c = ev[1],
        who = c === 'h' ? 'owner' : 'evenai',
        id = current[c]
      const refresh = async () => {
        const v = (await t.call('owner', `requests/${current[c]}`)).body
        if (v.approval) approvalId[c] = v.approval.approvalId
        return v
      }
      if (ev[0] === 'S') {
        const rid = `${c === 'h' ? 'home' : 'evenai'}-${String(++n).padStart(4, '0')}`
        const r = await t.call(who, 'messages', t.msg(rid))
        if (r.status === 202) {
          current[c] = rid
          approvalId[c] = '0000000000000000'
          await vi.waitFor(() => expect(t.calls.map((x) => x.id)).toContain(rid))
        }
        got.push(r.status === 202 ? 'ok' : r.status === 429 ? 'busy' : `http${r.status}`)
      } else if (ev[0] === 'Q') {
        t.ask(id)
        await refresh()
        got.push('ok')
      } else if (ev[0] === 'F') {
        t.done(id)
        await vi.waitFor(async () => expect((await t.call('owner', `requests/${id}`)).body.status).toBe('done'))
        got.push('ok')
      } else if (ev[0] === 'A' || ev[0] === 'D') {
        const r = await t.decide(id, approvalId[c], ev[0] === 'A' ? 'once' : 'deny')
        got.push(
          r.status === 200
            ? 'ok'
            : r.body.error === 'operation_running'
              ? 'running'
              : r.status === 409
                ? 'stale'
                : `http${r.status}`,
        )
      } else if (ev[0] === 'C') {
        const r = await t.call('owner', `requests/${id}/cancel`, {})
        await vi.waitFor(async () => expect((await t.call('owner', `requests/${id}`)).body.status).toBe('failed'))
        got.push(r.status === 202 ? 'ok' : `http${r.status}`)
      }
    }
    const state = async (c: string) =>
      current[c] ? (await t.call('owner', `requests/${current[c]}`)).body.status : 'idle'
    const final = [await state('h'), await state('e')].map((s) => (s === 'done' || s === 'failed' ? 'idle' : s))
    expect(`${seq} ${got.join(',')} ${final.join(' ')}`).toBe(
      `${seq} ${results} ${shown(homeState)} ${shown(evenState)}`,
    )
    for (const s of servers.splice(0)) {
      s.closeAllConnections()
      await new Promise<void>((r) => s.close(() => r()))
    }
  }
}, 600_000)

// ---- 決まり 7（台帳）: 期待値は仕様の例 9〜20 と Lean の台帳の模型（ledger-cases.txt）から取る。 ----
const { mkdir, rename, rmdir, writeFile } = await import('node:fs/promises')
const ledgerFile = (dir: string) => join(dir, 'gate-ledger.json')
/** 台帳ファイルを置き換えられなくする（保存先がディレクトリ）。戻すと、最後に書けた中身のまま書ける。 */
async function breakLedger(dir: string) {
  const aside = `${ledgerFile(dir)}.aside`
  const had = await rename(ledgerFile(dir), aside).then(
    () => true,
    () => false,
  )
  await mkdir(ledgerFile(dir))
  vi.spyOn(console, 'error').mockImplementation(() => {})
  return async () => {
    await rmdir(ledgerFile(dir))
    if (had) await rename(aside, ledgerFile(dir))
  }
}
/** 台帳を持たない旧版が書いた会話の保存ファイル。 */
const writeLegacy = (dir: string, file: string, entries: object[], at = Date.now()) =>
  writeFile(join(dir, file), JSON.stringify({ sessionStartedAt: at, lastUse: at, lastExchange: null, entries }))
const legacyRun = (requestId: string, at: number, extra: object = {}) => ({
  requestId,
  payloadHash: 'x',
  status: 'pending',
  createdAt: at,
  runId: `run-${requestId}`,
  sessionId: `kohako-web-${at.toString(36)}`,
  kind: 'text',
  ...extra,
})
async function tempDir(name: string) {
  const dir = await mkdtemp(join(tmpdir(), `kohako-evenai-${name}-`))
  dirs.push(dir)
  return dir
}
type T = Awaited<ReturnType<typeof start>>
const askAndRead = async (t: T, id: string) => {
  t.ask(id)
  return (await t.call('owner', `requests/${id}`)).body.approval.approvalId as string
}
const evenAsk = async (t: T, id: string) => {
  t.ask(id)
  return (await t.call('owner', 'evenai/approvals')).body.items.find((i: { requestId: string }) => i.requestId === id)
    .approval.approvalId as string
}
const flushAll = async (...ts: T[]) => {
  for (const t of ts) {
    await t.conversations.owner.flush()
    await t.conversations.evenai.flush()
    await t.ledger.flush()
  }
}

it('keeps the once exclusion across a BFF restart while the approved run continues (example 9)', async () => {
  const dir = await tempDir('once-restart')
  const t = await start(dir)
  await t.call('owner', 'messages', t.msg('home-0001'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  expect((await t.decide('home-0001', await askAndRead(t, 'home-0001'), 'once')).status).toBe(200)
  await flushAll(t)
  // BFF だけ再起動（Hermes の run は続く）。
  const again = await start(dir)
  expect(again.watched).toEqual(['run-home-0001'])
  await again.call('evenai', 'messages', again.msg('evenai-0001'))
  await vi.waitFor(() => expect(again.calls).toHaveLength(1))
  const evenApproval = await evenAsk(again, 'evenai-0001')
  expect(await again.decide('evenai-0001', evenApproval, 'once')).toEqual({
    status: 409,
    body: { error: 'operation_running' },
  })
  expect(again.approve).not.toHaveBeenCalled()
  // 許可した操作の後で次の承認待ちに止まれば、先の操作は終わっている。
  again.ask('home-0001')
  await vi.waitFor(async () => expect((await again.call('owner', 'requests/home-0001')).body.status).toBe('approval'))
  expect((await again.decide('evenai-0001', evenApproval, 'once')).status).toBe(200)
  await flushAll(t, again)
})

it('keeps a once-approved running Even operation in the approvals panel with stop after a BFF restart (example 28)', async () => {
  const dir = await tempDir('even-running-restart')
  const t = await start(dir)
  await t.call('evenai', 'messages', t.msg('evenai-0001'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  expect((await t.decide('evenai-0001', await evenAsk(t, 'evenai-0001'), 'once')).status).toBe(200)
  await flushAll(t)
  // BFF だけ再起動（Hermes の run は続く）。
  const again = await start(dir)
  expect(again.watched).toEqual(['run-evenai-0001'])
  expect((await again.call('owner', 'evenai/approvals')).body).toEqual({
    items: [
      {
        requestId: 'evenai-0001',
        origin: 'evenai',
        status: 'running',
        approved: { summary: '一度だけ許可した操作を実行中（内容は再起動のため表示できません）' },
      },
    ],
  })
  // 家の承認待ちへの once はその間断る（例 9）。
  await again.call('owner', 'messages', again.msg('home-0001'))
  await vi.waitFor(() => expect(again.calls).toHaveLength(1))
  const homeApproval = await askAndRead(again, 'home-0001')
  expect((await again.decide('home-0001', homeApproval, 'once')).body).toEqual({ error: 'operation_running' })
  // 停止 → 202、run が止まり、表示は消える。
  expect((await again.call('owner', 'requests/evenai-0001/cancel', {})).status).toBe(202)
  await vi.waitFor(() => expect(again.stop).toHaveBeenCalledWith('run-evenai-0001'))
  await vi.waitFor(async () => expect((await again.call('owner', 'evenai/approvals')).body).toEqual({ items: [] }))
  await flushAll(t, again)
})

it('counts a pre-split Even request in the Even busy lock and the once exclusion (rule 6, example 7)', async () => {
  const dir = await tempDir('legacy-busy')
  const now = Date.now()
  await writeLegacy(dir, 'conversations-kohako-web.json', [
    legacyRun('evenai-0009', now, {
      origin: 'evenai',
      resume: true,
      sessionId: `kohako-web-evenai-${now.toString(36)}`,
    }),
  ])
  const t = await start(dir)
  t.ask('evenai-0009')
  // 旧依頼が進行中の間、Even の別の発言は受けない（Hermes へは送らない）。
  expect(await t.call('evenai', 'messages', t.msg('evenai-0010'))).toEqual({ status: 429, body: { error: 'busy' } })
  expect(t.calls).toHaveLength(0)
  // 家は通る。
  expect((await t.call('owner', 'messages', t.msg('home-0001'))).status).toBe(202)
  const legacyApproval = (await t.call('owner', 'evenai/approvals')).body.items[0].approval.approvalId
  expect((await t.decide('evenai-0009', legacyApproval, 'once')).status).toBe(200)
  // 旧依頼の許可済み操作が実行中なら、家の once も断る。
  await vi.waitFor(() => expect(t.calls.map((c) => c.id)).toEqual(['home-0001']))
  const homeApproval = await askAndRead(t, 'home-0001')
  expect((await t.decide('home-0001', homeApproval, 'once')).body).toEqual({ error: 'operation_running' })
  // 旧依頼が終われば Even の発言を受ける。
  t.done('evenai-0009')
  await vi.waitFor(async () => expect((await t.call('owner', 'requests/evenai-0009')).body.status).toBe('done'))
  expect((await t.call('evenai', 'messages', t.msg('evenai-0010'))).status).toBe(202)
  await flushAll(t)
})

it('writes the once hold to the ledger before the approval reaches Hermes, and sends nothing when it cannot (example 10)', async () => {
  const dir = await tempDir('once-durable')
  const t = await start(dir)
  // Hermes に許可が届いた時点の台帳ファイルを記録する（この後 BFF だけが落ちても行が残っていること）。
  const seen: string[][] = []
  t.approve.mockImplementation(async () => {
    const saved = JSON.parse(readFileSync(ledgerFile(dir), 'utf8')) as { rows: { kind: string; requestId: string }[] }
    seen.push(saved.rows.map((r) => `${r.kind}:${r.requestId}`))
    return 'ok'
  })
  await t.call('owner', 'messages', t.msg('home-0001'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  const approvalId = await askAndRead(t, 'home-0001')
  await flushAll(t)
  const fix = await breakLedger(dir)
  expect(await t.decide('home-0001', approvalId, 'once')).toEqual({ status: 503, body: { error: 'persist_failed' } })
  expect(t.approve).not.toHaveBeenCalled()
  expect((await t.call('owner', 'requests/home-0001')).body.status).toBe('approval')
  await t.ledger.flush()
  await fix()
  expect((await t.decide('home-0001', approvalId, 'once')).status).toBe(200)
  expect(seen).toEqual([['once:home-0001']])
  await flushAll(t)
})

it('keeps a once-approved notification-reply run in the exclusion across a BFF restart (example 11)', async () => {
  const dir = await tempDir('reply-restart')
  const t = await start(dir)
  // 通知返信と同じ形（resume 付き）で家の会話に入れる。
  const sent = t.conversations.owner.submit(
    { kind: 'text', requestId: 'reply-0001', text: 'はい', expiresAt: Date.now() + 60_000 },
    'x',
    undefined,
    { sessionId: 'kohako-web-reply-reply-0001', idempotencyKey: 'kohako-reply-reply-0001' },
  )
  expect('payloadHash' in sent).toBe(true)
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  expect((await t.decide('reply-0001', await askAndRead(t, 'reply-0001'), 'once')).status).toBe(200)
  await flushAll(t)
  // 台帳に本文は無い。
  expect(readFileSync(ledgerFile(dir), 'utf8')).not.toContain('はい')
  const again = await start(dir)
  await again.call('evenai', 'messages', again.msg('evenai-0001'))
  await vi.waitFor(() => expect(again.calls).toHaveLength(1))
  const evenApproval = await evenAsk(again, 'evenai-0001')
  expect((await again.decide('evenai-0001', evenApproval, 'once')).body).toEqual({ error: 'operation_running' })
  // 通知返信の run が Hermes で終わり、家 BFF が裏の照会で確かめると許可できる。
  await vi.waitFor(async () => {
    again.done('reply-0001')
    expect((await again.decide('evenai-0001', evenApproval, 'once')).status).toBe(200)
  })
  await flushAll(t, again)
})

it('converts a store written before the ledger once, counting unconfirmed runs and reply runs (example 12)', async () => {
  const dir = await tempDir('migrate')
  const now = Date.now()
  await writeLegacy(dir, 'conversations-kohako-web.json', [legacyRun('home-0001', now, { text: 'やって' })])
  // 旧版の通知返信は会話ファイルに無いので、通知の記録から変換する。
  const replies = [{ requestId: 'reply-0002', runId: 'run-reply-0002', claimedAt: new Date(now).toISOString() }]
  const t = await start(dir, fakeHermes(), { replies })
  expect(
    (await t.call('owner', 'conversation/transcript')).body.items.map((i: { requestId: string }) => i.requestId),
  ).toEqual(['home-0001'])
  await t.call('evenai', 'messages', t.msg('evenai-0001'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  const evenApproval = await evenAsk(t, 'evenai-0001')
  expect((await t.decide('evenai-0001', evenApproval, 'once')).body).toEqual({ error: 'operation_running' })
  t.done('home-0001')
  await vi.waitFor(async () => expect((await t.call('owner', 'requests/home-0001')).body.status).toBe('done'))
  expect((await t.decide('evenai-0001', evenApproval, 'once')).body).toEqual({ error: 'operation_running' })
  await vi.waitFor(async () => {
    t.done('reply-0002')
    expect((await t.decide('evenai-0001', evenApproval, 'once')).status).toBe(200)
  })
  await flushAll(t)
  // 変換は 1 回だけ: 次の起動は台帳から戻す（通知の記録を渡しても行は増えない）。
  const again = await start(dir, fakeHermes(), { replies })
  await again.call('owner', 'messages', again.msg('home-0002'))
  await vi.waitFor(() => expect(again.calls).toHaveLength(1))
  expect((await again.decide('home-0002', await askAndRead(again, 'home-0002'), 'once')).body).toEqual({
    error: 'operation_running',
  })
  await flushAll(again)
})

it('keeps the once exclusion when the approved run ends unconfirmed, until the run is confirmed ended (example 13)', async () => {
  const dir = await tempDir('unconfirmed')
  const t = await start(dir)
  await t.call('owner', 'messages', t.msg('home-0001', 'やって'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  expect((await t.decide('home-0001', await askAndRead(t, 'home-0001'), 'once')).status).toBe(200)
  // 照会が打ち切られ、上流の終了を確かめられないまま家の依頼は結果不明で終わる。
  t.lost('home-0001')
  await vi.waitFor(async () => expect((await t.call('owner', 'requests/home-0001')).body.status).toBe('unknown'))
  await t.call('evenai', 'messages', t.msg('evenai-0001'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(2))
  const evenApproval = await evenAsk(t, 'evenai-0001')
  expect((await t.decide('evenai-0001', evenApproval, 'once')).body).toEqual({ error: 'operation_running' })
  // 再起動しても同じ（台帳に残り、同じ run を裏で照会する）。
  await flushAll(t)
  const again = await start(dir)
  await vi.waitFor(() => expect(again.watched).toContain('run-home-0001'))
  const evenAgain = await evenAsk(again, 'evenai-0001')
  expect((await again.decide('evenai-0001', evenAgain, 'once')).body).toEqual({ error: 'operation_running' })
  // 裏の照会で終了を確かめると許可できる。結果不明の表示は変えない。
  await vi.waitFor(async () => {
    again.done('home-0001')
    expect((await again.decide('evenai-0001', evenAgain, 'once')).status).toBe(200)
  })
  expect((await again.call('owner', 'requests/home-0001')).body.status).toBe('unknown')
  await flushAll(t, again)
})

it('does not drop a running pre-split Even request when the home conversation reaches 200 entries (example 14)', async () => {
  const dir = await tempDir('prune')
  const now = Date.now()
  await writeLegacy(dir, 'conversations-kohako-web.json', [
    legacyRun('evenai-0009', now - 1000, {
      origin: 'evenai',
      resume: true,
      sessionId: `kohako-web-evenai-${now.toString(36)}`,
    }),
  ])
  const t = await start(dir)
  for (let i = 1; i <= 205; i++) {
    const id = `home-${String(i).padStart(4, '0')}`
    expect((await t.call('owner', 'messages', t.msg(id))).status).toBe(202)
    await vi.waitFor(() => expect(t.calls.map((c) => c.id)).toContain(id))
    t.done(id)
    await vi.waitFor(() => expect(t.conversations.owner.get(id)?.status).toBe('done'))
  }
  // 旧依頼は消えず、確認待ち欄・停止の導線も残る。Even の別の発言は 429 のまま。
  t.ask('evenai-0009')
  expect((await t.call('owner', 'evenai/approvals')).body.items.map((i: { requestId: string }) => i.requestId)).toEqual(
    ['evenai-0009'],
  )
  expect((await t.call('evenai', 'messages', t.msg('evenai-0010'))).status).toBe(429)
  await flushAll(t)
}, 60_000)

it('holds the Even busy lock for a request sent to Hermes before its run id was saved (example 15)', async () => {
  const pending = (createdAt: number) => ({
    requestId: 'evenai-0001',
    payloadHash: 'x',
    status: 'pending',
    createdAt,
    sessionId: `kohako-web-evenai-${createdAt.toString(36)}`,
    kind: 'text',
    origin: 'evenai',
    resume: true,
  })
  const dir = await tempDir('orphan')
  await writeLegacy(dir, 'conversations-kohako-web-evenai.json', [pending(Date.now() - 60_000)])
  const t = await start(dir)
  expect((await t.call('evenai', 'requests/evenai-0001')).body.status).toBe('unknown')
  expect((await t.call('evenai', 'messages', t.msg('evenai-0002'))).status).toBe(429)
  // 家は止まらない。
  expect((await t.call('owner', 'messages', t.msg('home-0001'))).status).toBe(202)
  // もう一度再起動しても保持（台帳に残る）。
  await flushAll(t)
  const again = await start(dir)
  expect((await again.call('evenai', 'messages', again.msg('evenai-0002'))).status).toBe(429)
  await flushAll(again)
  // 送ってから 14 分（作成の待ち 240 秒＋照会 600 秒）を過ぎていれば受け付ける。
  const old = await tempDir('orphan-old')
  await writeLegacy(old, 'conversations-kohako-web-evenai.json', [pending(Date.now() - 841_000)])
  const later = await start(old)
  expect((await later.call('evenai', 'messages', later.msg('evenai-0002'))).status).toBe(202)
  await flushAll(later)
})

it('holds the Even busy lock when the create response for an accepted request is lost without a restart (example 16)', async () => {
  const dir = await tempDir('lost-create')
  const h = fakeHermes()
  const run = h.hermes.run
  // 最初の Even 依頼だけ、Hermes は受け付けたが作成の応答が届かない（run id 不明・結果は受付不明）。
  h.hermes.run = ((id: string, ...rest: unknown[]) =>
    id === 'evenai-0001'
      ? Promise.resolve({ status: 'unknown', error: 'hermes_unreachable' })
      : (run as (...a: unknown[]) => unknown)(id, ...rest)) as typeof h.hermes.run
  const t = await start(dir, h)
  expect((await t.call('evenai', 'messages', t.msg('evenai-0001'))).status).toBe(202)
  await vi.waitFor(async () => expect((await t.call('evenai', 'requests/evenai-0001')).body.status).toBe('unknown'))
  expect((await t.call('evenai', 'messages', t.msg('evenai-0002'))).status).toBe(429)
  expect((await t.call('owner', 'messages', t.msg('home-0001'))).status).toBe(202)
  await flushAll(t)
  const again = await start(dir)
  expect((await again.call('evenai', 'messages', again.msg('evenai-0002'))).status).toBe(429)
  await flushAll(again)
})

it('keeps the Even busy lock when an Even run with a run id ends unconfirmed, until it is confirmed ended (example 17)', async () => {
  const t = await start(await tempDir('even-unknown'))
  expect((await t.call('evenai', 'messages', t.msg('evenai-0001'))).status).toBe(202)
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  t.lost('evenai-0001')
  await vi.waitFor(async () => expect((await t.call('evenai', 'requests/evenai-0001')).body.status).toBe('unknown'))
  expect((await t.call('evenai', 'messages', t.msg('evenai-0002'))).status).toBe(429)
  expect(t.calls).toHaveLength(1)
  await vi.waitFor(async () => {
    t.done('evenai-0001')
    expect((await t.call('evenai', 'messages', t.msg('evenai-0002'))).status).toBe(202)
  })
  await flushAll(t)
})

it('keeps all 250 holds across a restart, without a count limit (example 18)', { timeout: 60_000 }, async () => {
  // 250 件を書くので、変異試験の計測つきの CI では waitFor の既定 1 秒に収まらないことがある。
  const slow = { timeout: 15_000 }
  const dir = await tempDir('many')
  const now = Date.now()
  const replies = Array.from({ length: 250 }, (_, i) => ({
    requestId: `reply-${String(i).padStart(4, '0')}`,
    runId: `run-reply-${String(i).padStart(4, '0')}`,
    claimedAt: new Date(now - 1000 + i).toISOString(),
  }))
  const t = await start(dir, fakeHermes(), { replies })
  await flushAll(t)
  const again = await start(dir)
  await again.call('evenai', 'messages', again.msg('evenai-0001'))
  await vi.waitFor(() => expect(again.calls).toHaveLength(1), slow)
  const evenApproval = await evenAsk(again, 'evenai-0001')
  // 最も古い返信だけが残っていても断る。
  await vi.waitFor(() => expect(again.watched).toContain('run-reply-0249'), slow)
  for (const r of replies.slice(1)) again.done(r.requestId)
  await vi.waitFor(() => expect(again.ledger.rows().filter((r) => r.kind === 'once')).toHaveLength(1), slow)
  expect((await again.decide('evenai-0001', evenApproval, 'once')).body).toEqual({ error: 'operation_running' })
  await vi.waitFor(async () => {
    again.done('reply-0000')
    expect((await again.decide('evenai-0001', evenApproval, 'once')).status).toBe(200)
  }, slow)
  await flushAll(t, again)
})

it('sends nothing to Hermes when the Even hold cannot be written (example 19)', async () => {
  const dir = await tempDir('even-durable')
  const t = await start(dir)
  await flushAll(t)
  const fix = await breakLedger(dir)
  expect(await t.call('evenai', 'messages', t.msg('evenai-0001'))).toEqual({
    status: 503,
    body: { error: 'persist_failed' },
  })
  expect(t.calls).toHaveLength(0)
  await t.ledger.flush()
  await fix()
  expect((await t.call('evenai', 'messages', t.msg('evenai-0001'))).status).toBe(202)
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  await flushAll(t)
})

it('starts with everything held when the ledger file is broken (example 20)', async () => {
  const dir = await tempDir('broken')
  await writeFile(ledgerFile(dir), '{"rows": [')
  const t = await start(dir)
  expect((await t.call('evenai', 'messages', t.msg('evenai-0001'))).status).toBe(429)
  expect((await t.call('owner', 'messages', t.msg('home-0001'))).status).toBe(202)
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  const approvalId = await askAndRead(t, 'home-0001')
  expect((await t.decide('home-0001', approvalId, 'once')).body).toEqual({ error: 'operation_running' })
  expect((await t.decide('home-0001', approvalId, 'deny')).status).toBe(200)
  expect((await t.call('owner', 'requests/home-0001/cancel', {})).status).toBe(202)
  // 再起動しても全部保留のまま（壊れていたことを台帳に残す）。
  await flushAll(t)
  const again = await start(dir)
  expect((await again.call('evenai', 'messages', again.msg('evenai-0001'))).status).toBe(429)
  await flushAll(again)
})

it('refuses the second of two concurrent once-approvals and of two concurrent Even messages (rule 7, write wait)', async () => {
  const t = await start(await tempDir('concurrent'))
  await t.call('owner', 'messages', t.msg('home-0001'))
  await t.call('evenai', 'messages', t.msg('evenai-0001'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(2))
  const home = await askAndRead(t, 'home-0001')
  const even = await evenAsk(t, 'evenai-0001')
  const results = await Promise.all([t.decide('home-0001', home, 'once'), t.decide('evenai-0001', even, 'once')])
  expect(results.map((r) => r.status).sort()).toEqual([200, 409])
  expect(t.approve).toHaveBeenCalledTimes(1)
  t.done('evenai-0001')
  await vi.waitFor(async () => expect((await t.call('evenai', 'requests/evenai-0001')).body.status).toBe('done'))
  const msgs = await Promise.all([
    t.call('evenai', 'messages', t.msg('evenai-0002')),
    t.call('evenai', 'messages', t.msg('evenai-0003')),
  ])
  expect(msgs.map((r) => r.status).sort()).toEqual([202, 429])
  await flushAll(t)
})

/**
 * 台帳の模型との照合: Lean の台帳の模型が出した並び（ledger-cases.txt）を家 BFF の入口に流し、各出来事の結果と、並びの後の
 * 台帳の行（家の once 保留・Even の once 保留・Even 保留・全部保留）を比べる。U は照会の打ち切り（結果不明）、P は追っていない
 * run が Hermes で終わり台帳の裏の照会で確かめる、R は家 BFF の再起動、Y は台帳に書けない時の許可、Ze は台帳に書けない時の Even の発言。
 */
it('agrees with the Lean ledger model on the enumerated event sequences', async () => {
  const lines = readFileSync(new URL('../contract/evenai-split-model/ledger-cases.txt', import.meta.url), 'utf8')
    .trim()
    .split('\n')
  expect(lines.length).toBeGreaterThan(600)
  for (const line of lines) {
    const [seq, results, , , bits] = line.split(' ')
    const dir = await mkdtemp(join(tmpdir(), 'kohako-evenai-ledger-case-'))
    dirs.push(dir)
    const h = fakeHermes()
    let t = await start(dir, h)
    const current: Record<string, string> = {},
      approvalId: Record<string, string> = {},
      asking: Record<string, boolean> = {},
      tracked: Record<string, boolean> = {},
      watchedFrom: Record<string, number> = {}
    let n = 0
    const got: string[] = []
    const res = (r: { status: number; body: Record<string, unknown> }) =>
      r.status === 200 || r.status === 202
        ? 'ok'
        : r.status === 429
          ? 'busy'
          : r.body.error === 'operation_running'
            ? 'running'
            : r.status === 503
              ? 'fail'
              : r.status === 409
                ? 'stale'
                : `http${r.status}`
    const refresh = async (c: string) => {
      const v = (await t.call('owner', `requests/${current[c]}`)).body
      if (v.approval) approvalId[c] = v.approval.approvalId
    }
    // 追っていない run を台帳の裏の照会が見始めるのを待つ。
    const probed = (c: string) =>
      vi.waitFor(() => expect(h.watched.slice(watchedFrom[c])).toContain(`run-${current[c]}`))
    for (const ev of seq.split(',')) {
      const c = ev[1],
        id = current[c]
      if (ev === 'R') {
        await flushAll(t)
        for (const s of servers.splice(0)) {
          s.closeAllConnections()
          await new Promise<void>((r) => s.close(() => r()))
        }
        for (const k of Object.keys(current)) if (!tracked[k]) watchedFrom[k] = h.watched.length
        t = await start(dir, h)
        for (const k of Object.keys(current))
          if (tracked[k] && asking[k]) {
            t.ask(current[k])
            await refresh(k)
          }
        got.push('ok')
      } else if (ev[0] === 'S' || ev === 'Ze') {
        const rid = `${c === 'h' ? 'home' : 'evenai'}-${String(++n).padStart(4, '0')}`
        // 模型は消す書き込みが成功する前提: 先に済んだ書き込みを終えてから台帳を壊す。
        if (ev === 'Ze') await t.ledger.flush()
        const fix = ev === 'Ze' ? await breakLedger(dir) : undefined
        const r = await t.call(c === 'h' ? 'owner' : 'evenai', 'messages', t.msg(rid))
        await fix?.()
        if (r.status === 202) {
          current[c] = rid
          tracked[c] = true
          asking[c] = false
          approvalId[c] = '0000000000000000'
          await vi.waitFor(() => expect(h.calls.map((x) => x.id)).toContain(rid))
        }
        got.push(res(r))
      } else if (ev[0] === 'Q') {
        if (tracked[c]) {
          t.ask(id)
          await refresh(c)
          asking[c] = true
        } else if (t.ledger.rows().some((r) => r.requestId === id)) {
          // 台帳に行の無い run は家 BFF が照会しない（Hermes の承認要求は誰にも届かず、台帳も変わらない）。
          await probed(c)
          t.ask(id)
          await vi.waitFor(() =>
            expect(t.ledger.rows().filter((r) => r.kind === 'once' && r.requestId === id)).toEqual([]),
          )
        }
        got.push('ok')
      } else if (ev[0] === 'A' || ev[0] === 'Y' || ev[0] === 'D') {
        if (ev[0] === 'Y') await t.ledger.flush()
        const fix = ev[0] === 'Y' ? await breakLedger(dir) : undefined
        const r = await t.decide(id, approvalId[c], ev[0] === 'D' ? 'deny' : 'once')
        await fix?.()
        if (r.status === 200) asking[c] = false
        got.push(res(r))
      } else if (ev[0] === 'F') {
        t.done(id)
        await vi.waitFor(async () => expect((await t.call('owner', `requests/${id}`)).body.status).toBe('done'))
        tracked[c] = false
        got.push('ok')
      } else if (ev[0] === 'U') {
        watchedFrom[c] = h.watched.length
        t.lost(id)
        await vi.waitFor(async () => expect((await t.call('owner', `requests/${id}`)).body.status).toBe('unknown'))
        tracked[c] = false
        got.push('ok')
      } else if (ev[0] === 'P') {
        if (t.ledger.rows().some((r) => r.requestId === id)) {
          await probed(c)
          t.done(id)
        }
        await vi.waitFor(() => expect(t.ledger.rows().filter((r) => r.requestId === id)).toEqual([]))
        got.push('ok')
      } else if (ev[0] === 'C') {
        const r = await t.call('owner', `requests/${id}/cancel`, {})
        await vi.waitFor(async () => expect((await t.call('owner', `requests/${id}`)).body.status).toBe('failed'))
        tracked[c] = false
        got.push(res(r))
      }
    }
    const rows = t.ledger.rows()
    const has = (kind: string, c: string) =>
      rows.some((r) => r.kind === kind && current[c] !== undefined && r.requestId === current[c]) ? '1' : '0'
    const seen = `${has('once', 'h')}${has('once', 'e')}${has('even', 'e')}0`
    expect(`${seq} ${got.join(',')} ${seen} ${rows.length}`).toBe(
      `${seq} ${results} ${bits} ${[...bits].filter((b) => b === '1').length}`,
    )
    await flushAll(t)
    for (const s of servers.splice(0)) {
      s.closeAllConnections()
      await new Promise<void>((r) => s.close(() => r()))
    }
  }
}, 900_000)

it('keeps request ids apart between home and Even, so a stop or an ended home run cannot touch the Even request (example 21)', async () => {
  const t = await start(await tempDir('shared-id'))
  await t.call('evenai', 'messages', t.msg('shared-0001', 'Even の依頼'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  await evenAsk(t, 'shared-0001')
  // 家が Even と同じ受付番号で送る → 409、Hermes へは送らない。
  expect(await t.call('owner', 'messages', t.msg('shared-0001', '家の依頼'))).toEqual({
    status: 409,
    body: { error: 'request_conflict' },
  })
  expect(t.calls).toHaveLength(1)
  // 家の別の依頼は通り、終わっても Even の保留は残る。
  await t.call('owner', 'messages', t.msg('home-0001'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(2))
  t.done('home-0001')
  await vi.waitFor(async () => expect((await t.call('owner', 'requests/home-0001')).body.status).toBe('done'))
  expect((await t.call('evenai', 'messages', t.msg('evenai-0002'))).status).toBe(429)
  // 確認待ち欄から止めると Even の依頼が止まる。
  expect((await t.call('owner', 'requests/shared-0001/cancel', {})).status).toBe(202)
  expect(t.stop).toHaveBeenCalledWith('run-shared-0001')
  await flushAll(t)
})

it('keeps rows of the same request id apart per conversation in the ledger (rule 7, example 21)', async () => {
  const { createGateLedger } = await import('./gate-ledger.js')
  const ledger = createGateLedger({ now: Date.now, probeMs: 0 })
  const t = Date.now()
  const row = { requestId: 'same-0001', runId: 'run-e', at: t, until: t + 60_000 }
  expect(await ledger.add({ kind: 'once', conv: 'kohako-web-evenai', ...row })).toBe(true)
  expect(await ledger.add({ kind: 'even', conv: 'kohako-web-evenai', ...row })).toBe(true)
  // 家の同じ番号の依頼が終わっても、Even の行は消えない。家の同じ番号の許可は断る。
  ledger.ended('kohako-web', 'same-0001')
  ledger.release('once', 'kohako-web', 'same-0001')
  expect(ledger.rows()).toHaveLength(2)
  expect(ledger.held('once', { conv: 'kohako-web', requestId: 'same-0001' })).toBe(true)
  expect(ledger.held('once', { conv: 'kohako-web-evenai', requestId: 'same-0001' })).toBe(false)
})

it('does not drop a once hold when the background probe sees the approved approval again (example 22)', async () => {
  const { createGateLedger } = await import('./gate-ledger.js')
  let seen: ((runId: string, a: { requestId?: string; generation?: number } | null) => void) | undefined
  const hermes = {
    watch: (_runId: string, cb: typeof seen) => {
      seen = cb
      return new Promise(() => {})
    },
  } as unknown as Parameters<typeof createGateLedger>[0]['hermes']
  const ledger = createGateLedger({ now: Date.now, probeMs: 0, hermes })
  const t = Date.now()
  const base = { conv: 'kohako-web', requestId: 'reply-0001', runId: 'run-reply', at: t, until: t + 60_000 }
  // 先に裏の照会が始まっている（通知返信の run を追い直す前）。
  expect(await ledger.add({ kind: 'once', ...base, approval: 'p0#1' })).toBe(true)
  ledger.probe()
  expect(seen).toBeDefined()
  // 本人が次の承認 p1 に一度だけ許可 → 書いている間に、裏の照会が同じ p1 を見る → 消さない。
  const writing = ledger.add({ kind: 'once', ...base, approval: 'p1#1' })
  seen?.('run-reply', { requestId: 'p1', generation: 1 })
  expect(await writing).toBe(true)
  expect(ledger.held('once', { conv: 'kohako-web-evenai', requestId: 'evenai-0001' })).toBe(true)
  // 同じ p1 の再観測でも消さない。別の次の承認 p2 で消える。
  seen?.('run-reply', { requestId: 'p1', generation: 1 })
  expect(ledger.rows()).toHaveLength(1)
  seen?.('run-reply', { requestId: 'p2', generation: 1 })
  expect(ledger.rows()).toHaveLength(0)
})

it('keeps the Even hold when a concurrent message with the same request id and other content is refused (example 23)', async () => {
  const t = await start(await tempDir('same-id-race'))
  const results = await Promise.all([
    t.call('evenai', 'messages', t.msg('evenai-0001', '一つ目')),
    t.call('evenai', 'messages', t.msg('evenai-0001', '二つ目')),
  ])
  expect(results.map((r) => r.status).sort()).toEqual([202, 409])
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  await t.ledger.flush()
  expect(t.ledger.rows().filter((r) => r.kind === 'even')).toHaveLength(1)
  // 作成の応答が失われて結果不明になっても、Even の別の発言は断る。
  t.lost('evenai-0001')
  await vi.waitFor(async () => expect((await t.call('evenai', 'requests/evenai-0001')).body.status).toBe('unknown'))
  expect((await t.call('evenai', 'messages', t.msg('evenai-0002'))).status).toBe(429)
  await flushAll(t)
})

it('keeps the Even hold of an accepted request when a later overlapping write of the same request id fails (example 24)', async () => {
  const { createGateLedger } = await import('./gate-ledger.js')
  const dir = await tempDir('claim-late-fail')
  const ledger = createGateLedger({ store: dir, now: Date.now, probeMs: 0 })
  await ledger.open()
  const t = Date.now()
  const row = { kind: 'even' as const, conv: 'kohako-web-evenai', requestId: 'evenai-0001', at: t, until: t + 60_000 }
  // 先の発言 A は書けて会話に受け付けられる。
  let accepted = false
  expect(await ledger.claim(row, () => accepted)).toBe(true)
  accepted = true
  // 同じ受付番号の発言 B の書き込みが重なり、B の書き込みだけが失敗する。A は B より先に受付を終える。
  const fix = await breakLedger(dir)
  const late = ledger.claim(row, () => accepted)
  ledger.unclaim('even', row, () => accepted)
  expect(await late).toBe(false)
  // 受け付けた A の行は残り、Even の別の発言は断る。
  expect(ledger.held('even', { conv: 'kohako-web-evenai', requestId: 'evenai-0002' })).toBe(true)
  await ledger.flush()
  await fix()
})

it('never removes an Even hold that was in the ledger before the resend began, whatever happens to the resend (example 25)', async () => {
  const { createGateLedger } = await import('./gate-ledger.js')
  const dir = await tempDir('claim-restored')
  const t = Date.now()
  const row = { kind: 'even' as const, conv: 'kohako-web-evenai', requestId: 'evenai-0001', at: t, until: t + 60_000 }
  const other = { conv: 'kohako-web-evenai', requestId: 'evenai-0002' }
  // 前の起動で台帳に書けたが、会話の記録は残らなかった Even 依頼（Hermes は受理済みで run は続いている）。
  const first = createGateLedger({ store: dir, now: Date.now, probeMs: 0 })
  await first.open()
  expect(await first.add(row)).toBe(true)
  await first.flush()
  const ledger = createGateLedger({ store: dir, now: Date.now, probeMs: 0 })
  await ledger.open()
  // (a) 同じ受付番号の再送の書き込みが失敗しても、会話が受け付けていなくても、元からある行は消さない。
  const fix = await breakLedger(dir)
  expect(await ledger.claim(row, () => false)).toBe(false)
  expect(ledger.held('even', other)).toBe(true)
  await ledger.flush()
  await fix()
  // (b) 書けた再送が会話に断られて（busy・内容違い）受付を終えても、元からある行は消さない。
  expect(await ledger.claim(row, () => false)).toBe(true)
  ledger.unclaim('even', row, () => false)
  expect(ledger.held('even', other)).toBe(true)
  await ledger.flush()
  // 消すのは終了の確認か期限だけ（run を作る前の失敗＝run id 無しの終了では消さない。例 26）。
  ledger.ended(row.conv, row.requestId)
  expect(ledger.held('even', other)).toBe(true)
  ledger.ended(row.conv, row.requestId, 'run-evenai-0001')
  expect(ledger.held('even', other)).toBe(false)
  await ledger.flush()
})

it('keeps an Even hold restored from the ledger when a resend fails inside the BFF before any run is created (example 26)', async () => {
  const { createGateLedger } = await import('./gate-ledger.js')
  const t0 = Date.now()
  // 前の起動で台帳には書けた（run id も）が、会話の記録は残らなかった Even 依頼（Hermes は受理済みで run は続いている）。
  for (const runId of ['run-evenai-0001', undefined]) {
    const dir = await tempDir('resend-prestart')
    const first = createGateLedger({ store: dir, now: Date.now, probeMs: 0 })
    await first.open()
    expect(
      await first.add({
        kind: 'even',
        conv: 'kohako-web-evenai',
        requestId: 'evenai-0001',
        ...(runId ? { runId } : {}),
        at: t0,
        until: t0 + 600_000,
      }),
    ).toBe(true)
    await first.flush()
    const h = fakeHermes()
    const run = h.hermes.run
    // Hermes の事前確認が一時不通で、run を作る前に家 BFF の中で失敗する。
    h.hermes.run = ((id: string, ...rest: unknown[]) =>
      id === 'evenai-0001' || id === 'evenai-0003'
        ? Promise.resolve({ status: 'failed', error: 'hermes_unavailable' })
        : (run as (...a: unknown[]) => unknown)(id, ...rest)) as typeof h.hermes.run
    const t = await start(dir, h, { probeMs: 0 })
    expect((await t.call('evenai', 'messages', t.msg('evenai-0001'))).status).toBe(202)
    await vi.waitFor(async () => expect((await t.call('evenai', 'requests/evenai-0001')).body.status).toBe('failed'))
    // 先の run の終了は確かめていないので、Even の別の発言は断り続ける。
    expect((await t.call('evenai', 'messages', t.msg('evenai-0002'))).status).toBe(429)
    await flushAll(t)
  }
  // 新しい受付番号の発言が同じ理由で失敗した時は、その受付で置いた行なので外れ、次の発言を受け付ける。
  const h = fakeHermes()
  const run = h.hermes.run
  h.hermes.run = ((id: string, ...rest: unknown[]) =>
    id === 'evenai-0003'
      ? Promise.resolve({ status: 'failed', error: 'hermes_unavailable' })
      : (run as (...a: unknown[]) => unknown)(id, ...rest)) as typeof h.hermes.run
  const t = await start(await tempDir('fresh-prestart'), h, { probeMs: 0 })
  expect((await t.call('evenai', 'messages', t.msg('evenai-0003'))).status).toBe(202)
  await vi.waitFor(async () => expect((await t.call('evenai', 'requests/evenai-0003')).body.status).toBe('failed'))
  expect((await t.call('evenai', 'messages', t.msg('evenai-0004'))).status).toBe(202)
  await flushAll(t)
})

it('keeps a once-approved Even operation in the confirmation list with only a stop, until its run ends (example 27)', async () => {
  const t = await start()
  expect((await t.call('evenai', 'messages', t.msg('evenai-0001'))).status).toBe(202)
  const approvalId = await evenAsk(t, 'evenai-0001')
  expect((await t.decide('evenai-0001', approvalId, 'once')).status).toBe(200)
  const items = (await t.call('owner', 'evenai/approvals')).body.items
  expect(items).toHaveLength(1)
  expect(items[0]).toMatchObject({ requestId: 'evenai-0001', origin: 'evenai', status: 'running' })
  expect(typeof items[0].approved.summary).toBe('string')
  expect(items[0].approval).toBeUndefined()
  // 発言本文・返答は出さない。
  expect(JSON.stringify(items[0])).not.toContain('こんにちは')
  // 家の画面（本人）から止められる。
  expect((await t.call('owner', 'requests/evenai-0001/cancel', {})).status).toBe(202)
  expect(t.stop).toHaveBeenCalledWith('run-evenai-0001')
  await vi.waitFor(async () => expect((await t.call('owner', 'evenai/approvals')).body.items).toHaveLength(0))
  // run が次の承認を求めた時は、承認待ちとして出る（実行中の表示は消える）。
  expect((await t.call('evenai', 'messages', t.msg('evenai-0002'))).status).toBe(202)
  const second = await evenAsk(t, 'evenai-0002')
  expect((await t.decide('evenai-0002', second, 'once')).status).toBe(200)
  t.ask('evenai-0002')
  const next = (await t.call('owner', 'evenai/approvals')).body.items
  expect(next).toHaveLength(1)
  expect(next[0].status).toBe('approval')
  t.done('evenai-0002')
  await vi.waitFor(async () => expect((await t.call('owner', 'evenai/approvals')).body.items).toHaveLength(0))
})
