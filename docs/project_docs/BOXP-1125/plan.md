# BOXP-1125: HashiCorp 配布物の Renovate 自動更新を収束確認まで一時停止する

## 目的

2026-12-07 の Aikido の報告（HashiCorp の CI から release 署名鍵などが流出した疑い、公式確認なし）への暫定対策として、
boxp 配下で Renovate が実動する repo のうち、HashiCorp が発行する依存だけを自動更新の対象から一時的に外す。

## 調査結果（2026-12-07）

| repo | HashiCorp 依存 | 対応 |
| --- | --- | --- |
| arch | aqua `hashicorp/terraform`、provider `hashicorp/aws`・`google`・`random`・`time`・`null`・`tls`、`hashicorp/setup-terraform`（actions.lock の記録のみ。現行の workflow からは抽出されず、将来 workflow に直接書かれた時に rule が効く） | この PR で抑止 |
| lolice | なし（docs の言及だけ） | 変更なし |
| even-g2-lab / ark-discord-bot / kohako-hikae / hitohako-gbc / is01-linux / dotfiles / b0xp.io | なし | 変更なし |

## 変更

- `renovate.json5` に `[HASHICORP-HOLD]` の rule を 2 つ足す。
  1. packageName が `hashicorp/` で始まる依存: `dependencyDashboardApproval: true`、`automerge: false`、label `hashicorp-hold`。
  2. terraform manager の lock file maintenance: `enabled: false`（`.terraform.lock.hcl` の hashicorp provider を上げる経路を塞ぐ）。
- `docs/project_docs/BOXP-590/blockers.md` の台帳に HASHICORP-HOLD を追加（理由・解除条件）。

## しないこと

- 既存 PR の一括 Close・削除（抑止時点で該当 open PR は 0 件）、現行版の変更・手動更新、HashiCorp 以外の依存の停止、無条件な自動解除。

## 検証

- `renovate-config-validator --strict`（Renovate 45.14.1）成功。
- Renovate 45.14.1 の `applyPackageRules` に代表的な更新を通し、変更前後を比較:
  hashicorp/* 6 種は approval=true・automerge=false に変わり、cloudflare/cloudflare・tflint・opentofu は変化なし。
  terraform の lock file maintenance だけ enabled=false、npm の lock file maintenance は変化なし。
- 仕様駆動（Lean / TLA+）: 設定変更のみで状態機械や順序の規則がないため対象外。

## 解除

次の順で行い、自動では解除しない。

1. HashiCorp の公式チャネルで、鍵・資格情報の失効/再発行と影響した release の有無が公表されたことを確認する。
2. 確認結果を Owner に報告する（BOXP-1125）。
3. Owner が再開を判断した時に、rule 2 つを削除する PR を出す。
