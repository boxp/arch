import type { Attachment } from './attachments.js'
/** BOXP-677: 上限で本文を途中までしか保持できなかった添付は、全文を読んだと答えないよう Hermes に明示する。 */
export function partialNote(meta: Attachment): string {
  if (!meta.truncated) return ''
  const where =
    meta.partialReason === 'pages' && meta.pages !== undefined
      ? `全${meta.pages}ページのうち先頭${meta.pagesRead ?? 0}ページだけ`
      : meta.pages !== undefined
        ? `全${meta.pages}ページのうち本文上限までの途中`
        : '本文上限までの途中'
  return ` 【注意: 本文は${where}を保持しています。残りは読めません。全文を読んだようには答えず、読める範囲を伝えてください】`
}

/** 添付本文中の終端区切りを無効化する。UTF-8 バイト数を増やさない置換のみ使い、配分した本文が Hermes の 64KB 上限を超えないようにする。 */
export function escapeAttachmentText(text: string): string {
  // 置換ごとに 2 文字短くなるので必ず終わる。置換で新たな区切りが生まれる場合（例: <<<<ATTACHMENT_END>>>>）も残らないよう繰り返す。
  while (text.includes('<<<ATTACHMENT_END>>>')) text = text.replaceAll('<<<ATTACHMENT_END>>>', '<<ATTACHMENT_END>>')
  return text
}
