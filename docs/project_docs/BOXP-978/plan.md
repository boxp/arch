# BOXP-978: plan ファイルを公開 Artifacts に置かず非公開 S3 で受け渡す

正本の仕様: Obsidian `Projects/arch-required-ci-migration/spec.md` §10（R16〜R23、例 Q1〜Q15）。
旧方針（全 target の plan 一律停止、PR #16064）は本人が撤回しクローズ済み。再開・再作成はしない。

## 目的

tfaction（v2.3.5）は `plan_file_s3` 未設定のため、plan のたびに tfplan.json / tfplan.binary を公開 Artifacts に上げている。
どちらも prior_state 由来で SSM 値などの秘密を含みうる。plan/apply・drift を止めずに、plan ファイルを公開遮断した S3 で受け渡す。

## 仕組み

- plan: `plan.out` を `s3://boxp-arch-tfaction-plan-file/tfaction_plan/<run id>/<attempt>/<target>/plan.out` へ PutObject。
  公開 Artifacts には非秘密のメタ（bucket・key・SHA-256・summary・plan_hash）だけ。JSON はどこにも上げない。
- apply: 既存の照合（plan run の head SHA = PR head SHA）で選んだ run のメタを読み、S3 から取得して SHA-256 を照合（不一致なら停止）。

## 段階（2026-12-03 改訂: レビュー S1/S2 対応、仕様 R21・R23）

公開 Artifacts に秘密入り plan が新たに出る移行期間を作らないため、設定（PR-B）を先に入れ、バケット（PR-A）を後に apply する。
PR-A を先に入れると、PR-B までの間に `terraform/aws/longhorn`（SSM SecureString を管理）などの plan が従来どおり json/binary を公開しうるため。

1. PR-B（CI 定義変更 = 特権 plan が走らず、本人確認後にマージ）: `tfaction-root.yaml` の各 target group に `plan_file_s3`（bucket・`tfaction_plan/`）を設定（root には置かない。tfaction は wd → group → root の順に解決するため、root に置くと tfaction target にも効く）。
   `terraform/aws/tfaction` だけは `terraform/aws/**` より前の専用 target group に置き `plan_file_s3` を付けない（tfaction は最初に一致した group を使う。この target の state は IAM・S3 設定だけで秘密を含まない）。
   設定のテスト `tests/plan-file-s3/test-root-config.bb`（Q12/Q12b、tfaction.yaml を持つ全 target の実効値を確認）を同梱。
2. PR-B マージ後〜PR-A apply 完了まで: tfaction 以外の target の plan は S3 への PutObject に失敗して止まる（tfaction v2.3.5 `src/actions/plan/run.ts` は S3 保存に失敗すると json/binary を Artifacts に上げずに終わる = fail-closed）。
   期間を短くするため、PR-A（本 PR）は gate 通過済みの状態で待たせ、PR-B マージ直後にマージする。全 target の恒久停止ではない。
3. PR-A（本 PR）: `terraform/aws/tfaction` に
   - バケット（Block Public Access 4 項目、ACL 無効、SSE-S3、バージョニング有効、`tfaction_plan/` の現行版・非現行版とも 30 日失効）
   - バケットポリシー: 非 TLS 拒否／object 読み取りは apply ロール以外を明示 Deny（plan ロールは ReadOnlyAccess を持つため）／object 書き込みは plan ロール以外を明示 Deny
   - plan ロールに `tfaction_plan/*` への `s3:PutObject` だけの inline policy（apply ロールは既存の Administrator のまま変更なし）
   - CI 定義（`.github/**`、`tfaction-root.yaml`）には触れない（触れると特権 plan が走らず apply できない）。
   - この PR の tfaction target の plan だけは公開 Artifacts に出る（IAM・S3 設定のみで秘密を含まない）。
4. PR-A の apply 成功を確認（以後、他 target の plan は S3 に保存される）。
5. 合成データ確認: 実秘密でない canary 値を state に持つ確認用 target の PR で、Artifacts が `terraform_plan_meta_*` だけ・メタに canary なし・マージ後 apply が S3 取得と hash 照合に通ることを確かめる。
6. 結果と残る公開経路を BOXP-937 へ報告。

## 書き込み権限の範囲（レビュー S2 対応、R23）

plan ロールは全 PR branch で共有され、IAM で run ごとの key に絞れない（session tag や run 固有の主体がない）。そのため別 run の key の作成・上書きは IAM では防げない。
受け渡しの完全性は tfaction 既存の照合で守られる: apply は head SHA 照合で選んだ run の公開メタが示す key だけを読み、SHA-256 が一致しなければ止まる。
したがって上書きは apply の停止（fail-closed、plan の再実行で新しい attempt の key に保存して回復）にとどまり、別 run 用に作った key は読まれない。
上書き前の版はバージョニングで残り、調査に使える（30 日で失効）。書き込みできるのは本リポジトリに push できる者が動かす PR branch の run だけ（fork は特権 plan が走らない）。

## 対象外

一般権限の拡大、無関係な apply、既存成果物の削除、鍵操作、tailscale/lolice 個別停止（BOXP-937 §8）の解除。

## 残る経路（コードでは閉じない、報告対象）

- 旧 run の Re-run は元コミットの設定（plan_file_s3 なし）で走り、公開 Artifacts に上げうる（書込権限者の手動操作のみ）。
- tfcmt の PR コメントの plan 出力（sensitive はマスクされる）は本対応の対象外。

## 検証

- `tests/plan-file-s3/test-policy.sh`: 仕様の Q1〜Q14 を簡略化した評価器で確認（実装前は失敗、実装後は全件成功。読み取り Deny を消すと Q1/Q2、バージョニングを消すと Q13 が失敗することも確認）。
- `terraform fmt -check` / `terraform validate` 成功。
- Lean/TLA+: 不要（固定のポリシー文書と設定値の評価で、状態機械・並行の規則ではない。受け渡しの順序は tfaction 既存の head SHA 照合と hash 照合に依存し、本変更はそこを変えない）。
