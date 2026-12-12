import { must } from './must.js'
import { afterEach, expect, it, vi } from 'vitest'
import { mkdtemp, readFile, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createConversation } from './conversation.js'
import type { createHermes } from './hermes.js'

const dirs: string[] = []
afterEach(async () => {
  await Promise.all(dirs.splice(0).map((dir) => rm(dir, { recursive: true, force: true })))
})
async function setup(entry: Record<string, unknown>) {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-conv-'))
  dirs.push(dir)
  await writeFile(
    join(dir, 'conversations-test.json'),
    JSON.stringify({
      sessionStartedAt: 100,
      lastUse: 100,
      lastExchange: null,
      entries: [{ requestId: 'request', payloadHash: 'hash', createdAt: 100, kind: 'text', ...entry }],
    }),
  )
  let resolve!: (value: { status: 'done'; text: string }) => void
  const watch = vi.fn(
    () =>
      new Promise<{ status: 'done'; text: string }>((r) => {
        resolve = r
      }),
  )
  const run = vi.fn(),
    stop = vi.fn()
  const conv = createConversation({
    now: () => 200,
    prefix: 'test',
    store: dir,
    hermes: { run, watch, stop } as unknown as ReturnType<typeof createHermes>,
  })
  await conv.restore()
  await conv.flush()
  return { conv, watch, run, resolve: () => resolve({ status: 'done', text: 'hello' }), dir }
}
it('restores a completed reply', async () => {
  const { conv } = await setup({ status: 'done', reply: { text: 'hello', at: 100 } })
  expect(conv.get('request')?.reply?.text).toBe('hello')
})
it('watches a pending run without resending and keeps busy', async () => {
  const { conv, watch, run, resolve } = await setup({ status: 'pending', runId: 'run' })
  await vi.waitFor(() => expect(watch).toHaveBeenCalledOnce())
  expect(run).not.toHaveBeenCalled()
  expect(conv.submit({ requestId: 'other', kind: 'text', text: 'x', expiresAt: 500 }, '')).toEqual({ error: 'busy' })
  resolve()
  await vi.waitFor(() => expect(conv.get('request')?.status).toBe('done'))
  expect(conv.get('request')?.reply?.text).toBe('hello')
})
it('marks a pending run without id unknown and rotates session', async () => {
  const { conv, watch } = await setup({ status: 'pending' })
  expect(conv.get('request')).toMatchObject({ status: 'unknown', error: 'bff_restarted' })
  expect(conv.sessionStartedAt).toBe(200)
  expect(watch).not.toHaveBeenCalled()
})
it('marks a pending attachment run without id unknown so it is not resent blindly', async () => {
  const { conv, watch, run } = await setup({
    status: 'pending',
    attachments: [{ id: 'a', kind: 'text', displayName: 'a.txt' }],
  })
  expect(conv.get('request')).toMatchObject({ status: 'unknown', error: 'bff_restarted' })
  expect(watch).not.toHaveBeenCalled()
  expect(run).not.toHaveBeenCalled()
})
it('flush waits for the queued snapshot', async () => {
  const { conv, dir } = await setup({ status: 'pending' })
  await conv.flush()
  const state = JSON.parse(await readFile(join(dir, 'conversations-test.json'), 'utf8'))
  expect(state.entries[0]).toMatchObject({ status: 'unknown', error: 'bff_restarted' })
})
it('does not persist notification reply exchanges', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-conv-'))
  dirs.push(dir)
  const run = vi.fn(async () => ({ status: 'done' as const, text: 'notify reply' }))
  const conv = createConversation({
    now: () => 200,
    prefix: 'test',
    store: dir,
    hermes: { run, watch: vi.fn(), stop: vi.fn() } as unknown as ReturnType<typeof createHermes>,
  })
  conv.submit({ requestId: 'notify', kind: 'text', text: 'secret notify body', expiresAt: 500 }, '', undefined, {
    sessionId: 's',
    idempotencyKey: 'k',
  })
  await vi.waitFor(() => expect(conv.get('notify')?.status).toBe('done'))
  await conv.flush()
  const raw = await readFile(join(dir, 'conversations-test.json'), 'utf8')
  expect(raw).not.toContain('secret notify body')
  expect(raw).not.toContain('notify reply')
  expect(JSON.parse(raw).lastExchange).toBeNull()
})
it('persists cancelRequested and denies approvals after restart instead of showing them', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-conv-'))
  dirs.push(dir)
  const stop1 = vi.fn(async () => 'ok' as const)
  const conv1 = createConversation({
    now: () => 200,
    prefix: 'test',
    store: dir,
    cancelSettleMs: 1,
    hermes: {
      run: vi.fn((_id, _t, _s, _i, _a, _r, onRun: (id: string) => void) => {
        onRun('run')
        return new Promise(() => {})
      }),
      watch: vi.fn(),
      stop: stop1,
      approve: vi.fn(async () => 'ok' as const),
    } as unknown as ReturnType<typeof createHermes>,
  })
  conv1.submit({ requestId: 'request', kind: 'text', text: 'x', expiresAt: 500 }, '')
  await vi.waitFor(() => expect(conv1.get('request')?.runId).toBe('run'))
  await conv1.cancel('request')
  await conv1.flush()
  expect(JSON.parse(await readFile(join(dir, 'conversations-test.json'), 'utf8')).entries[0]).toMatchObject({
    status: 'pending',
    runId: 'run',
    cancelRequested: true,
  })
  const approve = vi.fn(async () => 'ok' as const),
    stop = vi.fn(async () => 'ok' as const)
  const watch = vi.fn((_runId: string, onApproval: (runId: string, approval: unknown) => void) => {
    onApproval('run', {
      requestId: 'p1',
      generation: 1,
      description: 'rm',
      command: 'rm -rf /tmp/x',
      choices: ['once', 'deny'],
    })
    return new Promise(() => {})
  })
  const conv2 = createConversation({
    now: () => 300,
    prefix: 'test',
    store: dir,
    hermes: { run: vi.fn(), watch, stop, approve } as unknown as ReturnType<typeof createHermes>,
  })
  await conv2.restore()
  await vi.waitFor(() => expect(watch).toHaveBeenCalledOnce())
  expect(stop).toHaveBeenCalledWith('run')
  expect(approve).toHaveBeenCalledWith('run', 'deny', 'p1', 1)
  const approval = conv2.get('request')?.approval
  expect(approval).toMatchObject({ consumed: true, choice: 'deny', active: false })
  expect(await conv2.approve('request', must(approval).approvalId, 'once')).toBe('approval_conflict')
  await conv2.flush()
})

it('keeps long replies and bounds the context, marking truncation on a code point boundary', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-conv-'))
  dirs.push(dir)
  const novel = '「第123話！」記号＠、彼女は言った。'.repeat(150).slice(0, 2600)
  const long = `${'あ'.repeat(23999)}😀${'い'.repeat(6000)}`
  const run = vi
    .fn()
    .mockResolvedValueOnce({ status: 'done', text: novel })
    .mockResolvedValueOnce({ status: 'done', text: long })
  const conv = createConversation({
    now: () => 200,
    prefix: 'test',
    store: dir,
    hermes: { run, watch: vi.fn(), stop: vi.fn() } as unknown as ReturnType<typeof createHermes>,
  })
  conv.submit({ requestId: 'one', kind: 'text', text: 'x', expiresAt: 500 }, '')
  await vi.waitFor(() => expect(conv.get('one')?.status).toBe('done'))
  expect(conv.get('one')?.reply?.text).toBe(novel)
  expect(must(conv.lastExchange).reply.length).toBeLessThanOrEqual(1000)
  conv.submit({ requestId: 'two', kind: 'text', text: 'x', expiresAt: 500 }, '')
  await vi.waitFor(() => expect(conv.get('two')?.status).toBe('done'))
  expect(conv.get('two')?.reply?.text).toBe(`${'あ'.repeat(23999)}\n（返答が長すぎるため、ここから先は省略されました）`)
  await conv.flush()
  expect(
    JSON.parse(await readFile(join(dir, 'conversations-test.json'), 'utf8')).lastExchange.reply.length,
  ).toBeLessThanOrEqual(1000)
})
it('会話履歴に本文と復元済みの古い返答を載せ、変更を rev に反映する', async () => {
  const { conv, dir } = await setup({ status: 'done', reply: { text: '古い返答', at: 100 } })
  expect(conv.transcript().items[0]).toMatchObject({ requestId: 'request', reply: { text: '古い返答' } })
  const rev = conv.rev
  conv.submit({ requestId: 'new', kind: 'text', text: '新しい発言', expiresAt: 500 }, '')
  expect(conv.rev).not.toBe(rev)
  expect(conv.transcript().items[1]).toMatchObject({ text: '新しい発言', current: true, status: 'pending' })
  expect(conv.transcript().active).toEqual({ requestId: 'new', kind: 'text', origin: 'home' })
  // 依頼の終了まで待ってから保存を確かめる（後続の保存が片付け中のディレクトリへ書かないように）。
  await vi.waitFor(() => expect(conv.get('new')?.status).not.toBe('pending'))
  await conv.flush()
  const saved = JSON.parse(await readFile(join(dir, 'conversations-test.json'), 'utf8'))
  expect(saved.entries[1].text).toBe('新しい発言')
})

it('BOXP-565: 24 時間を過ぎた会話本文は、API を呼ばれなくても見回りで保存ファイルから消える', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-conv-'))
  dirs.push(dir)
  let t = 1000
  const conv = createConversation({
    now: () => t,
    prefix: 'test',
    store: dir,
    sweepMs: 20,
    hermes: {
      run: vi.fn(async () => ({ status: 'done', text: '消える返答' })),
      watch: vi.fn(),
      stop: vi.fn(),
    } as unknown as ReturnType<typeof createHermes>,
  })
  conv.submit({ requestId: 'request-expire', kind: 'text', text: '消える発言', expiresAt: 1e15 }, '')
  const file = join(dir, 'conversations-test.json')
  await vi.waitFor(async () => {
    await conv.flush()
    expect(await readFile(file, 'utf8')).toContain('消える返答')
  })
  expect(await readFile(file, 'utf8')).toContain('消える発言')
  t += 86_400_000 + 1
  // transcript / get などは呼ばない。見回りだけで消えることを確かめる。
  await vi.waitFor(async () => {
    await conv.flush()
    const saved = await readFile(file, 'utf8')
    expect(saved).not.toContain('消える発言')
    expect(saved).not.toContain('消える返答')
  })
  expect(conv.transcript().items).toEqual([])
})

// BOXP-1201 §7.13.3: 修正前の家の会話の session には、Crystal701 のひとことの依頼が残っている（Hermes の圧縮が本人の turn に再掲しうる）。
// 修正後に初めて読み込む時だけ新しい session に移る。直前の会話（本人の発言と返事）は持ち越し、印のある保存からは移らない。
async function legacy(state: Record<string, unknown>, telopIsolation: boolean | undefined, nowMs = 5000) {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-conv-'))
  dirs.push(dir)
  await writeFile(
    join(dir, 'conversations-kohako-web.json'),
    JSON.stringify({
      sessionStartedAt: 100,
      lastUse: 4000,
      lastExchange: { kind: 'text', text: '票を再開して', reply: '再開しました' },
      entries: [],
      ...state,
    }),
  )
  const conv = createConversation({
    now: () => nowMs,
    prefix: 'kohako-web',
    store: dir,
    hermes: { run: vi.fn(), watch: vi.fn(), stop: vi.fn() } as unknown as ReturnType<typeof createHermes>,
    ...(telopIsolation === undefined ? {} : { telopIsolation }),
  })
  await conv.restore()
  await conv.flush()
  const saved = JSON.parse(await readFile(join(dir, 'conversations-kohako-web.json'), 'utf8'))
  return { conv, saved }
}
it('moves a session saved before telop isolation to a new session once, keeping the last exchange', async () => {
  const { conv, saved } = await legacy({}, true)
  expect(conv.sessionStartedAt).toBe(5000)
  expect(conv.lastExchange).toEqual({ kind: 'text', text: '票を再開して', reply: '再開しました' })
  expect(saved).toMatchObject({ sessionStartedAt: 5000, telopIsolated: true })
})
it('keeps the session when it was saved after telop isolation', async () => {
  const { conv } = await legacy({ telopIsolated: true }, true)
  expect(conv.sessionStartedAt).toBe(100)
})
it('does not move other conversations without the option', async () => {
  const { conv } = await legacy({}, undefined)
  expect(conv.sessionStartedAt).toBe(100)
})
it('moves strictly forward even if the clock is behind the saved session', async () => {
  const { conv } = await legacy({ sessionStartedAt: 9000 }, true)
  expect(conv.sessionStartedAt).toBe(9001)
})
