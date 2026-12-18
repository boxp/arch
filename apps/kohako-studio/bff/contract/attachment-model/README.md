# 添付の上限と結果のモデル（BOXP-677, BOXP-1289）

コハコの家の添付 1 件の上限と「どう答えるか」、1 回の送信の判定と本文の同送の配分を、仕様（BOXP-677 の受入条件、vault `Projects/kohako-home/attachment-paste-spec` の BOXP-1289 節）から起こした Lean のモデルです。実装の写しではありません。

## 規則

| 段 | 条件 | 結果 |
| --- | --- | --- |
| 中継 | 31 MiB (32,505,856 バイト) を超える | nginx が `413 {"error":"too_large"}` |
| サイズ | どの形式も 30 MiB (31,457,280) を超える（BOXP-1289 で画像・テキストも 30 MiB に統一） | `413 too_large` |
| 形式 | PNG/JPEG/WebP/GIF・PDF・UTF-8 テキスト以外 | `415 unsupported_type` |
| 開封 | パスワード付き / 壊れている / 20 秒で読めない | `422 pdf_encrypted` / `pdf_unreadable` / `pdf_timeout` |
| 本文 | PDF に文字がない（スキャンのみ等） | `422 pdf_no_text` |
| 読取 | 本文 30 MiB 以内かつ PDF は 2,000 ページ以内 | `201 read=full`（画像は `read=none`） |
| 読取 | どちらかを超える | `201 read=partial`（全文を読んだ扱いにしない。画面は「⚠ 一部のみ読取」と範囲、Hermes には読んだ範囲だけと明示） |

| 送信 | 31 件以上 | `400 too_many_attachments`。30 件以下は大きさの合計で断らない |
| 同送 | 文書本文を短い順に並べ、残りの予算 ÷ 残りの件数と自分の長さの小さい方を配る（予算 40,000 バイト） | 残りは道具 `kohako_attachment_read` で読む |
| 画像 | 受付順に、見せた枚数が 10 未満で見せた合計 + 自分が 5.5 MiB 以下の時だけ見せる（Hermes v1.0.0 は 1 回の入力の画像を 10 枚まで。11 枚以上は要求全体を 400） | 見せない画像は「今回は見ていない」と明示（送信は断らない） |

証明している性質: 上限の並び（30 MiB < 31 MiB）、どの形式も同じ上限、受け付けた添付は上限内、`full` は本文・ページ上限内のときだけ、ページ上限超えは `full` にならない、画面の事前検査が通したものを BFF・中継がサイズで断らない、30 件以下の送信は大きさで断らない・31 件以上は件数超過、縮小後の画像（180 KiB）30 枚は一度に渡す画像の合計（5.5 MiB）に収まる、同送の配分は予算以下・各文書は自分の長さ以下・短い順で全部入るなら全文、AI に見せる画像は 10 枚以下・合計 5.5 MiB 以下、縮小済み（各 180 KiB 以下）なら受付順の先頭 10 枚をちょうど見せる（`pick_count_le` `pick_bytes_le` `pick_resized`）。

## 実装との対応

- `bff/src/attachment-limits.ts` の `classifyUpload` が規則の実装。`bff/src/attachments.ts` の `upload` は事実（種類・サイズ・PDF の開封結果・ページ数・本文バイト数）を集めてこれを呼ぶ。
- `bff/src/attachment-limits.test.ts` が `cases.jsonl`（1 件の境界 864 件）を `classifyUpload` に、配分の例 14 件を `allotText` に、画像の例 12 件を `pickImages` に照合する。
- `web/src/home/attachment-cases.jsonl` は `cases.jsonl` の写しで、`web/src/home/attachments.test.ts` が画面の事前検査（`attachmentValidation`）を `clientRejects` に照合する（web の Docker build には bff/ が入らないため写しを置く）。
- `nginx.conf` の添付 route の `client_max_body_size 31m` がモデルの `proxyMax`。

## 検査と生成

```sh
lean AttachmentModel.lean                       # 証明の検査
lean --run AttachmentModel.lean > cases.jsonl   # 境界表の生成
cp cases.jsonl ../../../web/src/home/attachment-cases.jsonl
```

CI: `.github/workflows/test-kohako-attachment-model.yml`（証明・sorry/公理なし・境界表と写しの一致・nginx の値）。照合は bff/web の unit test（Docker build 内）で常に走る。必須 check への接続は BOXP-673 の Lean 必須経路の一般化に合わせる。

## 省いたもの

画像の縮小（画面の canvas）と古い画面から届いた大きな画像の扱い、道具が読む範囲・会話の照合、保存の容量・期限、同時受信 1 件（`429 attachment_busy`）、認証・通信失敗は、このモデルの外で既存の unit test が扱う。PDF の中身の解釈（pdfjs の正しさ）はモデルの事実として与えるだけで検証しない。
