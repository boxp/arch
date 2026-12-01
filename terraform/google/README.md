# terraform/google（Google Cloud の共通基盤）

boxp/arch の tfaction から、本人管理下の Google Cloud プロジェクト（既存・将来分）を Terraform で plan / apply するための共通基盤（BOXP-892 CD-04 / TD-03）。
作業ディレクトリは `terraform/google/<名前>/` に置き、`tfaction-root.yaml` の `terraform/google/**` target group 1 つで全プロジェクトを扱う。

## 認証（鍵なし）

GitHub Actions は Workload Identity Federation の短期資格情報だけで Google Cloud に入る。鍵ファイル・トークンは作らない。

| もの | 置き場所 | 内容 |
| --- | --- | --- |
| WIF Pool `github-actions` / Provider `boxp-arch` | 用途中立な基盤プロジェクト（既定 `boxp-terraform-ci`。Terraform で管理するリソースは置かない） | boxp/arch の不変 ID（repository_id / repository_owner_id）のトークンだけ受け付ける |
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

## 基盤プロジェクトの移行（TD-04）

最初の共通ペアは `boxp-longhorn-drive` に置いたため、SA のメール（`tfaction-*@boxp-longhorn-drive.iam.gserviceaccount.com`）に Longhorn 固有の名前が入っていた。
表示名ではメールは変わらないので、用途中立な基盤プロジェクト（既定 `boxp-terraform-ci`）に WIF と plan / apply の SA を 1 つずつ作り直し、tfaction をそちらへ切り替える。

1. 本人: 下の「一度きりの準備」を 1 回実行し、4 行を返す（基盤プロジェクトが無ければ請求先なしで作る。`boxp-longhorn-drive` に新ペアの試験範囲の権限を付ける。旧ペアには触れない）。
2. 作業担当: `tfaction-root.yaml` の `terraform/google/**` を新ペアへ切り替える PR を作り、CI plan（新 plan SA）で `boxp-longhorn-drive` が No changes を確認。merge 後の main push apply（新 apply SA）で 0 changed を確認。
3. 2. の確認後に、本人が旧ペア（`boxp-longhorn-drive` 内の WIF Pool と `tfaction-plan` / `tfaction-apply`）を消す。それまでは残す（切り戻し用）。state は S3 のまま変わらない。
4. 他のプロジェクトへの付与（`grant-project.sh --all`）は 2. の後に、新ペアで行う。

## 一度きりの準備（本人、Google Cloud Shell）

何度実行しても同じ結果。途中で止まった場合もそのまま再実行してよい。請求先の紐づけ・変更・解除はしない（新しい基盤プロジェクトは請求先なしのまま。WIF / IAM / SA は課金不要）。

```sh
git clone --depth 1 https://github.com/boxp/arch.git
bash arch/terraform/google/bootstrap.sh
```

- プロジェクト ID は全世界で一意。`boxp-terraform-ci` が使えないと出たら、別の中立名を引数に渡す（例 `bash arch/terraform/google/bootstrap.sh boxp-terraform-ci-2`）。`longhorn` を含む名前は拒否する。
- Cloud Shell 起動時のプロジェクト選択や請求先の案内は無視してよい（スクリプトは `--project` で対象を明示する）。
- 基盤プロジェクトを作った直後は、作成者の owner 権限や API 有効化が届くまで数分かかり、Workload Identity Pool 等の作成が `IAM_PERMISSION_DENIED` になることがある。スクリプトは権限拒否のとき実行中のアカウントの役割を確かめ、owner（または iam.workloadIdentityPoolAdmin）があれば反映待ちとして最大 10 分再試行する。役割が無ければ「実際の権限不足」と表示して止まる（権限は足さない）。どちらで止まっても、同じコマンドを再実行すれば作成済みのプロジェクト・API・Pool を再利用して続きから進む（プロジェクトは作り直さない）。
- 最後に出る 4 行（プロジェクト番号・Provider 名・SA のメール。秘密ではない）を作業担当に返す。

本人管理下の既存プロジェクトすべてに、同じ SA ペアで権限を付ける（移行 2. の後に 1 回。`boxp-longhorn-drive` と基盤プロジェクトは自動で除外）:

```sh
bash arch/terraform/google/grant-project.sh --all roles/editor
```

将来プロジェクトを作ったとき（そのプロジェクトで 1 回）:

```sh
bash arch/terraform/google/grant-project.sh <PROJECT_ID> roles/editor
```

基盤プロジェクトを既定以外の名前にした場合は、`HOST_PROJECT=<その ID>` を前に付ける。
どちらも plan 用には `roles/viewer` だけ。apply 用の役割（例 `roles/editor`）は本人が選ぶ。`roles/owner` は拒否する。
作業ディレクトリは `terraform/google/<名前>/` に置けば、同じ target group・同じ SA ペアで plan / apply される（追加の認証設定は不要）。
