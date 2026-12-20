/**
 * BOXP-1322 TD-01: コハコ専用の声の候補の試聴ページ（HTML 1 ファイル。音源・重み・辞書・WASM を内蔵）。
 * 学習した重みと音声は公開リポジトリ・公開イメージに置けないので、BFF の非公開の保存領域にだけ置く。
 * ページは家と同じ origin で動くため、設定（Git で確かめた SHA-256）と違う内容は受け取らない。
 * 決まり: Obsidian Projects/kohako-home/voice-lab-1322-spec.md「本人限定の試聴ページ」。
 */
import { createHash, randomUUID } from 'node:crypto'
import { mkdir, open, readdir, rename, rm } from 'node:fs/promises'
import type { IncomingMessage, ServerResponse } from 'node:http'
import { join } from 'node:path'
import { pipeline } from 'node:stream/promises'

const MAX_BYTES = 64 * 1024 * 1024
/** 内蔵の Worker・WASM・録音（blob）だけを許す。connect-src は default-src 'none' のまま＝どこへも通信しない。 */
const CSP =
  "default-src 'none'; script-src 'unsafe-inline' 'wasm-unsafe-eval' blob:; worker-src blob:; media-src blob:; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

export type VoiceLab = Awaited<ReturnType<typeof createVoiceLab>>
export async function createVoiceLab(dataDir: string | undefined, sha256: string | undefined) {
  if (!dataDir) return undefined
  const dir = join(dataDir, 'voice-lab')
  if (!sha256) {
    await rm(dir, { recursive: true, force: true })
    return undefined
  }
  const name = `${sha256}.html`
  await mkdir(dir, { recursive: true, mode: 0o700 })
  // 前の版と、停止で残った書きかけを消す。
  for (const old of await readdir(dir)) if (old !== name) await rm(join(dir, old), { recursive: true, force: true })
  return {
    /** 置いてあれば開いて返す。閉じるのは読み出しの stream。 */
    open: async () => {
      try {
        const file = await open(join(dir, name), 'r')
        return { file, size: (await file.stat()).size }
      } catch (e) {
        if ((e as NodeJS.ErrnoException).code === 'ENOENT') return undefined
        throw e
      }
    },
    /** 別名に書き、SHA-256 が一致した時だけ置き換える。 */
    put: async (body: AsyncIterable<Buffer>) => {
      const tmp = join(dir, `${randomUUID()}.tmp`)
      try {
        const hash = createHash('sha256'),
          file = await open(tmp, 'wx', 0o600)
        try {
          for await (const chunk of body) {
            hash.update(chunk)
            await file.writeFile(chunk)
          }
          await file.sync()
        } finally {
          await file.close()
        }
        if (hash.digest('hex') !== sha256) return false
        await rename(tmp, join(dir, name))
        return true
      } finally {
        await rm(tmp, { force: true })
      }
    },
  }
}

export async function handleVoiceLab(
  req: IncomingMessage,
  res: ServerResponse,
  principal: string,
  lab: VoiceLab,
  json: (status: number, data: unknown) => void,
) {
  if (principal !== 'owner' && principal !== 'verifier') return json(403, { error: 'forbidden' })
  if (!lab) return json(404, { error: 'not_found' })
  if (req.method === 'GET') {
    const page = await lab.open()
    if (!page) return json(404, { error: 'not_found' })
    res.writeHead(200, {
      'content-type': 'text/html; charset=utf-8',
      'content-length': page.size,
      'cache-control': 'private, no-store, no-transform',
      'content-security-policy': CSP,
      'x-content-type-options': 'nosniff',
      'referrer-policy': 'no-referrer',
      'x-robots-tag': 'noindex',
    })
    // 途中で閉じられた時は応答を打ち切るだけ（見出しは送信済み）。
    return await pipeline(page.file.createReadStream(), res).catch(() => {
      res.destroy()
    })
  }
  if (req.method !== 'PUT') return json(405, { error: 'method_not_allowed' })
  if (principal !== 'verifier') return json(403, { error: 'forbidden' })
  const length = req.headers['content-length']
  if (length === undefined) return json(411, { error: 'length_required' })
  if (Number(length) > MAX_BYTES) return json(413, { error: 'too_large' })
  return (await lab.put(req)) ? json(201, { status: 'ok' }) : json(400, { error: 'sha256_mismatch' })
}
