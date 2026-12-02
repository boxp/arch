# terraform/google（Google Cloud の共通基盤）

boxp/arch の tfaction から、本人管理下の Google Cloud プロジェクト（既存・将来分）を Terraform で plan / apply するための共通基盤（BOXP-892 CD-04 / TD-04、BOXP-902）。
作業ディレクトリは `terraform/google/<名前>/` に置き、`tfaction-root.yaml` の `terraform/google/**` target group 1 つで全プロジェクトを扱う。

## 認証（鍵なし）

GitHub Actions は Workload Identity Federation の短期資格情報だけで Google Cloud に入る。鍵ファイル・トークンは作らない。

| もの | 置き場所 | 内容 |
| --- | --- | --- |
| WIF Pool `github-actions` / Provider `boxp-arch` | 用途中立な基盤プロジェクト `boxp-terraform-ci` | boxp/arch の不変 ID（repository_id / repository_owner_id）のトークンだけ受け付ける |
| SA `tfaction-plan` | 同上 | boxp/arch のどのワークフローからでも借用可（PR の plan）。全プロジェクトで `roles/viewer` |
| SA `tfaction-apply` | 同上 | `.github/workflows/apply.yaml` が main への push で動いたジョブだけ借用可（属性 `tf_apply`）。全プロジェクトで `roles/owner` |

### apply を信頼済み main の経路に限る（BOXP-902）

`roles/owner` を付ける前提として、apply 用 SA の借用条件を次の 3 つすべてを満たすトークンに絞る（`apply-path.sh` の `TF_APPLY_EXPR`。`bootstrap.sh` と `grant-project.sh` が共有）。

- `event_name == 'push'`（main の workflow_dispatch / schedule は不可）
- `ref == 'refs/heads/main'`
- `workflow_ref == 'boxp/arch/.github/workflows/apply.yaml@refs/heads/main'`（最上位ワークフロー。apply ジョブは再利用可能ワークフローではないので job_workflow_ref は使わない。main push で動く他のワークフロー、例 `apply-ansible.yml` は不可）

main は ruleset で PR 必須・`status-check` 必須（admin のみバイパス可）。したがって apply で動くコードは PR を通って main に入ったものだけになる。
BOXP-892 の旧条件（`attribute.event_ref/push:refs/heads/main`）は main push の全ワークフローを通すため、`bootstrap.sh` の再実行で外す。
`grant-project.sh` は owner を付ける前に、apply 用 SA の許可が上の条件 1 つだけで、ユーザー管理の鍵がないことを読み取りで確かめ（Provider の式と attribute condition は完全一致、鍵一覧を読めなければ確認できないものとして扱う）、満たさなければ何も付けずに止まる。

## 権限の範囲と継承

- 方針（BOXP-902 本人指示）: 本人管理下の全プロジェクト（`boxp-longhorn-drive`・基盤 `boxp-terraform-ci` を含む、将来分も）で plan=`roles/viewer`、apply=`roles/owner`。旧案の `roles/editor`・対象除外はこの方針で置き換えた。
- 個人アカウントで組織がないため、プロジェクトより上（組織・フォルダ）で継承させる場所がない。
  組織レベルの付与は配下すべてに継承されるが、組織がなければプロジェクトが最上位になる
  （<https://docs.cloud.google.com/iam/docs/resource-hierarchy-access-control>）。
  → CI の実行主体は全プロジェクト共通の 1 ペアのまま増やさず、各プロジェクトにこのペアへの権限を付ける。
    既存分は [`grant-project.sh`](./grant-project.sh) `--all` で 1 回、将来分は作成後にプロジェクト ID を指定して 1 回。
- サービスアカウントは組織の外でプロジェクトを作れない（<https://docs.cloud.google.com/resource-manager/docs/creating-managing-projects>）。
  新しいプロジェクトは本人がコンソールで作り、Terraform へは import で取り込む。
- 将来 Google Workspace / Cloud Identity の組織を持ったら、組織かフォルダに付けて継承させる形に移せる。
- `boxp-longhorn-drive` の Terraform コード（import と API 有効化のみ、請求先は `ignore_changes`）は BOXP-892 のまま。権限が owner になっても、コードの範囲は PR レビューで決める。
- 付与が Google 側で拒否された場合、スクリプトは別の役割（editor 等）で代用せず、拒否されたプロジェクトとエラーを表示して失敗で終わる。

## 一度きりの準備（本人、Google Cloud Shell）

何度実行しても同じ結果。途中で止まった場合もそのまま再実行してよい。請求先の紐づけ・変更・解除はしない。

```sh
git clone --depth 1 https://github.com/boxp/arch.git
bash arch/terraform/google/bootstrap.sh          # apply の借用条件を apply.yaml の main push だけに絞る（既存の基盤を再利用）
bash arch/terraform/google/grant-project.sh --all  # 見える ACTIVE な全プロジェクトに plan=viewer / apply=owner を付けて読み戻す
```

- `grant-project.sh` の最後に出る読み戻しの表（`<プロジェクト ID>  plan=roles/viewer:OK  apply=roles/owner:OK`。秘密ではない）を作業担当に返す。
  `NG` や「付与できなかったプロジェクト」が出たら、その表示もそのまま返す。
- 付けずに確かめるだけなら `bash arch/terraform/google/grant-project.sh --check`。
- プロジェクト ID は全世界で一意。基盤を `boxp-terraform-ci` 以外にした場合は、`bootstrap.sh <ID>`、`HOST_PROJECT=<ID> bash grant-project.sh ...` とする。`longhorn` を含む基盤名は拒否する。
- 基盤プロジェクトを作った直後は、作成者の owner 権限や API 有効化が届くまで数分かかり、Workload Identity Pool 等の作成が `IAM_PERMISSION_DENIED` になることがある。`bootstrap.sh` は権限拒否のとき実行中のアカウントの役割を確かめ、owner（または iam.workloadIdentityPoolAdmin）があれば反映待ちとして最大 10 分再試行する。役割が無ければ「実際の権限不足」と表示して止まる（権限は足さない）。

将来プロジェクトを作ったとき（そのプロジェクトで 1 回）:

```sh
bash arch/terraform/google/grant-project.sh <PROJECT_ID>
```

作業ディレクトリは `terraform/google/<名前>/` に置けば、同じ target group・同じ SA ペアで plan / apply される（追加の認証設定は不要）。

## 旧ペア

BOXP-892 で最初に `boxp-longhorn-drive` に置いた旧ペア（同プロジェクト内の WIF Pool と `tfaction-plan` / `tfaction-apply`）は tfaction から使っていない。撤去は本人の判断で後日（BOXP-902 の対象外）。

## 反映結果（BOXP-902、2026-12-02）

- 本人が Cloud Shell で `bootstrap.sh` → `grant-project.sh --all` を実行。読み戻しの表は 14 プロジェクトで、すべて `plan=roles/viewer:OK  apply=roles/owner:OK`（`boxp-terraform-ci`・`boxp-longhorn-drive` を含む）。
- `--all` は実行したアカウントから見える ACTIVE なプロジェクトだけが対象。表に出なかったプロジェクト（例: 後から作ったもの、別アカウントのもの）には付いていないので、`grant-project.sh <PROJECT_ID>` で個別に付ける。
