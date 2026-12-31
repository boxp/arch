# BOXP-1014: INC-10 是正（過去の公開 plan 削除と露出の可能性がある資格情報の交換）

- 承認範囲: 親票 BOXP-989 で承認された削除 D2・交換 R2。対象は整理資料 `inc10-delete-rotate-prep-BOXP-989`（Obsidian）の該当対象だけ。
- 秘密値・成果物本体は扱わない（取得・表示・記録しない）。

## 1. 削除 D2（このリポジトリの変更なし・API 操作）

- 対象: SSM を持つ／持っていた 21 target（`aws-cost-snapshot` を除く）の `terraform_plan_json_*`・`terraform_plan_file_*`。実行前の再列挙で 3,187 件（整理資料と target 別に一致）。
- 手順: 再列挙 → 照合 → `DELETE /repos/boxp/arch/actions/artifacts/{id}` を 1 件ずつ → 再列挙で対象 0 件・対象外の減少なしを確認。
- 記録: `/home/boxp/verification-artifacts/BOXP-1014/delete/`（ID と名前だけ）。

## 2. 交換 R2

### 2.1 Terraform 生成の tunnel token（方式 T）

provider `cloudflare/cloudflare` 5.29.0 の `cloudflare_zero_trust_tunnel_cloudflared.tunnel_secret` は `RequiresReplace` がなく、Update は tunnel の Edit（PATCH）で送る。したがって:

1. `random_password.tunnel_secret` に `keepers = { rotation = "BOXP-1014" }` を足す → `random_password` が作り直される。
2. `tunnel_secret` がその場で更新される（tunnel ID・CNAME・ingress は変わらない）。
3. token の data source は変更のある資源に依存するので apply 時に読み直され、`aws_ssm_parameter` が新しい token で更新される。
4. lolice の ExternalSecret（1h 更新）が Secret を更新 → reloader 注釈（boxp/lolice #1686）で cloudflared が再起動。

前提（公開出力の保護）: tunnel の in-place 更新では plan に computed の `connections`（コネクタの接続元 IP・接続時刻）が出る。このリポジトリは公開なので、先に boxp/arch#16114（plan 前の `::add-mask::` と tfcmt の `TFCMT_MASKS`）をマージし、それ以降に tunnel の変更を PR に入れる。CI 定義と terraform を同じ PR で変えると plan が止まるため、別 PR にする。

**次に交換するときは、先に lolice の対象 ExternalSecret を `refreshInterval: 1m` に戻す。** 手順 4 の「1h 更新」はこの計画を書いた時点の値で、BOXP-1538 からふだんは 10 分。戻して同期を確かめるまで、このリポジトリの PR をマージしない。終わったら 10 分へ戻す。手順は vault `Projects/lolice-cloudflared-separation/spec.md` の「token を変える手順」。

PR は 1 target ずつ。各回の確認:

- PR の plan: `random_password` replace、tunnel `update in-place`、SSM `update in-place`、tunnel の replace がないこと。
- PR の plan コメントとログに接続元 IP・接続時刻が出ていないこと（`***` になっていること）。
- main apply 成功。
- lolice: ExternalSecret の最終同期が apply 後、cloudflared Pod が apply 後に再起動し Ready、ログに接続登録。
- 外部入口が応答（Access のログイン画面へのリダイレクトなど）。
- 旧資格情報の失効: tunnel secret の置き換え（apply ログの in-place 更新）と SSM パラメータのバージョン増加で確認。旧 token での接続試験はしない（値を扱わないため）。この点は「旧 token が拒否されることの直接確認はしていない」と記録する。

順序（優先 1 → 2）: lean-reading → argocd（2 本）→ bastion → langfuse → prometheus-operator → grafana → kubernetes-dashboard → longhorn → even-g2-lab → stable-diffusion → minecraft → vrchat-unity。hermes-agent は cloudflared が本体と同じ Pod のため本体の再起動を伴う（停止調整が要る）。

### 2.2 その他（後続 PR・本人操作）

- Access service token（argocd GitHub Actions 用、bastion、codex-workspace WARP）、longhorn backup IAM access key、minecraft RCON、prometheus-operator の tunnel secret（data 参照）: 利用側の洗い出し後に個別 PR。
- 手動投入（langfuse OIDC client secret、ark-discord-bot、codex-workspace の even-terminal-token・Nature Remo token）: 外部サービスで本人が再発行して SSM に入れる必要がある。具体的な手順を本人に取り次ぐ。
- 優先 3（Gemini API key、openclaw・openhands・lolice-member-portal の過去分）: 失効確認のみ。本人の外部サービス確認が要る。

## 3. 仕様・Lean・TLA+

この作業は既存資源の秘密値の作り直しと成果物の削除で、新しい振る舞いや状態規則を作らないため、Lean モデルと TLA+ は使わない（各 PR の plan と apply 結果、再列挙の件数比較で確かめる）。
