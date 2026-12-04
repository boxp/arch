// BOXP-1025: 票の欄の `広げる` を端末に覚える（kanban-board-spec「票の欄の読みやすさ」）。
import type { KV } from './noteStore'

export const TICKET_WIDE_KEY = 'kohako-home-board-wide'

/** 値が `1` の時だけ広げる。読めない・無い端末は毎回半分から。 */
export function readTicketWide(kv: KV | null): boolean {
  try {
    return kv?.getItem(TICKET_WIDE_KEY) === '1'
  } catch {
    return false
  }
}

/** 広げる → `1`、元の幅へ → 鍵を消す。書けない端末では何もしない（例外を出さない）。 */
export function writeTicketWide(kv: KV | null, wide: boolean): void {
  try {
    if (wide) kv?.setItem(TICKET_WIDE_KEY, '1')
    else kv?.removeItem(TICKET_WIDE_KEY)
  } catch {
    /* 覚えられない端末は毎回半分から */
  }
}
