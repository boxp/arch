# BOXP-1159: 本番 Hermes Agent を v1.0.0 に更新して反映を確認する

## 背景

- 本番の Hermes Agent は `docker.io/nousresearch/hermes-agent:v0.23.6` を base にした
  `ghcr.io/boxp/arch/hermes-agent`。上流の公式安定版 v1.0.0（2026-12-08 公開）へ本人承認のうえ更新する。
- BOXP-313 / BOXP-763 の Renovate rule は `allowedVersions: /^v?0\.[0-9]+\.[0-9]+$/` で v0.x に限っていたため、
  v1.0.0 の更新 PR は作られていなかった（再利用できる既存 PR なし）。
- 承認は v1.0.0 への更新に限る。major の自動 merge は従来どおり無効（`matchUpdateTypes: ["major"]` の rule は不変）。

## 一次資料で確認した上流の現状（2026-12-09）

| 項目 | 値 |
|---|---|
| 最新安定版 | v1.0.0（GitHub release 2026-12-08、prerelease でない） |
| Docker Hub `nousresearch/hermes-agent:v1.0.0` | index digest `sha256:0e964bd756f03328d591d12e5457259fdc494f014defc800dfe36798f9d392a8`（linux/amd64 + linux/arm64、`stable`/`latest` と同一） |
| 出自 | annotated tag `v1.0.0` の `dockerManifestDigest` が同じ digest（commit `2e0157dd`） |

## 変更

1. `docker/hermes-agent/Dockerfile`: `FROM …:v1.0.0@sha256:0e964bd7…`（tag + index digest 固定の形は維持）。
   独自 patch は無い（BOXP-556）ので他の行は変更なし。build 内の curl / CA / certifi 下限検査、`ob`・`bb` 検査はそのまま通る。
2. `renovate.json5`: `allowedVersions` を `/^v?[0-9]\.[0-9]+\.[0-9]+$/`（major 1 桁の SemVer 安定版）へ。
   v1.x の patch / minor を今後も追うため。日付形式 `v2026.x` は major 4 桁なので入らない。
   v1.x の minor / patch は既存 BOXP-763 の候補 image 検証つき automerge、major（v2 以降）は手動のまま。

## 上流 Upgrade notes と本番構成の照合

| 上流の変更 | 本番での扱い |
|---|---|
| 汎用 webhook の旧 `X-Webhook-Signature`（body のみ）が 401 | Task Board dispatcher は `X-Webhook-Signature-V2` + timestamp、Alertmanager は `X-Gitlab-Token`。影響なし |
| `hermes_state` / `SessionDB` が互換 module に（v0.27.0 で削除） | kohako-g2-context が `SessionDB(read_only=True)` を使う。v1.0.0 では互換 module が警告つきで動く。移行は別途 |
| `dashboard.sessions` 未設定時、dashboard の chat は gateway 側で実行 | dashboard は loopback + Cloudflare Access のまま。public URL は設定しない（BOXP-313 障害 1 の再発条件を作らない） |
| 自律実行の turn は merge / release / main への push を拒否 | Hermes の cron / webhook は push しない。影響なし |
| Feishu 等 6 platform・ByteRover/RetainDB memory が plugin へ | 本番は未使用 |
| 新しい公式既定 plugin | BOXP-1158 の方針（無効化せず有効にして kohako-home/G2 と揃える）に従う。本チケットで無効化・警告抑止はしない |

## 検証（候補 image、本番データには触れない）

- 候補 build: `hermes --version` → `Hermes Agent v1.0.0 … upstream 2e0157dd`。
- lolice `tests/hermes-agent/notify-lab` stage2（CI の `hermes-agent-candidate` と同じ）を v1.0.0 で実行し check-stage2.bb で判定。
- 切り戻し: v0.23.6 で stage2 を一通り走らせたデータ（config / state.db / cron / webhook / boxp-notify）に
  v1.0.0 の init container + gateway を載せ替え → 再び v0.23.6 に戻し、それぞれで起動・既存 session と cron の読出し・
  Task Board 通知・cron 実行・設定と秘密ファイルの不変を確認する。
- API（kohako-studio / G2 BFF が使う経路）: API key なし 401、`/v1/toolsets`、`/v1/runs`、承認（`pending_controls` → deny）、`/api/sessions`。

## ロールアウト

1. arch PR → 必須 CI（`hermes-agent-candidate` を含む）・codex review → 手動 merge（major のため）。
2. `Build Hermes Agent Image` が `ghcr.io/boxp/arch/hermes-agent:sha-<short>` を push →
   argocd-image-updater が lolice `.argocd-source-hermes-agent.yaml` を書き戻し → Argo sync → Pod 再作成。
3. 読み戻し: Pod の image tag、起動ログの版、Prometheus / Loki で gateway 稼働・通知・cron・API の回帰を確認。

## ロールバック

- image: lolice `argoproj/hermes-agent/.argocd-source-hermes-agent.yaml` を更新前の tag に戻す（または本 PR を revert して再 build）。
- 設定・state.db: 候補検証で v1.0.0 が書いたデータを v0.23.6 が読めることを確認済み（結果は PR に記載）。
  上流の起動時移行は `backups/config/` に移行前 config を残す。

## Lean / TLA+

- 使わない。依存 image の版更新と Renovate の版範囲の設定変更で、状態機械として述べる新しい規則がないため。
  回帰は既存の notify lab（stage2）と切り戻しの実行比較で確認する。

## スコープ外

- 新しい公開口・クラウド連携（Hermes Cloud、remote machine 等）・権限・課金の追加、承認設定の変更。
- kohako-x-daily が参照する `tools.x_search_tool` は v0.23.6 時点で既に上流から無くなっている（今回の更新とは独立した既存不具合の疑い）。別チケットで扱う。
- `hermes_state` から storage interface への移行（v0.27.0 までに別チケット）。
