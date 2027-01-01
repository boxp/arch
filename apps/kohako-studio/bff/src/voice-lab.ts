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

// BOXP-1348: 本人が試聴した学習後 G。試聴 HTML の差し替え・撤去とは独立させる。
export const VOICE_G_SHA256 = '5975b2484f103572c54a63e9c3823df9bc95ed2b9ef86c8fa3efd63638c39215'
const MAX_BYTES = 64 * 1024 * 1024
/** 内蔵の Worker・WASM・録音（blob）だけを許す。connect-src は default-src 'none' のまま＝どこへも通信しない。 */
const CSP =
  "default-src 'none'; script-src 'unsafe-inline' 'wasm-unsafe-eval' blob:; worker-src blob:; media-src blob:; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

const NO_STORE = 'private, no-store, no-transform'
export type VoiceLab = ReturnType<typeof verifiedFile> | undefined
export async function createVoiceLab(
  dataDir: string | undefined,
  sha256: string | undefined,
  kind: 'voice-lab' | 'voice-g' = 'voice-lab',
): Promise<VoiceLab> {
  if (!dataDir) return undefined
  const dir = join(dataDir, kind)
  if (!sha256) {
    if (kind === 'voice-lab') await rm(dir, { recursive: true, force: true })
    return undefined
  }
  const name = `${sha256}.${kind === 'voice-g' ? 'gguf' : 'html'}`
  await mkdir(dir, { recursive: true, mode: 0o700 })
  // 前の版と、停止で残った書きかけを消す。
  if (kind === 'voice-lab')
    for (const old of await readdir(dir)) if (old !== name) await rm(join(dir, old), { recursive: true, force: true })
  return verifiedFile(
    dir,
    name,
    sha256,
    kind === 'voice-g'
      ? { contentType: 'application/octet-stream', maxBytes: 3101664, cacheControl: NO_STORE }
      : { contentType: 'text/html; charset=utf-8', maxBytes: MAX_BYTES, cacheControl: NO_STORE },
  )
}

/** 決めた SHA-256 の内容だけを受け取り、返す 1 ファイル。 */
export function verifiedFile(
  dir: string,
  name: string,
  sha256: string,
  kind: { contentType: string; maxBytes: number; cacheControl: string },
) {
  return {
    ...kind,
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
  if (principal !== 'owner' && principal !== 'verifier' && principal !== 'device')
    return json(403, { error: 'forbidden' })
  if (!lab) return json(404, { error: 'not_found' })
  if (req.method === 'GET') {
    const page = await lab.open()
    if (!page) return json(404, { error: 'not_found' })
    res.writeHead(200, {
      'content-type': lab.contentType,
      'content-length': page.size,
      'cache-control': lab.cacheControl,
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
  if (Number(length) > lab.maxBytes) return json(413, { error: 'too_large' })
  return (await lab.put(req)) ? json(201, { status: 'ok' }) : json(400, { error: 'sha256_mismatch' })
}
