# terraform/cloudflare/b0xp.io/workers-ai-usage

BOXP-1312: Cloudflare Workers AI の当日（UTC）neurons を、Runner と Hermes が鍵を持たずに読めるようにするための専用トークン。

| もの | 内容 |
| --- | --- |
| `cloudflare_account_token.workers_ai_usage` | Account Analytics Read だけ・このアカウントだけ |
| SSM `/lolice/workers-ai-usage/cloudflare-api-token` | 上のトークンの値（SecureString、`value_wo`）。lolice の `monitoring/workers-ai-usage-metrics` だけが ExternalSecret で読む |

## 流れ

Cloudflare GraphQL Analytics API → exporter（lolice `argoproj/prometheus-operator/workers-ai-usage`）→ Prometheus → Grafana（`/d/workers-ai-usage/`）→ Runner・Hermes は既存の Grafana 読取経路で指標だけを読む。決まりは vault の `Projects/workers-ai-usage/spec.md`。

## 持たせない権限

- Workers AI Read（モデルを実行できる）、トークン管理、設定変更、課金の権限。
- apply には CI 用 Cloudflare トークンの「Account API Tokens Write」が要る（BOXP-1305 で付与済み）。

## 秘密の残る場所

- state（S3 `tfaction-state`）にトークンの値が 1 か所残る。2 回目以降の plan ファイル（非公開 S3）にも入る。
- plan / apply の表示には出ない（sensitive）。`TF_LOG=DEBUG` は使わない。

## 入れ替え・撤去

- 入れ替え: `value_wo_version` を上げる PR か、トークンの資源を作り直す PR。
- 撤去: lolice から exporter と ExternalSecret を消してから、このディレクトリの資源を消す PR を merge する。
