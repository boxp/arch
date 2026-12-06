# BOXP-1073: video-rotator を Cloudflare Pages から Workers Static Assets へ段階移行する

先例: BOXP-876（b0xp.io / hitohako.b0xp.io、`docs/project_docs/BOXP-876/plan.md`）。同じ道具（`scripts/workers-site.sh`、`wrangler.workers.jsonc`、zone route で切替・route 削除で Pages へ戻す）を使う。

## 現状（2026-12-06 匿名 curl）

| URL | 応答 |
| --- | --- |
| https://video-rotator.b0xp.io/ | 200、Access なし（公開）、index sha256 `59ad4c10…`（main の build と同一） |
| https://video-rotator-dev.b0xp.io/ | 200、Access なし（公開） |
| 未知パス | 200 で index と同一（SPA fallback） |
| /index.html | 308 → / |
| ヘッダー | COOP same-origin / COEP require-corp（`public/_headers`、ffmpeg.wasm の SharedArrayBuffer に必須）、Pages 既定の nosniff / Referrer-Policy / ACAO `*`、Cache-Control `public, max-age=0, must-revalidate` |

ffmpeg core は unpkg から読むので、配る資産は 120 KB 程度（25 MiB 制限に無関係）。

## 方式

- `apps/video-rotator/wrangler.workers.jsonc`: 資産のみ、`workers_dev`/`preview_urls` 無効、`env.dev`（route `video-rotator-dev.b0xp.io/*`、Worker `boxp-video-rotator-dev`）と `env.production`（route `video-rotator.b0xp.io/*`、Worker `boxp-video-rotator`）。top level に route は無い。
- Pages 既定の nosniff / Referrer-Policy は Workers では付かないので、配備前に `scripts/workers-headers.sh` で `dist/_headers` の `/*` ブロックに足す。Workers は `/*` ブロックが 2 つあると片方しか効かない（wrangler dev 4.170.0 で COOP/COEP が消えるのを確認）ため、既存ブロックへ入れる。
- ACAO `*` は Pages の既定で、この site を別 origin から CORS で読む利用者は無い。BOXP-876 と同じく付けない（応答元の判別 `workers-site.sh served` にも使う）。
- `/index.html` は 307（Pages は 308）。BOXP-876 と同じく許容。
- wrangler を 4.170.0 に固定（他 app と同じ）。

## 順序

1. PR-1（開発環境）: 上記設定・スクリプト・テスト、`deploy-video-rotator-dev.yml` を Worker へ。git_ref のコードは secret の無い build job（別ランナー）で build して静的ファイルだけを artifact で渡し、配備 job は main の設定と wrangler だけを実行する（同じランナーで未信頼コードと Cloudflare token を共有しない）。本番 workflow は変えない（merge で Pages 本番へ同じ内容が再配備されるだけ）。
2. merge 後、`deploy-video-rotator-dev.yml` を git_ref=main で実行し確認: private（workers.dev / preview 無効、route）、Worker 応答（ACAO 無し）、index sha256 一致、COOP/COEP、未知パス 200、本番不変。
3. PR-2（本番）: `deploy-video-rotator.yml` を Worker 本番へ（record → deploy → private/served/COOP → verify、失敗時は前版または route 削除で Pages へ）、`promote-video-rotator-production.yml`（inspect / rollback / pages-fallback）。
4. merge 後、実 URL で 200・sha256 一致・Worker 応答・COOP/COEP・未知パス・動画処理に必要なヘッダーを確認。

## 切り戻し

- dev: `scripts/workers-site.sh fallback boxp-video-rotator-dev 'video-rotator-dev.b0xp.io/*'`（route 削除で Pages `boxp-video-rotator-dev` の最後の配備が応答）。
- 本番: `promote-video-rotator-production.yml` の rollback（Worker 旧版）/ pages-fallback（route 削除）。その後 deploy workflow を revert すれば以後の merge は Pages へ戻る。
- Pages project・custom domain・DNS・Terraform（`terraform/cloudflare/b0xp.io/video-rotator`）は変更しない。削除や Terraform 管理からの除外は対象外。

## 仕様先行 / Lean / TLA+

配備設定と外部応答で決まる手順で、状態機械として述べる規則が無いため Lean・TLA+ は使わない。`workers-headers.sh` は入出力の関数なので、観測結果から期待値を決めたテスト（`tests/workers-site/headers-tests.sh`、先に失敗を確認）で確かめる。
