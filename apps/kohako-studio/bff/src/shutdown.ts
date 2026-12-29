import type { Server, ServerResponse } from 'node:http'

/**
 * BOXP-1422: 止める合図を受けた後の終わり方（Projects/kohako-home/image-split-spec.md の 7）。
 * 入替は旧 Pod の終了を待つので、長い待ち受けや使い回しの接続で終了を延ばさない。
 */
export function createShutdown(o: {
  server: Server
  /** 長い待ち受けをすぐ返させる。 */
  drain: () => void
  flush: (() => unknown)[]
  /** flush が済むか打ち切られた後に書き出すもの。前が終わらなくても必ず始める。 */
  flushLast?: () => unknown
  exit: () => void
  onError: (message: string) => void
  /** 処理中の要求を待つ上限と、書き出し（先・最後）を待つ上限。合わせて Pod の猶予（30 秒）より短くする。 */
  drainMs?: number
  flushMs?: number
  flushLastMs?: number
}) {
  let closing = false
  const active = new Set<ServerResponse>()
  const closeAfter = (res: ServerResponse) => {
    if (res.headersSent) res.once('finish', () => res.req.socket.end())
    else res.setHeader('connection', 'close')
  }
  o.server.prependListener('request', (_req, res) => {
    active.add(res)
    res.once('close', () => active.delete(res))
    if (closing) closeAfter(res)
  })

  const flushAll = async () => {
    const run = (f?: () => unknown) =>
      Promise.resolve()
        .then(f)
        .catch(() => o.onError('flush failed during shutdown'))
    const within = async (work: Promise<unknown>, ms: number) => {
      let timer: NodeJS.Timeout | undefined
      const limit = new Promise<void>((resolve) => {
        timer = setTimeout(() => {
          o.onError('flush timed out during shutdown')
          resolve()
        }, ms)
      })
      await Promise.race([work, limit])
      clearTimeout(timer)
    }
    await within(Promise.all(o.flush.map(run)), o.flushMs ?? 4_000)
    await within(run(o.flushLast), o.flushLastMs ?? 1_000)
    o.exit()
  }

  return () => {
    if (closing) return o.exit()
    closing = true
    for (const res of active) closeAfter(res)
    // 接続を切ると close の知らせが来るので、書き出しは必ずこの 1 か所から始まる。
    const timeout = setTimeout(() => o.server.closeAllConnections(), o.drainMs ?? 20_000)
    o.server.close(() => {
      clearTimeout(timeout)
      void flushAll()
    })
    o.drain()
    o.server.closeIdleConnections()
  }
}
