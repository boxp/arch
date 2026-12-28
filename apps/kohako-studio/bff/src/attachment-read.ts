/**
 * BOXP-1289: Hermes plugin kohako-attachments の道具 kohako_attachment_read が、送信時に載せきれなかった文書本文を
 * 必要な箇所だけ読む内部入口（POST /internal/v1/attachment-read）。nginx は /kohako/api/ だけを中継するので外からは届かない。
 * - 認証: Hermes の API キー（BFF が Hermes を呼ぶのと同じ値）を Bearer で。比較は長さに依らない一定時間。
 * - 会話の照合: Hermes の session id から、本人の家の会話（kohako-web-<開始時刻>）と検証用の隔離会話（kohako-verify-<開始時刻>）
 *   だけを添付の紐付け先（principal と会話の開始時刻）へ戻す。他の会話・期限切れ・削除済み・別の会話の添付は 404（中身を返さない）。
 * - 読み取りだけ。状態を変えない。log に本文・名前・id・位置を書かない。
 * 仕様: vault Projects/kohako-home/attachment-paste-spec.md の BOXP-1289 節。
 */
import { createHash, timingSafeEqual } from 'node:crypto'
import { READ_CHUNK_BYTES } from './attachment-limits.js'
import { documentBytes } from './attachment-send.js'
import { escapeAttachmentText } from './attachment-text.js'
import { type Attachment, utf8Prefix } from './attachments.js'
import { isRecord } from './untrusted.js'

export const ATTACHMENT_READ_PATH = '/internal/v1/attachment-read'
const FIND_MAX_MATCHES = 10
const SNIPPET_BYTES = 80

type Store = {
  get(id: string, principal: string, sessionKey: number): Promise<{ meta: Attachment } | undefined>
  readBytes(meta: Attachment, start?: number, end?: number): Promise<Buffer>
}
type Result = { status: number; body: Record<string, unknown> }

const digest = (x: string) => createHash('sha256').update(x).digest()
/** `Authorization: Bearer <key>` が設定の鍵と一致するか。 */
export function bearerMatches(header: string | undefined, key: string): boolean {
  const m = /^Bearer (\S+)$/.exec(header ?? '')
  return !!m && timingSafeEqual(digest(m[1]), digest(key))
}

/** Hermes の session id → 添付の紐付け先。家の本人の会話と検証用の隔離会話（モデル指定の別会話は除く）だけ。 */
export function sessionOwner(sessionId: unknown): { principal: 'owner' | 'verifier'; sessionKey: number } | undefined {
  if (typeof sessionId !== 'string') return undefined
  const m = /^kohako-(web|verify)-([0-9a-z]{6,12})$/.exec(sessionId)
  if (!m) return undefined
  const sessionKey = Number.parseInt(m[2], 36)
  if (!Number.isSafeInteger(sessionKey) || sessionKey.toString(36) !== m[2]) return undefined
  return { principal: m[1] === 'web' ? 'owner' : 'verifier', sessionKey }
}

const continuation = (b: number | undefined) => b !== undefined && (b & 0xc0) === 0x80

/** 本文の [offset, offset + READ_CHUNK_BYTES) を文字の境目にそろえて読む。 */
export async function readSlice(store: Store, meta: Attachment, offset: number) {
  const total = documentBytes(meta)
  if (offset >= total) return { offset: total, nextOffset: null, text: '' }
  const buf = await store.readBytes(meta, offset, Math.min(total, offset + READ_CHUNK_BYTES + 4))
  let skip = 0
  while (skip < 3 && continuation(buf[skip])) skip++
  const limit = skip + READ_CHUNK_BYTES
  const cut = offset + buf.length >= total && limit >= buf.length ? buf.length : utf8Prefix(buf, limit)
  const end = offset + cut
  return {
    offset: offset + skip,
    nextOffset: end < total ? end : null,
    text: escapeAttachmentText(buf.subarray(skip, cut).toString('utf8')),
  }
}

/** 語句の位置（バイト）と前後の抜粋。最大 FIND_MAX_MATCHES 件。 */
export async function findInDocument(store: Store, meta: Attachment, phrase: string) {
  const all = await store.readBytes(meta)
  const needle = Buffer.from(phrase)
  const matches: { offset: number; snippet: string }[] = []
  let more = false
  for (let at = all.indexOf(needle); at >= 0; at = all.indexOf(needle, at + needle.length)) {
    if (matches.length >= FIND_MAX_MATCHES) {
      more = true
      break
    }
    let from = Math.max(0, at - SNIPPET_BYTES)
    while (from < at && continuation(all[from])) from++
    const to = utf8Prefix(all, Math.min(all.length, at + needle.length + SNIPPET_BYTES))
    matches.push({ offset: at, snippet: escapeAttachmentText(all.subarray(from, to).toString('utf8')) })
  }
  return { matches, more }
}

/** 入口の本体。body は JSON を読んだ値（非信頼）。 */
export async function attachmentRead(store: Store, body: unknown): Promise<Result> {
  if (!isRecord(body) || !Object.keys(body).every((k) => ['sessionId', 'id', 'offset', 'find'].includes(k)))
    return { status: 400, body: { error: 'invalid' } }
  const { sessionId, id, offset, find } = body
  if (typeof id !== 'string' || !/^[a-f0-9]{32}$/.test(id)) return { status: 400, body: { error: 'invalid' } }
  if (offset !== undefined && !(typeof offset === 'number' && Number.isSafeInteger(offset) && offset >= 0))
    return { status: 400, body: { error: 'invalid' } }
  if (find !== undefined && !(typeof find === 'string' && find.trim().length >= 1 && find.length <= 100))
    return { status: 400, body: { error: 'invalid' } }
  const owner = sessionOwner(sessionId)
  if (!owner) return { status: 404, body: { error: 'unknown_attachment' } }
  const item = await store.get(id, owner.principal, owner.sessionKey)
  if (!item) return { status: 404, body: { error: 'unknown_attachment' } }
  const { meta } = item
  if (meta.kind === 'image') return { status: 422, body: { error: 'not_document' } }
  const head = { name: meta.displayName, kind: meta.kind, totalBytes: documentBytes(meta) }
  if (typeof find === 'string') return { status: 200, body: { ...head, ...(await findInDocument(store, meta, find)) } }
  return { status: 200, body: { ...head, ...(await readSlice(store, meta, offset ?? 0)) } }
}
