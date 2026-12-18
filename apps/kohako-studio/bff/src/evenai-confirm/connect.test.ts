// BOXP-1308: Even AI の「声の確認」の門を、家 BFF 本番の承認経路へつないだ時の隔離検証。
// 期待値は仕様（Obsidian の Projects/kohako-even-g2/evenai-confirm-spec.md「本番の承認経路へのつなぎ」の決まり L1〜L10 と
// 具体例 L-1〜L-16）から取る。実装を読んで写さない。
// 組み立て: 本番の createApp・会話（conversation.ts）・台帳（gate-ledger.ts）・ファイル保存を server.ts と同じ形で組み、
// Hermes だけを模擬にする（プロセスの中の関数。通信しない）。門は app.ts に配線していないので、試験が門の関数を直接呼ぶ
// （配線するときの口 a・b の代わり）。依頼・実行内容はすべて架空。
import { existsSync, readFileSync } from 'node:fs'
import { mkdtemp, rm } from 'node:fs/promises'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterEach, expect, it, vi } from 'vitest'
import { createApp } from '../app.js'
import { createConversation } from '../conversation.js'
import * as gates from '../gate-ledger.js'
import type { createHermes } from '../hermes.js'
import { CONFIRM_TEXT, createEvenConfirmGate } from './gate.js'
import { createHomeLink, fileStorage, promptFor, tapApprovals } from './home-link.js'

type Asked = { requestId?: string; generation?: number; description: string; command: string; choices: string[] }
type OnApproval = (runId: string, a: Asked | null) => void
type Result = { status: 'done'; text: string } | { status: 'failed' | 'unknown'; error: string }

const REASON = 'Task Board の変更'
const COMMAND = 'bb task-board.bb move BOXP-1 Ready'
const PROMPT = [
  `【操作の確認】${REASON}`,
  `実行内容: ${COMMAND}`,
  '許可は「承認 4821」、やめるなら「拒否」。3分以内。家の画面でもできます。',
].join('\n')
const FILE = 'evenai-confirm.json'

/**
 * 模擬の Hermes。run と承認待ちは家 BFF の再起動をまたいで残る（Hermes は別のプロセスなので）。
 * 承認は、待っている承認 id・generation に一致した 1 回だけ受け取る（2 回目は not_pending）。
 */
function fakeHermes() {
  const runs = new Map<string, { pending?: Asked; result?: Result }>()
  /** いま動いている家 BFF が付けた聞き手。再起動（detach）で外れる。 */
  let listeners = new Map<string, { onApproval?: OnApproval; settle: (r: Result) => void }>()
  const texts: string[] = []
  const delivered: { runId: string; choice: string; requestId?: string }[] = []
  const approveCalls: string[] = []
  const control = {
    /** 次の approve は、受け取った後に返事をしない（返事の前に家 BFF が落ちる場面）。 */
    hangApprove: false,
    /** approve が Hermes に届く直前に呼ぶ（台帳の先書きを確かめる）。 */
    beforeApprove: (() => undefined) as () => void,
    /** 再起動後の追い直し（watch）で、待っている承認をすぐ知らせるか。false なら renotify を呼ぶまで知らせない。 */
    autoRenotify: true,
  }
  let n = 0
  const attach = (runId: string, onApproval?: OnApproval) => {
    const run = runs.get(runId) ?? {}
    runs.set(runId, run)
    return new Promise<Result>((settle) => {
      listeners.set(runId, { onApproval, settle })
      if (run.result) settle(run.result)
    })
  }
  const notify = (runId: string) => listeners.get(runId)?.onApproval?.(runId, runs.get(runId)?.pending ?? null)
  const hermes = {
    run: (
      id: string,
      input: unknown,
      _session: string,
      _instructions: string,
      onApproval: OnApproval,
      _retry: unknown,
      onRun: (runId: string) => void,
    ) => {
      texts.push(typeof input === 'string' ? input : JSON.stringify(input))
      onRun(`run-${id}`)
      return attach(`run-${id}`, onApproval)
    },
    watch: (runId: string, onApproval?: OnApproval) => {
      const done = attach(runId, onApproval)
      if (control.autoRenotify && runs.get(runId)?.pending) queueMicrotask(() => notify(runId))
      return done
    },
    approve: async (runId: string, choice: string, requestId?: string, generation?: number) => {
      approveCalls.push(choice)
      control.beforeApprove()
      const run = runs.get(runId)
      if (!run?.pending || run.pending.requestId !== requestId || run.pending.generation !== generation)
        return 'not_pending' as const
      delivered.push({ runId, choice, requestId })
      run.pending = undefined
      if (control.hangApprove) return new Promise<'ok'>(() => undefined)
      queueMicrotask(() => notify(runId))
      return 'ok' as const
    },
    stop: async () => 'ok' as const,
  } as unknown as ReturnType<typeof createHermes>
  return {
    hermes,
    control,
    texts,
    delivered,
    approveCalls,
    onces: () => delivered.filter((d) => d.choice === 'once'),
    /** run が承認を求める（家 BFF が run を作り終えるのを待ってから）。 */
    async ask(id: string, over: Partial<Asked> = {}) {
      const run = await vi.waitFor(() => {
        const r = runs.get(`run-${id}`)
        if (!r) throw Error(`no run for ${id}`)
        return r
      })
      n++
      run.pending = {
        requestId: `ap-${n}`,
        generation: 1,
        description: REASON,
        command: COMMAND,
        choices: ['once', 'deny'],
        ...over,
      }
      notify(`run-${id}`)
    },
    renotify: (id: string) => notify(`run-${id}`),
    done(id: string, text: string) {
      const run = runs.get(`run-${id}`)
      if (!run) throw Error(`no run for ${id}`)
      run.pending = undefined
      run.result = { status: 'done', text }
      listeners.get(`run-${id}`)?.settle(run.result)
    },
    /** 家 BFF が落ちた: 聞き手が全部外れる。run と承認待ちは残る。 */
    detach() {
      listeners = new Map()
    },
  }
}

type Boot = Awaited<ReturnType<typeof boot>>
const live: { close: () => Promise<void> }[] = []
const dirs: string[] = []
afterEach(async () => {
  await Promise.all(live.splice(0).map((b) => b.close()))
  await Promise.all(dirs.splice(0).map((dir) => rm(dir, { recursive: true, force: true })))
  vi.restoreAllMocks()
})

async function world(codes: string[] = ['4821', '7305', '1188']) {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-evenai-confirm-'))
  dirs.push(dir)
  return { dir, h: fakeHermes(), clock: { now: Date.parse('2026-12-18T04:00:00Z') }, codes: [...codes] }
}
type World = Awaited<ReturnType<typeof world>>

/**
 * 家 BFF を 1 回起動する（server.ts と同じ組み立て＋まだ配線していない門）。同じ world でもう一度呼ぶと再起動になる。
 * enabled: 門のスイッチ。本番の既定と同じく、指定しなければ無効。
 */
async function boot(w: World, o: { enabled?: boolean } = {}) {
  vi.spyOn(console, 'log').mockImplementation(() => {})
  const now = () => w.clock.now
  const ledger = gates.createGateLedger({ store: w.dir, now, hermes: w.h.hermes, probeMs: 0 })
  await gates.openLedger(ledger, { store: w.dir, now, replies: () => [] })
  // つなぎ L2: Even の会話の Hermes client にだけ写し取りをかぶせる。
  const tap = tapApprovals(w.h.hermes)
  const conv = (prefix: string, hermes: ReturnType<typeof createHermes>, ignoreOrigin?: 'evenai') =>
    createConversation({
      now,
      hermes,
      prefix,
      store: w.dir,
      sweepMs: 0,
      activityDrainMs: 0,
      cancelSettleMs: 50,
      ignoreOrigin,
      ledger,
    })
  const conversations = {
    owner: conv('kohako-web', w.h.hermes, 'evenai'),
    verifier: createConversation({ now, hermes: w.h.hermes, prefix: 'kohako-verify', sweepMs: 0 }),
    evenai: conv('kohako-web-evenai', tap.hermes),
  }
  await Promise.all([conversations.owner.restore(), conversations.evenai.restore()])
  ledger.track(
    ({ conv: c, requestId }) =>
      (c === 'kohako-web' ? conversations.owner : c === 'kohako-web-evenai' ? conversations.evenai : undefined)?.get(
        requestId,
      )?.status === 'pending',
  )
  const server = createServer(
    createApp({
      authenticate: async (x) =>
        ['owner', 'evenai'].includes(String(x.authorization)) ? (x.authorization as 'owner' | 'evenai') : null,
      hermes: w.h.hermes,
      conversations,
      ledger,
      now,
    }),
  )
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  const base = `http://127.0.0.1:${(server.address() as { port: number }).port}/kohako/api/v1/`
  const call = async (who: string, path: string, body?: object) => {
    const res = await fetch(base + path, {
      method: body ? 'POST' : 'GET',
      headers: { authorization: who, 'content-type': 'application/json' },
      ...(body ? { body: JSON.stringify(body) } : {}),
    })
    // biome-ignore lint/suspicious/noExplicitAny: 試験では応答の中身を緩く読む
    return { status: res.status, body: (await res.json()) as Record<string, any> }
  }
  // 門の記録ファイル。crashAt が true を返した保存の直後に家 BFF が落ちる（その先へ進まない）。
  const file = fileStorage(join(w.dir, FILE))
  const crash = { at: undefined as ((saved: string) => boolean) | undefined, done: false }
  const home = createHomeLink({ conv: conversations.evenai, raw: tap.raw })
  const logs: string[] = []
  const gate = createEvenConfirmGate({
    home,
    storage: {
      load: () => file.load(),
      async save(text) {
        await file.save(text)
        if (crash.at?.(text)) {
          crash.done = true
          w.h.detach()
          await new Promise(() => undefined)
        }
      },
    },
    enabled: o.enabled,
    now,
    newCode: () => w.codes.shift() ?? '0000',
    log: (line) => logs.push(line),
  })
  let seq = 0
  const b = {
    call,
    conversations,
    ledger,
    gate,
    home,
    crash,
    logs,
    msg: (requestId: string, text: string) => ({ requestId, kind: 'text', text, expiresAt: w.clock.now + 60_000 }),
    /** 模擬の adapter（配線するときの口 a）: 発言をまず門に渡し、門が「家へ送る」と答えたら今までどおり POST messages。 */
    async says(text: string, requestId = `evenai-say-${++seq}`.padEnd(16, '0')) {
      const r = await gate.onUtterance(text)
      if (r.status !== 'forward') return r
      const res = await call('evenai', 'messages', b.msg(requestId, text))
      return {
        status: res.status === 202 ? ('forwarded' as const) : res.status === 429 ? ('busy' as const) : res.status,
      }
    },
    /** 模擬の adapter（口 b）: GET で承認待ちを見たら、その依頼と approvalId で番号を頼む。 */
    async prompt(requestId: string) {
      const seen = (await call('evenai', `requests/${requestId}`)).body
      if (seen.status !== 'approval') return { status: 'home' as const, text: CONFIRM_TEXT.home }
      return promptFor(gate, home, { requestId, approvalId: seen.approval.approvalId })
    },
    /** 家の画面: Even の承認待ち（確認待ち欄）。 */
    async homeCards() {
      return (await call('owner', 'evenai/approvals')).body.items as {
        requestId: string
        status: string
        approval?: { approvalId: string }
      }[]
    },
    /** 家の画面（本人）の「一度だけ許可／拒否」。 */
    async ownerDecides(requestId: string, choice: 'once' | 'deny') {
      const card = (await b.homeCards()).find((c) => c.requestId === requestId)
      return call('owner', 'approvals', { requestId, approvalId: card?.approval?.approvalId, choice })
    },
    /** 家 BFF を落とす（保存済みのファイルと Hermes だけが残る）。 */
    async down() {
      w.h.detach()
      await ledger.flush()
      server.closeAllConnections()
      await new Promise<void>((r) => server.close(() => r()))
    },
    close: async () => {
      await ledger.flush()
      server.closeAllConnections()
      await new Promise<void>((r) => server.close(() => r()))
    },
  }
  live.push(b)
  return b
}

/** Even から依頼を出し、承認待ちになり、眼鏡に確認の文面が出るところまで。 */
async function open(w: World, b: Boot, id = 'evenai-0001', over: Partial<Asked> = {}) {
  expect((await b.call('evenai', 'messages', b.msg(id, 'BOXP-1 を Ready にして'))).status).toBe(202)
  await w.h.ask(id, over)
  await vi.waitFor(async () => expect((await b.call('evenai', `requests/${id}`)).body.status).toBe('approval'))
  return b.prompt(id)
}
const waitCard = (b: Boot, id = 'evenai-0001') =>
  vi.waitFor(async () => expect((await b.homeCards()).find((c) => c.requestId === id)?.status).toBe('approval'))
const saved = (w: World) => JSON.parse(readFileSync(join(w.dir, FILE), 'utf8'))

it('L-1: 「承認＋番号」で Hermes に許可が 1 回届き、台帳に先に書かれ、依頼の続きが Even に返る', async () => {
  const w = await world()
  const b = await boot(w, { enabled: true })
  expect(await open(w, b)).toEqual({ status: 'prompt', text: PROMPT })
  let ledgerAtSend = ''
  w.h.control.beforeApprove = () => {
    ledgerAtSend = readFileSync(join(w.dir, gates.LEDGER_FILE), 'utf8')
  }
  expect(await b.says('承認 4821')).toEqual({ status: 'approved', requestId: 'evenai-0001' })
  expect(w.h.delivered).toEqual([{ runId: 'run-evenai-0001', choice: 'once', requestId: 'ap-1' }])
  expect(
    JSON.parse(ledgerAtSend).rows.filter(
      (r: { kind: string; conv: string; requestId: string }) =>
        r.kind === 'once' && r.conv === 'kohako-web-evenai' && r.requestId === 'evenai-0001',
    ),
  ).toHaveLength(1)
  w.h.done('evenai-0001', 'Ready にしました')
  await vi.waitFor(async () =>
    expect((await b.call('evenai', 'requests/evenai-0001')).body).toMatchObject({
      status: 'done',
      reply: { text: 'Ready にしました' },
    }),
  )
  // コハコ（モデル）へ送られたのは最初の依頼だけ。「承認＋番号」は渡っていない。
  expect(w.h.texts).toHaveLength(1)
  expect(w.h.texts.join('\n')).not.toContain('承認')
  // 決まり 13: ログに番号・実行内容を出さない。
  for (const line of b.logs) expect(line).not.toMatch(/4821|task-board/)
})

it('L-2: 同じ「承認＋番号」が同時に 2 つ届いても、許可は 1 回で、どちらも家（コハコ）へ送られない', async () => {
  const w = await world()
  const b = await boot(w, { enabled: true })
  await open(w, b)
  const results = await Promise.all([b.says('承認 4821'), b.says('承認 4821')])
  expect(results.map((r) => r.status).sort()).toEqual(['approved', 'no_pending'])
  expect(w.h.onces()).toHaveLength(1)
  expect(w.h.approveCalls).toEqual(['once'])
  expect(w.h.texts).toHaveLength(1)
})

it('L-3: 「承認＋番号」と家の画面の「一度だけ許可」が同時でも、Hermes に届く許可は 1 回', async () => {
  const w = await world()
  const b = await boot(w, { enabled: true })
  await open(w, b)
  const [even, owner] = await Promise.all([b.says('承認 4821'), b.ownerDecides('evenai-0001', 'once')])
  expect(owner.status).toBe(200)
  expect(['approved', 'failed', 'no_pending']).toContain(even.status)
  expect(w.h.onces()).toHaveLength(1)
  expect(w.h.approveCalls).toEqual(['once'])
})

it('L-4: 家の画面で先に拒否したら、「承認＋番号」は確認待ちなしで、許可は 0 回', async () => {
  const w = await world()
  const b = await boot(w, { enabled: true })
  await open(w, b)
  expect((await b.ownerDecides('evenai-0001', 'deny')).status).toBe(200)
  expect((await b.says('承認 4821')).status).toBe('no_pending')
  expect(w.h.delivered.map((d) => d.choice)).toEqual(['deny'])
  expect(w.h.texts).toHaveLength(1)
})

it('L-5: 番号が出た後に再起動すると番号は失効し、同じ承認待ちに出し直さない。家の画面では許可できる', async () => {
  const w = await world()
  const first = await boot(w, { enabled: true })
  await open(w, first)
  const oldCard = (await first.homeCards())[0].approval?.approvalId
  await first.down()
  const b = await boot(w, { enabled: true })
  await waitCard(b)
  // 家 BFF の approvalId は作り直されている（つなぐ先でわかったこと）。
  expect((await b.homeCards())[0].approval?.approvalId).not.toBe(oldCard)
  expect((await b.says('承認 4821')).status).toBe('no_pending')
  expect(w.h.texts).toHaveLength(1)
  expect(await b.prompt('evenai-0001')).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
  expect((await b.says('承認 7305')).status).toBe('no_pending')
  expect(w.h.onces()).toHaveLength(0)
  expect((await b.ownerDecides('evenai-0001', 'once')).status).toBe(200)
  expect(w.h.onces()).toHaveLength(1)
})

it('L-5: 再起動の直後、承認待ちを見直す前に発言が届いても、後で同じ承認待ちに番号を出し直さない', async () => {
  const w = await world()
  const first = await boot(w, { enabled: true })
  await open(w, first)
  await first.down()
  w.h.control.autoRenotify = false
  const b = await boot(w, { enabled: true })
  // まだ家 BFF は承認待ちを見ていない（Even の依頼は進行中なので、発言は家へ送られても busy）。
  expect((await b.says('承認 4821')).status).toBe('no_pending')
  expect((await b.says('いま何時？')).status).toBe('busy')
  w.h.renotify('evenai-0001')
  await waitCard(b)
  expect(await b.prompt('evenai-0001')).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
  expect(saved(w).issued).toHaveLength(1)
  expect(w.h.onces()).toHaveLength(0)
})

it('L-6: 「使った」を保存した直後に落ちると、許可は届かず、番号は戻らない。家の画面で許可できる', async () => {
  const w = await world()
  const first = await boot(w, { enabled: true })
  await open(w, first)
  first.crash.at = (text) => JSON.parse(text).record?.state === 'dead'
  void first.says('承認 4821')
  await vi.waitFor(() => expect(first.crash.done).toBe(true))
  await first.down()
  expect(w.h.approveCalls).toEqual([])
  const b = await boot(w, { enabled: true })
  await waitCard(b)
  expect((await b.says('承認 4821')).status).toBe('no_pending')
  expect(w.h.onces()).toHaveLength(0)
  expect((await b.ownerDecides('evenai-0001', 'once')).status).toBe(200)
  expect(w.h.onces()).toHaveLength(1)
})

it('L-7: Hermes が許可を受け取った後、返事の前に落ちても、許可は 1 回のままで、台帳の排他が残る', async () => {
  const w = await world()
  const first = await boot(w, { enabled: true })
  await open(w, first)
  w.h.control.hangApprove = true
  void first.says('承認 4821')
  await vi.waitFor(() => expect(w.h.onces()).toHaveLength(1))
  await first.down()
  w.h.control.hangApprove = false
  const b = await boot(w, { enabled: true })
  expect((await b.says('承認 4821')).status).toBe('no_pending')
  expect(w.h.onces()).toHaveLength(1)
  expect(w.h.texts).toHaveLength(1)
  // Even で許可した操作が終わったと確かめられるまで、家の会話の「一度だけ許可」は断られる（BOXP-1074 決まり 5・7）。
  expect((await b.call('owner', 'messages', b.msg('home-0001', '片付けて'))).status).toBe(202)
  await w.h.ask('home-0001', { description: '片付け', command: 'rm /tmp/x' })
  await vi.waitFor(async () => expect((await b.call('owner', 'requests/home-0001')).body.status).toBe('approval'))
  const homeApproval = (await b.call('owner', 'requests/home-0001')).body.approval.approvalId
  const refused = await b.call('owner', 'approvals', {
    requestId: 'home-0001',
    approvalId: homeApproval,
    choice: 'once',
  })
  expect(refused).toMatchObject({ status: 409, body: { error: 'operation_running' } })
  expect(w.h.onces()).toHaveLength(1)
})

it('L-8: 許可・再起動の後の 2 つ目の承認待ちには、前に出した番号と違う番号。前の発言の送り直しは許可にならない', async () => {
  const w = await world(['4821', '4821', '7305'])
  const first = await boot(w, { enabled: true })
  await open(w, first)
  expect((await first.says('承認 4821')).status).toBe('approved')
  await first.down()
  const b = await boot(w, { enabled: true })
  await w.h.ask('evenai-0001', { command: 'bb task-board.bb move BOXP-2 Ready' })
  await waitCard(b)
  const second = await b.prompt('evenai-0001')
  expect(second.status).toBe('prompt')
  expect(second.text).toContain('実行内容: bb task-board.bb move BOXP-2 Ready')
  expect(second.text).toContain('「承認 7305」')
  expect((await b.says('承認 4821')).status).toBe('wrong')
  expect(w.h.onces()).toEqual([{ runId: 'run-evenai-0001', choice: 'once', requestId: 'ap-1' }])
  expect((await b.says('承認 7305')).status).toBe('approved')
  expect(w.h.onces().map((d) => d.requestId)).toEqual(['ap-1', 'ap-2'])
})

it('L-9: 3 つ目の承認待ちで乱数が 2 つ前の番号を出したら作り直す', async () => {
  const w = await world(['4821', '7305', '4821', '1188'])
  const b = await boot(w, { enabled: true })
  await open(w, b)
  expect((await b.says('承認 4821')).status).toBe('approved')
  for (const [command, code] of [
    ['bb task-board.bb move BOXP-2 Ready', '7305'],
    ['bb task-board.bb move BOXP-3 Ready', '1188'],
  ]) {
    await vi.waitFor(async () => expect(await b.homeCards()).toEqual([expect.objectContaining({ status: 'running' })]))
    await w.h.ask('evenai-0001', { command })
    await waitCard(b)
    expect((await b.prompt('evenai-0001')).text).toContain(`「承認 ${code}」`)
    if (code === '7305') expect((await b.says('承認 7305')).status).toBe('approved')
  }
  expect((await b.says('承認 4821')).status).toBe('wrong')
  expect(w.h.onces().map((d) => d.requestId)).toEqual(['ap-1', 'ap-2'])
})

it('L-10: 3 分 1 秒後の「承認＋番号」は確認待ちなし。承認待ちは家に残り、281 秒後は家の画面でも期限切れ', async () => {
  const w = await world()
  const b = await boot(w, { enabled: true })
  await open(w, b)
  w.clock.now += 181_000
  expect((await b.says('承認 4821')).status).toBe('no_pending')
  expect((await b.homeCards()).map((c) => c.status)).toEqual(['approval'])
  w.clock.now += 100_000
  expect((await b.ownerDecides('evenai-0001', 'once')).status).toBe(410)
  expect(w.h.onces()).toHaveLength(0)
})

it('L-11: 家の会話で許可した操作が実行中なら「別の操作の実行中」。許可は届かず、番号は失効し、承認待ちは家に残る', async () => {
  const w = await world()
  const b = await boot(w, { enabled: true })
  expect((await b.call('owner', 'messages', b.msg('home-0001', '片付けて'))).status).toBe(202)
  await w.h.ask('home-0001', { description: '片付け', command: 'rm /tmp/x' })
  await vi.waitFor(async () => expect((await b.call('owner', 'requests/home-0001')).body.status).toBe('approval'))
  const homeApproval = (await b.call('owner', 'requests/home-0001')).body.approval.approvalId
  expect(
    (await b.call('owner', 'approvals', { requestId: 'home-0001', approvalId: homeApproval, choice: 'once' })).status,
  ).toBe(200)
  expect((await open(w, b)).status).toBe('prompt')
  expect(await b.says('承認 4821')).toEqual({ status: 'operation_running', text: CONFIRM_TEXT.operationRunning })
  expect(w.h.onces().map((d) => d.runId)).toEqual(['run-home-0001'])
  expect((await b.says('承認 4821')).status).toBe('no_pending')
  expect((await b.homeCards()).map((c) => c.status)).toEqual(['approval'])
  // 家の操作が終われば、家の画面で許可できる。
  w.h.done('home-0001', '片付けました')
  await vi.waitFor(async () => expect((await b.ownerDecides('evenai-0001', 'once')).status).toBe(200))
  expect(w.h.onces().map((d) => d.runId)).toEqual(['run-home-0001', 'run-evenai-0001'])
})

it('L-12: 台帳に書けなければ許可は届かず、家の画面へ案内。番号は失効し、承認待ちは家に残る', async () => {
  const w = await world()
  const b = await boot(w, { enabled: true })
  await open(w, b)
  vi.spyOn(b.ledger, 'add').mockResolvedValueOnce(false)
  expect(await b.says('承認 4821')).toEqual({ status: 'failed', text: CONFIRM_TEXT.home })
  expect(w.h.approveCalls).toEqual([])
  expect((await b.says('承認 4821')).status).toBe('no_pending')
  expect((await b.homeCards()).map((c) => c.status)).toEqual(['approval'])
  expect((await b.ownerDecides('evenai-0001', 'once')).status).toBe(200)
  expect(w.h.onces()).toHaveLength(1)
})

it('L-13: 門が無効（既定）なら今と同じ。番号なし、発言は家へ、Even の POST approvals は 403、記録ファイルは作られない', async () => {
  const w = await world()
  const b = await boot(w)
  expect(await open(w, b)).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
  expect((await b.says('承認 4821')).status).toBe('busy')
  expect((await b.says('拒否')).status).toBe('busy')
  const card = (await b.homeCards())[0]
  expect(
    (
      await b.call('evenai', 'approvals', {
        requestId: 'evenai-0001',
        approvalId: card.approval?.approvalId,
        choice: 'once',
      })
    ).status,
  ).toBe(403)
  expect(w.h.delivered).toEqual([])
  expect(existsSync(join(w.dir, FILE))).toBe(false)
  // 無効のまま再起動しても同じ。
  await b.down()
  const again = await boot(w)
  await waitCard(again)
  expect(await again.prompt('evenai-0001')).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
  expect(existsSync(join(w.dir, FILE))).toBe(false)
})

it.each([
  ['Hermes の承認 id が無い', { requestId: undefined }],
  ['理由が家の画面で伏字になる', { description: 'password: hunter2 を使う変更' }],
  ['理由が 61 文字', { description: 'あ'.repeat(61) }],
  ['実行内容が 121 文字', { command: `echo ${'abc '.repeat(28)}abcd` }],
] as [string, Partial<Asked>][])('L-14: %s → 固定文。番号なし', async (_name, over) => {
  const w = await world()
  const b = await boot(w, { enabled: true })
  expect(await open(w, b, 'evenai-0001', over)).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
  expect((await b.says('承認 4821')).status).toBe('no_pending')
  expect(existsSync(join(w.dir, FILE))).toBe(false)
  expect(w.h.onces()).toHaveLength(0)
})

it.each([
  ['実行内容に鍵らしい文字列', { command: 'curl -H token=abcdef https://example.invalid' }],
  ['一度だけ許可が選べない', { choices: ['deny'] }],
] as [string, Partial<Asked>][])('L-14: 家の画面で拒否のみになる（%s）なら、番号を出さない', async (_name, over) => {
  const w = await world()
  const b = await boot(w, { enabled: true })
  expect((await b.call('evenai', 'messages', b.msg('evenai-0001', 'つないで'))).status).toBe(202)
  await w.h.ask('evenai-0001', over)
  await vi.waitFor(() => expect(w.h.delivered.map((d) => d.choice)).toEqual(['deny']))
  expect(await b.prompt('evenai-0001')).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
  expect(existsSync(join(w.dir, FILE))).toBe(false)
})

it('L-14: 写し取った原文が無い（再起動の直後など）なら、番号を出さない', async () => {
  const w = await world()
  const b = await boot(w, { enabled: true })
  expect((await b.call('evenai', 'messages', b.msg('evenai-0001', 'BOXP-1 を Ready にして'))).status).toBe(202)
  await w.h.ask('evenai-0001')
  await waitCard(b)
  const blind = createHomeLink({ conv: b.conversations.evenai, raw: () => undefined })
  expect(blind.evenPending()).toMatchObject({ requestId: 'evenai-0001', key: undefined, fullyShown: false })
  const gate = createEvenConfirmGate({ home: blind, storage: fileStorage(join(w.dir, FILE)), enabled: true })
  const card = (await b.homeCards())[0]
  expect(
    await promptFor(gate, blind, { requestId: 'evenai-0001', approvalId: card.approval?.approvalId ?? '' }),
  ).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
})

it('L-15: 家の画面から出した依頼の承認待ちに、門は関与しない', async () => {
  const w = await world()
  const b = await boot(w, { enabled: true })
  expect((await b.call('owner', 'messages', b.msg('home-0001', '片付けて'))).status).toBe(202)
  await w.h.ask('home-0001')
  await vi.waitFor(async () => expect((await b.call('owner', 'requests/home-0001')).body.status).toBe('approval'))
  expect(b.home.evenPending()).toBeUndefined()
  expect(await b.prompt('home-0001')).toEqual({ status: 'home', text: CONFIRM_TEXT.home })
  expect((await b.says('承認 4821')).status).toBe('no_pending')
  expect((await b.says('拒否')).status).toBe('no_pending')
  expect(w.h.delivered).toEqual([])
  expect(existsSync(join(w.dir, FILE))).toBe(false)
})

it('つなぎは本番の BFF に配線されていない（app.ts・server.ts は門を読み込まず、evenai に承認の route は増えていない）', async () => {
  const { evenaiRoute } = await import('../app.js')
  expect(evenaiRoute('POST', 'approvals')).toBe(false)
  expect(evenaiRoute('POST', 'evenai/confirm/prompt')).toBe(false)
  for (const name of ['app.ts', 'server.ts', 'conversation.ts', 'gate-ledger.ts', 'config.ts'])
    expect(readFileSync(new URL(`../${name}`, import.meta.url), 'utf8')).not.toMatch(/evenai-confirm|EvenConfirm/)
})
