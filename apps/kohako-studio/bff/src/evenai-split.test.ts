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
const dirs: string[] = []
afterEach(async () => {
  for (const s of servers.splice(0)) {
    s.closeAllConnections()
    await new Promise<void>((r) => s.close(() => r()))
  }
  await Promise.all(dirs.splice(0).map((dir) => rm(dir, { recursive: true, force: true })))
  vi.restoreAllMocks()
})
type Adopt = { requestId: string; runId: string; sessionId: string; createdAt: number }
// adopt: 通知の記録にある返信の run（server.ts が旧版からの初回起動でだけ引き取る）。
async function start(store?: string, h = fakeHermes(), adopt: Adopt[] = []) {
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
  // server.ts と同じ組み立て（家の会話は分ける前の Even 発を数えない）。
  const conversations = {
    owner: conv('kohako-web', 'evenai'),
    verifier: conv('kohako-verify'),
    evenai: conv('kohako-web-evenai'),
  }
  const [restored] = await Promise.all([
    conversations.owner.restore({ holdMarks: true }),
    conversations.evenai.restore(),
  ])
  if (restored?.legacy) for (const r of adopt) conversations.owner.adopt(r)
  conversations.owner.marksSettled()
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
  const msg = (requestId: string, text = 'こんにちは') => ({
    requestId,
    kind: 'text',
    text,
    expiresAt: Date.now() + 60_000,
  })
  const decide = (requestId: string, approvalId: string, choice: 'once' | 'deny') =>
    call('owner', 'approvals', { requestId, approvalId, choice })
  return { ...h, call, msg, decide, conversations }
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
  for (const who of ['evenai', 'g2', 'verifier']) expect((await t.call(who, 'evenai/approvals')).status).toBe(403)
  // 家で一度だけ許可 → Hermes へ届き、Even 側で結果が読める。家の履歴には残らない。
  expect((await t.decide('evenai-0001', list.items[0].approval.approvalId, 'once')).status).toBe(200)
  expect(t.approve).toHaveBeenCalledWith('run-evenai-0001', 'once', undefined, undefined)
  expect((await t.call('owner', 'evenai/approvals')).body.items).toEqual([])
  t.done('evenai-0001', 'Ready にしました')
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

it('the glasses and Even cannot reach the other side (example 8)', async () => {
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
  expect((await t.call('evenai', 'approvals', { requestId: 'evenai-0001', approvalId, choice: 'once' })).status).toBe(
    403,
  )
  expect((await t.call('evenai', 'requests/evenai-0001/cancel', {})).status).toBe(403)
  expect(t.approve).not.toHaveBeenCalled()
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

it('keeps the once-approval exclusion across a BFF restart while the approved run continues (rule 5, example 6)', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-evenai-once-restart-'))
  dirs.push(dir)
  const t = await start(dir)
  await t.call('owner', 'messages', t.msg('home-0001'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  t.ask('home-0001')
  const homeApproval = (await t.call('owner', 'requests/home-0001')).body.approval.approvalId
  expect((await t.decide('home-0001', homeApproval, 'once')).status).toBe(200)
  await t.conversations.owner.flush()
  // BFF だけ再起動（Hermes の run は続く）。
  const again = await start(dir)
  expect(again.watched).toEqual(['run-home-0001'])
  await again.call('evenai', 'messages', again.msg('evenai-0001'))
  await vi.waitFor(() => expect(again.calls).toHaveLength(1))
  again.ask('evenai-0001')
  const evenApproval = (await again.call('owner', 'evenai/approvals')).body.items[0].approval.approvalId
  expect(await again.decide('evenai-0001', evenApproval, 'once')).toEqual({
    status: 409,
    body: { error: 'operation_running' },
  })
  expect(again.approve).not.toHaveBeenCalled()
  // 許可した操作の後で次の承認待ちに止まれば、先の操作は終わっている。
  again.ask('home-0001')
  await vi.waitFor(async () => expect((await again.call('owner', 'requests/home-0001')).body.status).toBe('approval'))
  expect((await again.decide('evenai-0001', evenApproval, 'once')).status).toBe(200)
  await again.conversations.owner.flush()
  await again.conversations.evenai.flush()
  await t.conversations.owner.flush()
  await t.conversations.evenai.flush()
})

it('counts a pre-split Even request in the Even busy lock and the once exclusion (rule 6, example 7)', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-evenai-legacy-busy-'))
  dirs.push(dir)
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
  t.ask('home-0001')
  const homeApproval = (await t.call('owner', 'requests/home-0001')).body.approval.approvalId
  expect((await t.decide('home-0001', homeApproval, 'once')).body).toEqual({ error: 'operation_running' })
  // 旧依頼が終われば Even の発言を受ける。
  t.done('evenai-0009')
  await vi.waitFor(async () => expect((await t.call('owner', 'requests/evenai-0009')).body.status).toBe('done'))
  expect((await t.call('evenai', 'messages', t.msg('evenai-0010'))).status).toBe(202)
  await t.conversations.owner.flush()
  await t.conversations.evenai.flush()
})

it('writes the once mark to the file before the approval reaches Hermes, and sends nothing when it cannot be saved (rule 5)', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-evenai-once-durable-'))
  dirs.push(dir)
  const { mkdir, rmdir } = await import('node:fs/promises')
  const file = join(dir, 'conversations-kohako-web.json')
  const t = await start(dir)
  // Hermes に許可が届いた時点の保存ファイルを記録する（この後 BFF だけが落ちても印が残っていること）。
  const seen: boolean[] = []
  t.approve.mockImplementation(async () => {
    const saved = JSON.parse(readFileSync(file, 'utf8')) as { entries: { requestId: string; onceRunning?: true }[] }
    seen.push(!!saved.entries.find((e) => e.requestId === 'home-0001')?.onceRunning)
    return 'ok'
  })
  await t.call('owner', 'messages', t.msg('home-0001'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  t.ask('home-0001')
  await t.conversations.owner.flush()
  // 保存できない（保存先が置き換えられない）間は、許可を Hermes へ送らず承認待ちのまま残す。
  await rm(file)
  await mkdir(file)
  const approvalId = (await t.call('owner', 'requests/home-0001')).body.approval.approvalId
  vi.spyOn(console, 'error').mockImplementation(() => {})
  expect(await t.decide('home-0001', approvalId, 'once')).toEqual({ status: 503, body: { error: 'persist_failed' } })
  expect(t.approve).not.toHaveBeenCalled()
  expect((await t.call('owner', 'requests/home-0001')).body.status).toBe('approval')
  await t.conversations.owner.flush()
  await rmdir(file)
  expect((await t.decide('home-0001', approvalId, 'once')).status).toBe(200)
  expect(seen).toEqual([true])
  await t.conversations.owner.flush()
  await t.conversations.evenai.flush()
})

it('keeps a once-approved notification-reply run in the exclusion across a BFF restart (rule 5, example 11)', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-evenai-reply-restart-'))
  dirs.push(dir)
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
  t.ask('reply-0001')
  const replyApproval = (await t.call('owner', 'requests/reply-0001')).body.approval.approvalId
  expect((await t.decide('reply-0001', replyApproval, 'once')).status).toBe(200)
  await t.conversations.owner.flush()
  // 本文・返信は保存しない（追跡に要る項目と印だけ）。
  const saved = JSON.parse(readFileSync(join(dir, 'conversations-kohako-web.json'), 'utf8')) as {
    entries: { requestId: string; text?: string; reply?: unknown; onceRunning?: true }[]
  }
  const kept = saved.entries.find((e) => e.requestId === 'reply-0001')
  expect(kept?.onceRunning).toBe(true)
  expect(kept?.text).toBeUndefined()
  const again = await start(dir)
  expect(again.watched).toEqual(['run-reply-0001'])
  await again.call('evenai', 'messages', again.msg('evenai-0001'))
  await vi.waitFor(() => expect(again.calls).toHaveLength(1))
  again.ask('evenai-0001')
  const evenApproval = (await again.call('owner', 'evenai/approvals')).body.items[0].approval.approvalId
  expect((await again.decide('evenai-0001', evenApproval, 'once')).body).toEqual({ error: 'operation_running' })
  // 通知返信の run が終われば許可できる。終わった通知返信は保存ファイルから消える。
  again.done('reply-0001')
  await vi.waitFor(async () => expect((await again.decide('evenai-0001', evenApproval, 'once')).status).toBe(200))
  await again.conversations.owner.flush()
  const after = JSON.parse(readFileSync(join(dir, 'conversations-kohako-web.json'), 'utf8')) as {
    entries: { requestId: string }[]
  }
  expect(after.entries.find((e) => e.requestId === 'reply-0001')).toBeUndefined()
  await again.conversations.evenai.flush()
  await t.conversations.owner.flush()
  await t.conversations.evenai.flush()
})

it('treats runs restored from a store written before the once mark as possibly once-approved (rule 5, example 12)', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-evenai-premark-'))
  dirs.push(dir)
  const { writeFile } = await import('node:fs/promises')
  const now = Date.now()
  // 印を保存しない旧版が書いたファイル（onceMarks が無い）。家の run が実行中のまま入れ替わった。
  await writeFile(
    join(dir, 'conversations-kohako-web.json'),
    JSON.stringify({
      sessionStartedAt: now,
      lastUse: now,
      lastExchange: null,
      entries: [
        {
          requestId: 'home-0001',
          payloadHash: 'x',
          text: 'やって',
          status: 'pending',
          createdAt: now,
          runId: 'run-home-0001',
          sessionId: `kohako-web-${now.toString(36)}`,
          kind: 'text',
        },
      ],
    }),
  )
  // 旧版の通知返信は会話ファイルに無いので、通知の記録から追跡を引き取る（初回だけ）。
  const t = await start(dir, fakeHermes(), [
    { requestId: 'reply-0002', runId: 'run-reply-0002', sessionId: 'kohako-web-reply-reply-0002', createdAt: now },
  ])
  expect(t.watched).toEqual(['run-home-0001', 'run-reply-0002'])
  expect(
    (await t.call('owner', 'conversation/transcript')).body.items.map((i: { requestId: string }) => i.requestId),
  ).toEqual(['home-0001'])
  await t.call('evenai', 'messages', t.msg('evenai-0001'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  t.ask('evenai-0001')
  const evenApproval = (await t.call('owner', 'evenai/approvals')).body.items[0].approval.approvalId
  expect((await t.decide('evenai-0001', evenApproval, 'once')).body).toEqual({ error: 'operation_running' })
  t.done('home-0001')
  await vi.waitFor(async () => expect((await t.call('owner', 'requests/home-0001')).body.status).toBe('done'))
  expect((await t.decide('evenai-0001', evenApproval, 'once')).body).toEqual({ error: 'operation_running' })
  t.done('reply-0002')
  await vi.waitFor(async () => expect((await t.decide('evenai-0001', evenApproval, 'once')).status).toBe(200))
  // 新しい版で保存し直したファイルは印の形式になり、次の再起動では推定しない。
  await t.conversations.owner.flush()
  const saved = JSON.parse(readFileSync(join(dir, 'conversations-kohako-web.json'), 'utf8')) as { onceMarks?: true }
  expect(saved.onceMarks).toBe(true)
  expect((await t.conversations.owner.restore())?.legacy).toBe(false)
  await t.conversations.owner.flush()
  await t.conversations.evenai.flush()
})

it('keeps the once exclusion when the approved run ends unconfirmed, until the run is confirmed ended (rule 7, example 13)', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-evenai-unconfirmed-'))
  dirs.push(dir)
  const t = await start(dir)
  await t.call('owner', 'messages', t.msg('home-0001', 'やって'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(1))
  t.ask('home-0001')
  const homeApproval = (await t.call('owner', 'requests/home-0001')).body.approval.approvalId
  expect((await t.decide('home-0001', homeApproval, 'once')).status).toBe(200)
  // 照会が打ち切られ、上流の終了を確かめられないまま家の依頼は結果不明で終わる。
  t.lost('home-0001')
  await vi.waitFor(async () => expect((await t.call('owner', 'requests/home-0001')).body.status).toBe('unknown'))
  await t.call('evenai', 'messages', t.msg('evenai-0001'))
  await vi.waitFor(() => expect(t.calls).toHaveLength(2))
  t.ask('evenai-0001')
  const evenApproval = (await t.call('owner', 'evenai/approvals')).body.items[0].approval.approvalId
  expect((await t.decide('evenai-0001', evenApproval, 'once')).body).toEqual({ error: 'operation_running' })
  // 再起動しても同じ（印は保存に残り、同じ run を見直す）。
  await t.conversations.owner.flush()
  await t.conversations.evenai.flush()
  const again = await start(dir)
  expect(again.watched).toContain('run-home-0001')
  again.ask('evenai-0001')
  const evenAgain = (await again.call('owner', 'evenai/approvals')).body.items[0].approval.approvalId
  expect((await again.decide('evenai-0001', evenAgain, 'once')).body).toEqual({ error: 'operation_running' })
  // 拒否は通る（ここでは許可を試すため送らない）。見直しで終了を確かめると許可できる。
  again.done('home-0001')
  await vi.waitFor(async () => expect((await again.decide('evenai-0001', evenAgain, 'once')).status).toBe(200))
  // 結果不明の表示は変えない（見直しは排他の印だけを解く）。
  expect((await again.call('owner', 'requests/home-0001')).body.status).toBe('unknown')
  await again.conversations.owner.flush()
  await again.conversations.evenai.flush()
})

it('does not mark the store as the new format until the notification-reply runs are adopted (rule 7, example 14)', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-evenai-migrate-'))
  dirs.push(dir)
  const { writeFile } = await import('node:fs/promises')
  const now = Date.now()
  await writeFile(
    join(dir, 'conversations-kohako-web.json'),
    JSON.stringify({ sessionStartedAt: now, lastUse: now, lastExchange: null, entries: [] }),
  )
  const h = fakeHermes()
  const conv = () =>
    createConversation({ now: Date.now, hermes: h.hermes, prefix: 'kohako-web', store: dir, sweepMs: 0 })
  // 1 回目の起動: 戻した直後（引き取りの前）に落ちる。
  const first = conv()
  expect((await first.restore({ holdMarks: true }))?.legacy).toBe(true)
  await first.flush()
  const read = () =>
    JSON.parse(readFileSync(join(dir, 'conversations-kohako-web.json'), 'utf8')) as {
      onceMarks?: true
      entries: { requestId: string; onceRunning?: true }[]
    }
  expect(read().onceMarks).toBeUndefined()
  // 2 回目の起動も旧版として扱い、引き取ってから新版の形式にする。
  const second = conv()
  expect((await second.restore({ holdMarks: true }))?.legacy).toBe(true)
  second.adopt({
    requestId: 'reply-0003',
    runId: 'run-reply-0003',
    sessionId: 'kohako-web-reply-reply-0003',
    createdAt: now,
  })
  second.marksSettled()
  await second.flush()
  expect(read().onceMarks).toBe(true)
  expect(read().entries.find((e) => e.requestId === 'reply-0003')?.onceRunning).toBe(true)
})

it('holds the Even busy lock for a request sent to Hermes before its run id was saved (rule 7, example 15)', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-evenai-orphan-'))
  dirs.push(dir)
  const { writeFile } = await import('node:fs/promises')
  const write = (createdAt: number) =>
    writeFile(
      join(dir, 'conversations-kohako-web-evenai.json'),
      JSON.stringify({
        onceMarks: true,
        sessionStartedAt: createdAt,
        lastUse: createdAt,
        lastExchange: null,
        entries: [
          {
            requestId: 'evenai-0001',
            payloadHash: 'x',
            status: 'pending',
            createdAt,
            sessionId: `kohako-web-evenai-${createdAt.toString(36)}`,
            kind: 'text',
            origin: 'evenai',
            resume: true,
          },
        ],
      }),
    )
  await write(Date.now() - 60_000)
  const t = await start(dir)
  expect((await t.call('evenai', 'requests/evenai-0001')).body.status).toBe('unknown')
  expect((await t.call('evenai', 'messages', t.msg('evenai-0002'))).status).toBe(429)
  // 家は止まらない。
  expect((await t.call('owner', 'messages', t.msg('home-0001'))).status).toBe(202)
  // もう一度再起動しても保持（保存に残る）。
  await t.conversations.evenai.flush()
  await t.conversations.owner.flush()
  const again = await start(dir)
  expect((await again.call('evenai', 'messages', again.msg('evenai-0002'))).status).toBe(429)
  await again.conversations.evenai.flush()
  // 送ってから 14 分（作成の待ち 240 秒＋照会 600 秒）を過ぎていれば受け付ける。
  await write(Date.now() - 841_000)
  const later = await start(dir)
  expect((await later.call('evenai', 'messages', later.msg('evenai-0002'))).status).toBe(202)
  await later.conversations.evenai.flush()
  await later.conversations.owner.flush()
})

it('holds the Even busy lock when the create response for an accepted request is lost without a restart (rule 7, example 16)', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-evenai-lost-create-'))
  dirs.push(dir)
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
  // 先の run は動いているかもしれず、止める手段（run id）もない。見切りの時間まで Even の次の発言は受け付けない。
  expect((await t.call('evenai', 'messages', t.msg('evenai-0002'))).status).toBe(429)
  // 家は止まらない。
  expect((await t.call('owner', 'messages', t.msg('home-0001'))).status).toBe(202)
  // 再起動しても保持（保存に残る）。
  await t.conversations.evenai.flush()
  await t.conversations.owner.flush()
  const again = await start(dir)
  expect((await again.call('evenai', 'messages', again.msg('evenai-0002'))).status).toBe(429)
  await again.conversations.evenai.flush()
  await again.conversations.owner.flush()
})
