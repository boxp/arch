import { must } from './must.js'
import { randomBytes } from 'node:crypto'
import { mkdir, open, readdir, readFile, rm, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { isUtf8 } from 'node:buffer'
import { atomic } from './storage.js'
import {
  type AttachmentKind as Kind,
  classifyUpload,
  DOC_TEXT_MAX_BYTES,
  FILE_MAX_BYTES,
  PDF_MAX_PAGES,
  type PartialReason,
  type PdfFacts,
  type ReadState,
} from './attachment-limits.js'
/** PDF を開いて本文を読む時間の上限。30 MiB の PDF でも通常 1 秒未満（BOXP-677 実測）。nginx の応答待ち 60s より十分短くする。 */
export const PDF_TIMEOUT_MS = 20000
export type Attachment = {
  id: string
  principal: string
  sessionKey: number
  kind: Kind
  mime: string
  size: number
  displayName: string
  createdAt: number
  truncated: boolean
  /** 本文の読取状態。BOXP-677 より前の保存分には無い（truncated から読む）。 */
  read?: ReadState
  partialReason?: PartialReason
  /** PDF の総ページ数と、本文を読んだページ数。 */
  pages?: number
  pagesRead?: number
  /** 保存領域で使うバイト数。PDF は抽出した本文だけを保存する。古い保存分には無い（size と同じ）。 */
  stored?: number
  /** BOXP-1289: 文書（PDF・テキスト）の保持している本文の UTF-8 バイト数。本文は .bin に UTF-8 で保存する。 */
  textBytes?: number
  /** BOXP-1289 より前の保存分だけ: 抽出本文（48KB まで）をメタデータに持っていた。 */
  extractedText?: string
}
/** UTF-8 の継続バイト（10xxxxxx）。ここで切ると文字が割れる。 */
const continuation = (b: number | undefined) => b !== undefined && (b & 0xc0) === 0x80
/** 先頭 n バイト以内で、文字の途中で切らない長さ。 */
export function utf8Prefix(buf: Buffer, n: number): number {
  if (n >= buf.length) return buf.length
  let end = Math.max(0, n)
  while (end > 0 && continuation(buf[end])) end--
  return end
}
export class AttachmentError extends Error {
  constructor(
    public code: string,
    public status: number,
  ) {
    super(code)
  }
}
const fail = (code: string, status: number): never => {
  throw new AttachmentError(code, status)
}
/**
 * PDF の本文を先頭 PDF_MAX_PAGES ページ、DOC_TEXT_MAX_BYTES を超えるまで読む。スクリプト・フォント読込・外部取得はしない。
 * data の中身は pdfjs に渡したあと使わない（複製せずに渡し、30 MiB の PDF でメモリを二重に使わない）。
 * BOXP-1289: 全ページ（2,000 ページまで）を読み、ページごとに pdfjs の資源を手放す。
 */
async function readPdf(data: Buffer): Promise<{ facts: PdfFacts; text: Buffer; pagesRead: number }> {
  const chunks: Buffer[] = []
  let bytes = 0,
    hasText = false,
    pagesRead = 0
  try {
    const pdfjs = await import('pdfjs-dist/legacy/build/pdf.mjs')
    // pdfjs-dist 6 no longer compiles fonts with eval/new Function, so the former isEvalSupported:false option was removed.
    const task = pdfjs.getDocument({
      data: new Uint8Array(data.buffer, data.byteOffset, data.length),
      disableFontFace: true,
      useSystemFonts: false,
      useWorkerFetch: false,
      stopAtErrors: true,
    })
    let timer: ReturnType<typeof setTimeout> | undefined
    try {
      const pages = await Promise.race([
        (async () => {
          const pdf = await task.promise
          for (let i = 1; i <= Math.min(pdf.numPages, PDF_MAX_PAGES); i++) {
            const page = await pdf.getPage(i),
              content = await page.getTextContent(),
              line = `${content.items.map((x) => ('str' in x ? x.str : '')).join(' ')}\n`
            page.cleanup()
            if (line.trim()) hasText = true
            const chunk = Buffer.from(line)
            chunks.push(chunk)
            bytes += chunk.length
            pagesRead = i
            if (bytes > DOC_TEXT_MAX_BYTES) break
          }
          return pdf.numPages
        })(),
        new Promise<never>((_, reject) => {
          timer = setTimeout(() => reject(new PdfTimeout()), PDF_TIMEOUT_MS)
        }),
      ])
      return {
        facts: { status: 'ok', pages, textBytes: bytes, hasText },
        text: Buffer.concat(chunks, bytes),
        pagesRead,
      }
    } finally {
      clearTimeout(timer)
      await task.destroy()
    }
  } catch (e) {
    const status =
      e instanceof PdfTimeout
        ? 'timeout'
        : e && typeof e === 'object' && 'name' in e && e.name === 'PasswordException'
          ? 'encrypted'
          : 'unreadable'
    return { facts: { status }, text: Buffer.alloc(0), pagesRead }
  }
}
class PdfTimeout extends Error {}
export function createAttachments(dir?: string, now = Date.now, quota = 200 * 1024 * 1024, maxCount = 200) {
  const folder = dir && join(dir, 'attachments'),
    memory = new Map<string, { meta: Attachment; data: Buffer }>()
  let lock = Promise.resolve(),
    expiryTimer: ReturnType<typeof setTimeout> | undefined
  async function list(): Promise<Attachment[]> {
    if (!folder) return [...memory.values()].map((x) => x.meta)
    await mkdir(folder, { recursive: true })
    const names = await readdir(folder),
      items: Attachment[] = []
    for (const name of names)
      if (/^[a-f0-9]{32}\.json$/.test(name)) {
        try {
          const m = JSON.parse(await readFile(join(folder, name), 'utf8')) as Attachment
          if (m.id === name.slice(0, 32)) items.push(m)
        } catch {
          /* invalid metadata */
        }
      }
    return items
  }
  async function remove(id: string) {
    if (!folder) memory.delete(id)
    else
      await Promise.all([
        rm(join(folder, `${id}.json`), { force: true }),
        rm(join(folder, `${id}.bin`), { force: true }),
      ])
  }
  async function clean(extra = 0) {
    const items = (await list()).sort((a, b) => a.createdAt - b.createdAt)
    let total = items.reduce((n, x) => n + (x.stored ?? x.size), 0),
      count = items.length
    const kept: Attachment[] = []
    for (const item of items)
      if (now() - item.createdAt >= 86400000 || total + extra > quota || count >= maxCount) {
        await remove(item.id)
        total -= item.stored ?? item.size
        count--
      } else kept.push(item)
    schedule(kept[0]?.createdAt)
  }
  /** 次に期限を迎える添付の作成から24時間ちょうどで削除を走らせ、保存期間の上限を超えて残さない。 */
  function schedule(oldest?: number) {
    if (expiryTimer) clearTimeout(expiryTimer)
    expiryTimer = undefined
    if (oldest === undefined) return
    expiryTimer = setTimeout(
      () => {
        lock = lock.then(() => clean()).catch(() => {})
      },
      Math.min(Math.max(0, oldest + 86400000 - now()), 3600000),
    )
    expiryTimer.unref?.()
  }
  async function get(id: string, principal: string, sessionKey: number) {
    if (!/^[a-f0-9]{32}$/.test(id)) return undefined
    try {
      const meta = folder
        ? (JSON.parse(await readFile(join(folder, `${id}.json`), 'utf8')) as Attachment)
        : memory.get(id)?.meta
      if (
        !meta ||
        meta.id !== id ||
        meta.principal !== principal ||
        meta.sessionKey !== sessionKey ||
        now() - meta.createdAt >= 86400000
      )
        return undefined
      // BOXP-1289: 本体はここでは読まない（30 件 × 30 MiB をメモリへ載せない）。必要な範囲だけ readBytes で読む。
      return { meta }
    } catch {
      return undefined
    }
  }
  /** 保存した本体（画像は画像、文書は UTF-8 の本文）の [start, end) を読む。古い保存分の文書はメタデータの本文から。 */
  async function readBytes(meta: Attachment, start = 0, end = Number.POSITIVE_INFINITY): Promise<Buffer> {
    if (meta.kind !== 'image' && meta.extractedText !== undefined)
      return Buffer.from(meta.extractedText).subarray(start, end)
    if (!folder) return must(memory.get(meta.id)).data.subarray(start, end)
    const file = await open(join(folder, `${meta.id}.bin`), 'r')
    try {
      const size = (await file.stat()).size,
        from = Math.min(Math.max(0, start), size),
        to = Math.min(end, size)
      const buf = Buffer.alloc(Math.max(0, to - from))
      let at = 0
      while (at < buf.length) {
        const { bytesRead } = await file.read(buf, at, buf.length - at, from + at)
        if (!bytesRead) break
        at += bytesRead
      }
      return buf.subarray(0, at)
    } finally {
      await file.close()
    }
  }
  async function upload(data: Buffer, claim: string, filename: string, principal: string, sessionKey: number) {
    const size = data.length
    if (size > FILE_MAX_BYTES) fail('too_large', 413)
    const mime = claim.split(';')[0].trim().toLowerCase()
    let kind: Kind,
      detected: string,
      text: Buffer | undefined,
      pdfFacts: PdfFacts | undefined,
      pagesRead = 0
    if (data.subarray(0, 8).equals(Buffer.from('89504e470d0a1a0a', 'hex'))) {
      kind = 'image'
      detected = 'image/png'
    } else if (data[0] === 0xff && data[1] === 0xd8 && data[2] === 0xff) {
      kind = 'image'
      detected = 'image/jpeg'
    } else if (data.toString('ascii', 0, 4) === 'RIFF' && data.toString('ascii', 8, 12) === 'WEBP') {
      kind = 'image'
      detected = 'image/webp'
    } else if (/^GIF8[79]a$/.test(data.toString('ascii', 0, 6))) {
      kind = 'image'
      detected = 'image/gif'
    } else if (data.toString('ascii', 0, 5) === '%PDF-') {
      kind = 'pdf'
      detected = 'application/pdf'
    } else {
      // 未対応形式は上限 (30 MiB) 以下なら 415 を返す（モデルの limitOf = fileMax）。
      if (!(mime.startsWith('text/') || /\.(txt|md|csv|json|log|yaml|yml|tsv)$/i.test(filename)))
        fail('unsupported_type', 415)
      if (data.includes(0)) fail('unsupported_type', 415)
      // UTF-8 として正しいかだけを確かめる（復号した文字列は持たない。本文はファイルのバイト列のまま保存する）。
      if (!isUtf8(data)) fail('unsupported_type', 415)
      text = data
      kind = 'text'
      detected = mime || 'text/plain'
    }
    if (
      (kind !== 'text' && mime !== detected) ||
      (kind === 'text' &&
        !(
          mime.startsWith('text/') ||
          ['application/octet-stream', 'application/json', 'application/yaml', 'application/x-yaml', ''].includes(mime)
        ))
    )
      fail('unsupported_type', 415)
    if (kind === 'pdf') {
      const read = await readPdf(data)
      pdfFacts = read.facts
      text = read.text
      pagesRead = read.pagesRead
    }
    const outcome = classifyUpload(
      kind === 'pdf'
        ? { kind, size, ...(pdfFacts ? { pdf: pdfFacts } : {}) }
        : kind === 'text'
          ? { kind, size, textBytes: text?.length ?? 0 }
          : { kind, size },
    )
    if (!outcome.ok) return fail(outcome.error, outcome.status)
    if (text && text.length > DOC_TEXT_MAX_BYTES) text = text.subarray(0, utf8Prefix(text, DOC_TEXT_MAX_BYTES))
    // biome-ignore lint/suspicious/noControlCharactersInRegex: 添付ファイル名の C0/C1 制御文字とパス区切りを置換して表示名を安全にする
    const displayName = filename.replace(/[\x00-\x1f\x7f-\x9f/\\]/g, '_').slice(0, 120) || 'file'
    const meta: Attachment = {
      id: randomBytes(16).toString('hex'),
      principal,
      sessionKey,
      kind,
      mime: detected,
      size,
      displayName,
      createdAt: now(),
      truncated: outcome.read === 'partial',
      read: outcome.read,
      ...(outcome.reason ? { partialReason: outcome.reason } : {}),
      ...(pdfFacts?.status === 'ok' ? { pages: pdfFacts.pages, pagesRead } : {}),
      ...(text ? { textBytes: text.length } : {}),
    }
    // PDF は原本を保存せず、抽出した本文（UTF-8）だけを保存する。テキストは原本がそのまま本文。
    const kept = kind === 'pdf' ? (text ?? Buffer.alloc(0)) : data
    meta.stored = kept.length
    const work = lock.then(async () => {
      await clean(kept.length)
      if (folder) {
        await writeFile(join(folder, `${meta.id}.bin`), kept, { mode: 0o600, flag: 'wx' })
        await atomic(join(folder, `${meta.id}.json`), meta)
      } else memory.set(meta.id, { meta, data: kept })
      if (!expiryTimer) schedule(meta.createdAt)
    })
    lock = work.catch(() => {})
    await work
    return meta
  }
  lock = lock.then(() => clean()).catch(() => {})
  return { upload, get, readBytes, clean }
}
