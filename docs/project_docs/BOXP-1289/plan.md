# BOXP-1289: kohako-home の添付を 1 ファイル 30MB・最大 30 件に統一し、合計容量による一律拒否を廃止

仕様（現行）: vault `Projects/kohako-home/attachment-paste-spec.md` の「1 件 30 MiB・30 件と、AI が一度に読む量（BOXP-1289）」。

## 現状
- 画面・BFF: PDF 30 MiB、画像・テキスト 5 MiB。/messages は画像合計 5.5 MiB・抽出本文合計 48KB を超えると 413（attachments_too_large / attachment_text_too_large）。PDF は先頭 30 ページ・48KB だけ抽出。

## 方針
1. 受付: 対応形式すべて 1 件 30 MiB・1 回 30 件。送信は件数だけで断る。
2. 画像: 画面で送る前に長辺 2,048px・180 KiB 以下の JPEG へ縮小（30 枚で 5.27 MiB、Hermes 10MB 枠内）。縮小できなければ理由を出して送らない。BFF は古い画面から来た大きな画像を受付順に 5.5 MiB まで渡し、残りは「今回は渡していない」と明示。
3. 文書: 本文をファイルとして保持（テキストは原本、PDF は 2,000 ページまで抽出した本文。原本 PDF は保存しない）。
4. 送信: 本文を合計 40,000 バイトまで均等配分（短い順に 残り予算÷残り件数）で同送し、各文書に id・全体バイト数・続きの offset を書く。入力の文字部分は 60,000 バイト以内。
5. 道具: Hermes plugin kohako-attachments（lolice）の `kohako_attachment_read` が BFF の内部入口 `POST /internal/v1/attachment-read`（Hermes API キー、nginx 非中継）で 12,000 バイトずつ／語句検索で読む。会話は session id から本人の家（kohako-web-<id>）と検証用（kohako-verify-<id>）だけに戻し、principal・会話・24h 期限で照合。
6. 維持: 認証、会話の隔離、保存 24h・200 件・200 MiB、5 MiB 超の同時受信 1 件、BFF 512Mi、nginx 31m、/messages 8 KiB。

## 仕様・モデル・テスト
- Lean `bff/contract/attachment-model`: 全形式 30 MiB、件数だけの送信拒否、縮小画像 30 枚が予算内、配分の性質（予算以下・各自の長さ以下・短い順で全部入れば全文）を証明。境界表（1 件 864 件・配分 14 件）を BFF/web のテストで照合。
- TLA+ は使わない: アップロードは従来どおり直列、道具は読み取り専用で、新たな並行・再送の性質を主張しない。
- 実装照合は列挙した境界だけ。実際の並行・ブラウザの canvas 実装・pdfjs の正しさはモデル外（ブラウザは実画面で確認）。

## 変更
- arch: bff（attachment-limits / attachments / attachment-send / attachment-read / attachment-text / app / conversation / server）、web（attachments / image-reduce / main / home.html）、Lean モデル・境界表、README。
- lolice: plugin kohako-attachments、kohako-g2-context（検証用会話で道具を許可）、hermes-agent の install・有効化、NetworkPolicy（hermes→BFF 8787）、toolset 一覧。

## 配備順と確認
1. lolice（plugin・NetworkPolicy）を先に merge・配備（BFF に内部入口が無い間は道具が「いまは読めない」を返すだけで害はない）。
2. arch を merge → kohako-studio の web/BFF 配備。
3. 隔離会話（verifier）で: 30 MiB ちょうど・30 MiB+1 の境界、旧合計超過（24,001 バイト×2、画像合計 5.5 MiB 超）が送れること、30 件、長い文書の後半（find/offset）を AI が道具で読んで答えること。

## rollback
- arch の revert（image-updater が前 sha へ）。lolice の revert で plugin・通信許可を外す。保存領域の形式は前版でも読める（文書の本文は .bin、古い前版は extractedText を参照するため、戻した直後の 24h 以内の新形式の文書は本文なしになる点に注意）。

## 追補（2026-12-18 配備後の実経路確認から）: AI に一度に見せる画像は先頭 10 枚
- 確認結果: 隔離会話で縮小相当の画像 10 枚は順序どおり正答、20 枚・30 枚（極小の画像でも）は Hermes が `POST /v1/runs` を 400 で拒否し送信全体が失敗。
- 原因: 稼働中の Hermes v1.0.0 `gateway/session_api_media.py` の `_IMAGE_LIMIT = 10`（1 回の入力の画像は 10 枚まで、超えると invalid_params）。
- 対応: 仕様（vault attachment-paste-spec）を「AI が一度に見る画像は受付順に先頭 10 枚まで、11 枚目以降は『今回は見ていない』と明示（送信は断らない）」に更新 → Lean に `pick`（10 枚未満かつ合計 5.5 MiB 以下の時だけ見せる）と性質 `pick_count_le` `pick_bytes_le` `pick_resized` を追加 → 照合例 12 件と 11 枚の結合テストを先に赤で確認 → BFF の `pickImages` で緑。
- 配備後に隔離会話で 11 枚以上（30 枚）の送信が成功し、AI が先頭 10 枚を答え残りを見ていないと伝えることを確認する。
