// BOXP-1422: BFF の終わり方。期待値は Obsidian の Projects/kohako-home/image-split-spec.md の 7 から取る。
import { Agent, createServer, request, type RequestListener } from 'node:http'
import { afterEach, expect, it, vi } from 'vitest'
import { createShutdown } from './shutdown.js'

const cleanup: (() => void)[] = []
afterEach(() => {
  for (const f of cleanup.splice(0)) f()
})

async function setup(listener: RequestListener, o: Partial<Parameters<typeof createShutdown>[0]> = {}) {
  const server = createServer(listener)
  const log: string[] = []
  const exit = vi.fn(() => void log.push('exit'))
  const shutdown = createShutdown({
    server,
    drain: () => void log.push('drain'),
    flush: [async () => void log.push('flush')],
    exit,
    onError: (m) => void log.push(m),
    ...o,
  })
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r))
  const agent = new Agent({ keepAlive: true, maxSockets: 1 })
  cleanup.push(() => {
    agent.destroy()
    server.closeAllConnections()
    server.close()
  })
  const { port } = server.address() as { port: number }
  const get = () =>
    new Promise<{ status?: number; connection?: string }>((resolve, reject) => {
      request({ port, host: '127.0.0.1', agent }, (res) => {
        res.resume().on('end', () => resolve({ status: res.statusCode, connection: res.headers.connection }))
      })
        .on('error', reject)
        .end()
    })
  return { shutdown, exit, log, get }
}

it('処理中の要求は応答を返してから、書き出して終わる。その応答は接続を閉じる', async () => {
  let finish = () => {}
  const arrived = Promise.withResolvers<void>()
  const s = await setup((_req, res) => {
    finish = () => void res.writeHead(200, { 'content-type': 'text/plain' }).end('ok')
    arrived.resolve()
  })
  const pending = s.get()
  await arrived.promise
  s.shutdown()
  await new Promise((r) => setTimeout(r, 50))
  expect(s.log).toEqual(['drain'])
  finish()
  expect(await pending).toEqual({ status: 200, connection: 'close' })
  await vi.waitFor(() => expect(s.log).toEqual(['drain', 'flush', 'exit']))
})

it('長い待ち受けを返した後、同じ接続に次の要求が入り続けない', async () => {
  let release = () => {}
  const arrived = Promise.withResolvers<void>()
  let requests = 0
  const s = await setup(
    (_req, res) => {
      requests++
      release = () => void res.writeHead(204).end()
      arrived.resolve()
    },
    { drain: () => release() },
  )
  const first = s.get()
  await arrived.promise
  s.shutdown()
  expect(await first).toEqual({ status: 204, connection: 'close' })
  await expect(s.get()).rejects.toThrow()
  expect(requests).toBe(1)
  await vi.waitFor(() => expect(s.exit).toHaveBeenCalledTimes(1))
})

it('上限まで終わらない要求は接続を切り、書き出してから終わる', async () => {
  const arrived = Promise.withResolvers<void>()
  const s = await setup(() => arrived.resolve(), { drainMs: 50 })
  const pending = s.get().catch((e: NodeJS.ErrnoException) => e.code)
  await arrived.promise
  s.shutdown()
  expect(await pending).toBe('ECONNRESET')
  await vi.waitFor(() => expect(s.log).toEqual(['drain', 'flush', 'exit']))
})

it('書き出しの 1 つが失敗しても残りを書き出し、終わらない書き出しは上限で打ち切る', async () => {
  const done = vi.fn()
  const s = await setup((_req, res) => void res.end(), {
    flushMs: 50,
    flush: [
      () => {
        throw new Error('sync')
      },
      async () => Promise.reject(new Error('disk')),
      () => undefined,
      async () => done(),
      () => new Promise(() => {}),
    ],
  })
  s.shutdown()
  await vi.waitFor(() => expect(s.exit).toHaveBeenCalledTimes(1))
  expect(done).toHaveBeenCalledTimes(1)
  expect(s.log.filter((m) => m.startsWith('flush'))).toHaveLength(3)
})

it('最後に書き出すものは、ほかの書き出しが（失敗も含めて）済んでから始まる', async () => {
  const order: string[] = []
  const s = await setup((_req, res) => void res.end(), {
    flush: [
      async () => Promise.reject(new Error('disk')),
      async () => {
        await new Promise((r) => setTimeout(r, 30))
        order.push('store')
      },
    ],
    flushLast: async () => void order.push('last'),
  })
  s.shutdown()
  await vi.waitFor(() => expect(s.exit).toHaveBeenCalledTimes(1))
  expect(order).toEqual(['store', 'last'])
})

it('ほかの書き出しが終わらなくても、最後に書き出すものを書き出してから終わる', async () => {
  const s = await setup((_req, res) => void res.end(), {
    flushMs: 50,
    flush: [() => new Promise(() => {})],
    flushLast: async () => {
      await new Promise((r) => setTimeout(r, 30))
      s.log.push('last')
    },
  })
  s.shutdown()
  await vi.waitFor(() => expect(s.exit).toHaveBeenCalledTimes(1))
  expect(s.log).toEqual(['drain', 'flush timed out during shutdown', 'last', 'exit'])
})

it('最後に書き出すものが終わらない時も、上限で打ち切って終わる', async () => {
  const s = await setup((_req, res) => void res.end(), {
    flushLastMs: 50,
    flushLast: () => new Promise(() => {}),
  })
  s.shutdown()
  await vi.waitFor(() => expect(s.log).toEqual(['drain', 'flush', 'flush timed out during shutdown', 'exit']))
})

it('2 回目の合図ではすぐ終わる', async () => {
  const arrived = Promise.withResolvers<void>()
  const s = await setup(() => arrived.resolve())
  s.get().catch(() => {})
  await arrived.promise
  s.shutdown()
  expect(s.exit).not.toHaveBeenCalled()
  s.shutdown()
  expect(s.exit).toHaveBeenCalledTimes(1)
})
