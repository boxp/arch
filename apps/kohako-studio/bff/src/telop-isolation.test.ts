// BOXP-1201（仕様 vault crystal701-clock-spec §7.13）: ひとことを家の会話から切り離す。
// 期待値は §7.13.2 の表から取る。データはすべて合成（実際の会話・座標・資格情報は使わない）。
// 偽の Hermes は上流の圧縮を「同じセッションの過去の user 行のどれでも『進行中の依頼』として再掲しうる」最悪の場合として真似る
// （上流がどの行を選ぶかは再現できなかったため、選び方に依らない性質だけを確かめる）。
import { it, expect } from 'vitest'
import { createServer } from 'node:http'
import { mkdtemp, readFile, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createApp } from './app.js'
import { createConversation } from './conversation.js'
import type { createHermes } from './hermes.js'

const H = 3600
const S0 = Date.UTC(2026, 11, 12, 1, 0, 0) / 1000
const TELOP_HEAD = '[System] Crystal701 のひとこと依頼（'
const OWNER_MARK = '合成の本人依頼'
const HOME = /^kohako-web-[0-9a-z]{6,12}$/

type Run = { session: string; text: string; restatable: string[] }

function harness(conversations?: Parameters<typeof createApp>[0]['conversations']) {
  let clock = (S0 - 600) * 1000
  const runs: Run[] = []
  // セッションごとに Hermes へ届いた user 行（会話の記録）
  const history = new Map<string, string[]>()
  const pendingOwner: (() => void)[] = []
  const pendingTelop: (() => void)[] = []
  const hermes = {
    run: (_id: string, text: string, session: string, ...rest: unknown[]) => {
      const onRun = rest[3] as ((id: string) => void) | undefined
      const prior = history.get(session) ?? []
      // 圧縮の真似: この turn の途中で、同じセッションの過去の user 行（と今の行）のどれかが「進行中の依頼」として再掲されうる。
      runs.push({ session, text, restatable: [...prior, text] })
      history.set(session, [...prior, text])
      onRun?.(`run-${runs.length}`)
      return new Promise((resolve) => {
        if (text.startsWith(TELOP_HEAD))
          pendingTelop.push(() =>
            resolve({
              status: 'done',
              text: '番号: 1\n種類: AI\n名前: 合成\n1: 合成の記事です。',
              model: 'gpt-6.2-sol',
            }),
          )
        else pendingOwner.push(() => resolve({ status: 'done', text: '合成の本人への返事' }))
      })
    },
    approve: async () => 'ok',
    stop: async () => 'ok',
    events: async () => true,
  } as unknown as ReturnType<typeof createHermes>
  const app = createApp({
    authenticate: async (h) => (h.authorization === 'owner' ? 'owner' : h.authorization === 'telop' ? 'telop' : null),
    hermes,
    telop: true,
    now: () => clock,
    ...(conversations ? { conversations } : {}),
  })
  const server = createServer(app)
  const ready = new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  const call = async (who: string, method: string, path: string, body?: unknown) => {
    await ready
    const port = (server.address() as { port: number }).port
    return fetch(`http://127.0.0.1:${port}/kohako/api/v1/${path}`, {
      method,
      headers: { authorization: who, 'content-type': 'application/json' },
      ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    })
  }
  const tick = async () => {
    for (let i = 0; i < 4; i++) await new Promise((r) => setTimeout(r, 2))
  }
  let n = 0
  let slot = S0
  const telopCalls: Promise<Response>[] = []
  const ops = {
    owner: async () => {
      clock += 60_000
      n++
      await call('owner', 'POST', 'messages', {
        requestId: `owner-${String(n).padStart(4, '0')}`,
        kind: 'text',
        text: `${OWNER_MARK} ${n}`,
        expiresAt: clock + 60_000,
      })
      await tick()
    },
    ownerDone: async () => {
      pendingOwner.shift()?.()
      await tick()
    },
    telop: async () => {
      // 次の slot の 10 分前（本人の最後の発言から 3 分以上たつ）
      slot += H
      clock = (slot - 600) * 1000
      telopCalls.push(
        call('telop', 'POST', 'telop/generate', {
          slot,
          news: ['1. 合成ニュース・12月12日: 合成の題'],
          material: ['合成の材料。'],
          recent: [],
        }),
      )
      await tick()
    },
    telopDone: async () => {
      pendingTelop.shift()?.()
      await tick()
    },
  }
  return {
    runs,
    ops,
    call,
    drain: async () => {
      while (pendingOwner.length || pendingTelop.length) {
        pendingOwner.shift()?.()
        pendingTelop.shift()?.()
        await tick()
      }
      return Promise.all(telopCalls)
    },
    close: () => new Promise<void>((r) => server.close(() => r())),
  }
}

/** §7.13.2 の性質（どの並びでも）: 家の会話に時計の依頼が無く、ひとことの専用セッションに本人の文が無い。 */
function checkIsolation(runs: Run[]) {
  for (const r of runs) {
    if (r.text.startsWith(TELOP_HEAD)) {
      expect(r.session).toMatch(/^kohako-web-telop-[0-9a-z]+$/)
      expect(r.session).not.toMatch(HOME)
      // ひとことの turn で再掲されうる行は同じ slot のひとこと依頼だけ（本人の会話の中身が時計に出ない）
      for (const x of r.restatable) {
        expect(x.startsWith(TELOP_HEAD)).toBe(true)
        expect(x).not.toContain(OWNER_MARK)
      }
    } else {
      expect(r.session).toMatch(HOME)
      // 本人の turn で再掲されうる行に時計の依頼が無い（自動入力を本人の指示にしない）
      for (const x of r.restatable) expect(x.includes(TELOP_HEAD)).toBe(false)
    }
  }
}

it('§7.13.2: 本人の発言・本人の終わり・ひとこと・ひとことの終わりを深さ 4 まで全部並べても、家の会話と時計は混ざらない', async () => {
  const names = ['owner', 'ownerDone', 'telop', 'telopDone'] as const
  const seqs: (typeof names)[number][][] = [[]]
  for (let d = 0; d < 4; d++) seqs.splice(0, seqs.length, ...seqs.flatMap((s) => names.map((x) => [...s, x])))
  let overlapped = 0
  for (const seq of seqs) {
    const h = harness()
    try {
      for (const op of seq) await h.ops[op]()
      const results = await h.drain()
      for (const r of results) expect([200, 429]).toContain(r.status)
      checkIsolation(h.runs)
      // ひとことが走っている間に本人の発言が走った並びがあることも確かめる（重なりを本当に試している）
      const ti = h.runs.findIndex((r) => r.text.startsWith(TELOP_HEAD))
      if (ti >= 0 && h.runs.slice(ti + 1).some((r) => !r.text.startsWith(TELOP_HEAD))) overlapped++
    } finally {
      await h.close()
    }
  }
  expect(seqs.length).toBe(256)
  expect(overlapped).toBeGreaterThan(0)
}, 60_000)

it('§7.13.2: BFF の再起動（restore）をまたいでも、家の会話の保存ファイルと記録に時計の依頼・文面が載らない', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'kohako-1201-'))
  try {
    let clock = (S0 - 600) * 1000
    const make = () => {
      const hermesStub = {} as ReturnType<typeof createHermes>
      return createConversation({ now: () => clock, hermes: hermesStub, prefix: 'kohako-web', store: dir })
    }
    // 1 回目の BFF: 本人の発言とひとこと
    const h1 = harness({ owner: make() } as unknown as Parameters<typeof createApp>[0]['conversations'])
    // 家の会話は保存ファイルつきの本物。ひとことは createApp の telop 経路（偽の Hermes）で走らせる。
    try {
      await h1.ops.telop()
      await h1.drain()
    } finally {
      await h1.close()
    }
    clock += 60_000
    const restored = make()
    await restored.restore()
    await restored.flush()
    const file = await readFile(join(dir, 'conversations-kohako-web.json'), 'utf8').catch(() => '')
    expect(file.includes('Crystal701')).toBe(false)
    expect(file.includes('合成の記事')).toBe(false)
    expect(restored.busy()).toBe(false)
    checkIsolation(h1.runs)
    expect(h1.runs.map((r) => r.session)).toEqual([`kohako-web-telop-${(S0 + H).toString(36)}`])
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})
