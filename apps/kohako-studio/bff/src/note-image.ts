/**
 * BOXP-1485: 資料（通常ノートのプレビュー）の画像を、溜めずに Hermes から本人へ流す。
 * 仕様は vault Projects/kohako-home/note-preview-spec.md「資料の画像は 1 枚 30 MiB まで」。
 */
import type { ServerResponse } from 'node:http'
import { Readable } from 'node:stream'
import { pipeline } from 'node:stream/promises'
import type { ReadableStream as NodeStream } from 'node:stream/web'
import type { NoteImage } from './hermes.js'

export async function sendNoteImage(
  path: string,
  hermes: { noteImage(path: string, signal: AbortSignal): Promise<NoteImage> },
  res: ServerResponse,
  json: (status: number, data: unknown) => void,
  missing: 'image_unavailable' | 'not_found',
): Promise<void> {
  // 本人が閉じたら、待っている間も流している間も上流の読み取りをやめる。
  const left = new AbortController()
  res.once('close', () => left.abort())
  let image: NoteImage
  try {
    image = await hermes.noteImage(path, left.signal)
  } catch {
    if (!res.destroyed) json(502, { error: 'image_unavailable' })
    return
  }
  if (image.state === 'too_large') return json(413, { error: 'too_large' })
  if (image.state !== 'ok') return json(404, { error: missing })
  res.writeHead(200, {
    'content-type': image.mime,
    'content-length': image.size,
    'cache-control': 'private, no-store',
    'x-content-type-options': 'nosniff',
    'content-security-policy': "default-src 'none'; sandbox",
  })
  // 途中で切れた時は pipeline が接続を閉じる（足りない画像を完了として返さない）。
  await pipeline(Readable.fromWeb(image.body as NodeStream<Uint8Array>), res).catch(() => undefined)
}
