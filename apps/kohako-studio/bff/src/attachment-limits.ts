/**
 * BOXP-677 / BOXP-1289: 添付の上限と結果の分類。値と規則は contract/attachment-model/AttachmentModel.lean と同じで、
 * そのモデルが生成した境界表（contract/attachment-model/cases.jsonl）を attachment-limits.test.ts が照合する。
 * 表示は 2 進単位（MiB = 1024 × 1024 バイト）にそろえる。
 * 仕様: vault Projects/kohako-home/attachment-paste-spec.md の「1 件 30 MiB・30 件と、AI が一度に読む量（BOXP-1289）」。
 */
export const MIB = 1024 * 1024
/** BOXP-1289: 対応形式すべての 1 件の上限（30 MiB = 31,457,280 バイト）。 */
export const FILE_MAX_BYTES = 30 * MIB
/** 旧名（BOXP-677）。PDF の上限は全形式の上限と同じ。 */
export const PDF_MAX_BYTES = FILE_MAX_BYTES
/** この大きさを超える受信は同時 1 件（429 attachment_busy）。BFF のメモリ上限を守るための値で、受付の上限ではない。 */
export const LARGE_UPLOAD_BYTES = 5 * MIB
/** nginx の client_max_body_size（31m）。上限より大きくし、上限付近の超過でも BFF が理由付きの JSON を返せるようにする。 */
export const PROXY_MAX_BYTES = 31 * MIB
/** BOXP-1289: PDF から本文を読むページ数の上限。 */
export const PDF_MAX_PAGES = 2000
/** BOXP-1289: 文書 1 件で保持する本文の上限（UTF-8 バイト）。 */
export const DOC_TEXT_MAX_BYTES = 30 * MIB
/** 1 メッセージの件数上限。 */
export const MAX_ATTACHMENTS = 30
/** BOXP-1289: 送信時に文書本文を同送する合計の上限（UTF-8 バイト）。残りは道具 kohako_attachment_read で読む。 */
export const INLINE_TEXT_TOTAL = 40000
/** Hermes の正規化テキスト上限（64KB）に余裕を持たせた、1 回の入力の文字部分の上限（UTF-8 バイト）。 */
export const HERMES_TEXT_SAFE = 60000
/** 画面が縮小した画像 1 枚の上限（180 KiB）。30 枚でも IMAGE_SEND_TOTAL に収まる。 */
export const IMAGE_SEND_MAX = 180 * 1024
/** Hermes へ一度に渡す画像の合計（生バイト 5.5 MiB。base64 化後も Hermes の要求上限 10MB に収まる）。 */
export const IMAGE_SEND_TOTAL = 5.5 * MIB
/**
 * BOXP-1289（配備後の確認で追加）: Hermes へ一度に渡す画像の枚数。稼働中の Hermes v1.0.0 は 1 回の入力の画像を 10 枚までしか
 * 受け付けず（gateway/session_api_media.py の _IMAGE_LIMIT）、11 枚以上だと要求全体を 400 で断る。
 */
export const IMAGE_SEND_COUNT = 10

/**
 * AI に見せる画像を受付順に決める（モデルの pick）。見せた枚数が IMAGE_SEND_COUNT 未満で、見せた合計 + 自分が
 * IMAGE_SEND_TOTAL 以下の時だけ見せる。見せない画像は送信を断らず「今回は見ていない」と明示する。
 */
export function pickImages(sizes: readonly number[]): boolean[] {
  let count = 0,
    bytes = 0
  return sizes.map((size) => {
    if (count >= IMAGE_SEND_COUNT || bytes + size > IMAGE_SEND_TOTAL) return false
    count++
    bytes += size
    return true
  })
}
/** 道具 kohako_attachment_read が 1 回に返す本文の量（UTF-8 バイト）。 */
export const READ_CHUNK_BYTES = 12000

export type AttachmentKind = 'image' | 'pdf' | 'text'
export const maxBytesFor = (_kind: AttachmentKind): number => FILE_MAX_BYTES

/** 本文の読取状態。full = 全文を保持、partial = 上限で途中まで、none = 本文なし（画像）。 */
export type ReadState = 'full' | 'partial' | 'none'
export type PartialReason = 'pages' | 'text'

/** PDF を開いて読んだ結果（抽出処理の観測値）。 */
export type PdfFacts =
  | { status: 'encrypted' | 'unreadable' | 'timeout' }
  | { status: 'ok'; pages: number; textBytes: number; hasText: boolean }

export type UploadFacts =
  | { kind: 'unsupported'; size: number }
  | { kind: 'image'; size: number }
  | { kind: 'text'; size: number; textBytes: number }
  | { kind: 'pdf'; size: number; pdf?: PdfFacts }

export type UploadOutcome =
  | { ok: true; read: ReadState; reason?: PartialReason; pagesRead?: number }
  | { ok: false; status: number; error: string }

/**
 * 添付 1 件の結果。サイズ超過は形式判定より先（読まずに捨てる）、未対応形式は本文読取より先。
 * PDF の本文は先頭 PDF_MAX_PAGES ページ・DOC_TEXT_MAX_BYTES までで、どちらかを超えたら partial（成功扱いにしない）。
 */
export function classifyUpload(f: UploadFacts): UploadOutcome {
  if (f.size > FILE_MAX_BYTES) return { ok: false, status: 413, error: 'too_large' }
  if (f.kind === 'unsupported') return { ok: false, status: 415, error: 'unsupported_type' }
  if (f.kind === 'image') return { ok: true, read: 'none' }
  if (f.kind === 'text')
    return f.textBytes > DOC_TEXT_MAX_BYTES ? { ok: true, read: 'partial', reason: 'text' } : { ok: true, read: 'full' }
  const pdf = f.pdf ?? { status: 'unreadable' as const }
  if (pdf.status !== 'ok') return { ok: false, status: 422, error: `pdf_${pdf.status}` }
  if (!pdf.hasText) return { ok: false, status: 422, error: 'pdf_no_text' }
  if (pdf.textBytes > DOC_TEXT_MAX_BYTES) return { ok: true, read: 'partial', reason: 'text' }
  if (pdf.pages > PDF_MAX_PAGES) return { ok: true, read: 'partial', reason: 'pages', pagesRead: PDF_MAX_PAGES }
  return { ok: true, read: 'full', pagesRead: pdf.pages }
}

/**
 * BOXP-1289: 文書本文の同送の配分（モデルの fill）。本文の短い順に、残りの予算 ÷ 残りの件数と自分の長さの小さい方を配る。
 * 返す配列は受付順（lengths と同じ並び）。同じ長さは受付順に並べる（安定）。
 */
export function allotText(lengths: readonly number[], budget: number): number[] {
  const order = lengths.map((length, i) => ({ length, i })).sort((a, b) => a.length - b.length || a.i - b.i)
  const out = new Array<number>(lengths.length).fill(0)
  let left = Math.max(0, Math.floor(budget))
  order.forEach(({ length, i }, k) => {
    const give = Math.min(length, Math.floor(left / (order.length - k)))
    out[i] = give
    left -= give
  })
  return out
}
