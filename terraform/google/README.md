# terraform/google（Google Cloud の共通基盤）

boxp/arch の tfaction から、本人管理下の Google Cloud プロジェクト（既存・将来分）を Terraform で plan / apply するための共通基盤（BOXP-892 CD-04 / TD-03）。
作業ディレクトリは `terraform/google/<名前>/` に置き、`tfaction-root.yaml` の `terraform/google/**` target group 1 つで全プロジェクトを扱う。

## 認証（鍵なし）

GitHub Actions は Workload Identity Federation の短期資格情報だけで Google Cloud に入る。鍵ファイル・トークンは作らない。

| もの | 置き場所 | 内容 |
| --- | --- | --- |
| WIF Pool `github-actions` / Provider `boxp-arch` | 基盤プロジェクト（既定 `boxp-longhorn-drive`） | boxp/arch の不変 ID（repository_id / repository_owner_id）のトークンだけ受け付ける |
| SA `tfaction-plan` | 同上 | boxp/arch のどのワークフローからでも借用可。各プロジェクトで `roles/viewer` だけ |
| SA `tfaction-apply` | 同上 | `event_name:ref` が `push:refs/heads/main` のときだけ借用可（main 上の workflow_dispatch / schedule は不可）。各プロジェクトで `roles/viewer` ＋ そのプロジェクトで渡した役割 |

## 権限の範囲と継承

- 個人アカウントで組織がないため、プロジェクトより上（組織・フォルダ）で継承させる場所がない。
  組織レベルの付与は配下すべてに継承されるが、組織がなければプロジェクトが最上位になる
  （<https://docs.cloud.google.com/iam/docs/resource-hierarchy-access-control>）。
  → CI の実行主体は全プロジェクト共通の 1 ペア（`tfaction-plan` / `tfaction-apply`）のまま増やさず、各プロジェクトにこのペアへの権限を付ける。
    既存分は [`grant-project.sh`](./grant-project.sh) `--all` で 1 回、将来分は作成後にプロジェクト ID を指定して 1 回。
- サービスアカウントは組織の外でプロジェクトを作れない（<https://docs.cloud.google.com/resource-manager/docs/creating-managing-projects>）。
  新しいプロジェクトは本人がコンソールで作り、Terraform へは import で取り込む。
- 将来 Google Workspace / Cloud Identity の組織を持ったら、組織かフォルダに付けて継承させる形に移せる。
- `grant-project.sh` は plan 用に `roles/viewer` だけ、apply 用に `roles/viewer` と引数の役割だけを付ける。`roles/owner` は付けない。
  目安: 一般のリソース → `roles/editor`、IAM もコードで管理 → `roles/resourcemanager.projectIamAdmin` を追加。
- `boxp-longhorn-drive` は Longhorn 試験の範囲（CD-01）で、apply は `roles/viewer` ＋ `roles/serviceusage.serviceUsageAdmin` だけ。

## 一度きりの準備（本人、Google Cloud Shell）

何度実行しても同じ結果。途中で止まった場合もそのまま再実行してよい。課金が有効な既存プロジェクトでも止まらず、請求先の紐づけ・変更・解除はしない。

```sh
git clone --depth 1 --branch feature-BOXP-892-google-longhorn-drive https://github.com/boxp/arch.git
bash arch/terraform/google/bootstrap.sh boxp-longhorn-drive
```

- Cloud Shell 起動時のプロジェクト選択や請求先の案内は無視してよい（スクリプトは `--project` で対象を明示する）。
- 以前の版は「請求先が有効」で止まっていた。課金が有効なまま、上のコマンドを再実行すればよい。
- 最後に出る 4 行（プロジェクト番号・Provider 名・SA のメール。秘密ではない）を作業担当に返す。

本人管理下の既存プロジェクトすべてに、同じ SA ペアで権限を付ける（1 回。`boxp-longhorn-drive` は CD-01 の範囲のため自動で除外）:

```sh
bash arch/terraform/google/grant-project.sh --all roles/editor
```

将来プロジェクトを作ったとき（そのプロジェクトで 1 回）:

```sh
bash arch/terraform/google/grant-project.sh <PROJECT_ID> roles/editor
```

どちらも plan 用には `roles/viewer` だけ。apply 用の役割（例 `roles/editor`）は本人が選ぶ。`roles/owner` は拒否する。
作業ディレクトリは `terraform/google/<名前>/` に置けば、同じ target group・同じ SA ペアで plan / apply される（追加の認証設定は不要）。

