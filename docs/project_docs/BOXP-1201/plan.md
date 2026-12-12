# BOXP-1201: Crystal701 のひとことを家の会話から切り離す

## 原因（調査結果）

- 2026-12-12 10:48〜10:54 UTC、本人の通知返信の turn の途中で Hermes（上流 v1.0.0、無改造）が文脈を圧縮した。
- 圧縮の後、Hermes は「まだ終わっていない依頼」として、同じ家の会話 session に残っていた過去の Crystal701 ひとこと依頼の全文を
  `[STILL IN PROGRESS — this is the active request …]` 付きで再掲し、モデルは本人への返事の代わりに時計の形で答えた。
- BFF の排他（hold）は効いており、run が同時に走ったわけではない。原因は「ひとこと依頼が本人の家の会話の記録に残ること」。
- 上流がどの行を選ぶかは合成データの単純な並びでは再現しなかった（本人の行が選ばれる）。そのため選び方に依らず、
  拾われうる行そのものを家の会話に置かない方針にした。

## 変更

- `apps/kohako-studio/bff/src/telop.ts`: ひとことは slot ごとの専用 session `kohako-web-telop-<slot の 36 進>` で走らせる。
  依頼文から「この会話の流れ」を外す（関心は X の控えだけ）。ひとことどうしの排他は telop 内のフラグで行い、
  Hermes の run が本当に終わるまで外さない。
- `apps/kohako-studio/bff/src/conversation.ts`: `hold()` と `held` をやめ（家の会話を進行中にしない）、`lastUse` を読むだけの getter を足す。
- 入口の可否（busy・owner_recent・同じ slot）は今までどおり。ひとことの最中でも本人の発言・通知返信は受け付ける。
- Hermes の実行前フック（boxp/lolice `kohako-g2-context`）は `kohako-web-` 接頭辞と依頼の行頭で telop の表を選ぶので変更不要。
  `kohako-web-[0-9a-z]{6,12}`（家の共有 session の形）には合わないので、眼鏡の文脈・位置の owner 枠にも数えられない。

## 仕様・検証

- 仕様: vault `Projects/kohako-home/crystal701-clock-spec.md` §7.13（例の表・状態遷移図・Lean/TLA+ の判断）。
- テスト: `telop.test.ts`（§7.13.2 の表の各行）、`telop-isolation.test.ts`（本人の発言・本人の終わり・ひとこと・ひとことの終わりを
  深さ 4 まで全部並べ、圧縮を「同じ session の過去の user 行のどれでも再掲しうる」最悪の場合として真似た偽の Hermes で、
  家の会話に時計の依頼が無いこと・ひとことの session に本人の文が無いことを確かめる。restore をまたぐ保存ファイルも確認）。
- 修正前のコードでは新しいテスト 9 件が失敗し、修正後は BFF の全テスト 661 件が通る。
- Lean・TLA+ は使わない: 守る性質は「ひとことの session 名は slot だけから決まり、家の会話の session と交わらない」という順序に依らないもの。
  並びはテストで列挙する（列挙した並びだけ。本当の並行・上流の圧縮の選び方は対象外）。

## 限界・配備後

- 配備前の家の会話 session には過去のひとこと依頼が残るため、印 `telopIsolated` の無い保存は修正後の初回読み込みで一度だけ新しい session に移す（直前の会話は持ち越す。`conversation-store.test.ts`、修正前は 2 件失敗）。前の session の Hermes 側の記録は消さない。
- ひとことの話題選びに本人の会話の流れを使わなくなる（関心の語の表と X の控えで選ぶ）。
- 配備後は BFF のログ `kohako_telop … session=kohako-web-telop-…` と 701 の表示、家の会話の session に時計の依頼が増えないことを確かめる。
