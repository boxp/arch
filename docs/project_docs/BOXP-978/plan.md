# BOXP-978: plan ファイルを公開 Artifacts に置かず非公開 S3 で受け渡す

正本の仕様: Obsidian `Projects/arch-required-ci-migration/spec.md` §10（R16〜R22、例 Q1〜Q12）。
旧方針（全 target の plan 一律停止、PR #16064）は本人が撤回しクローズ済み。再開・再作成はしない。

## 目的

tfaction（v2.3.5）は `plan_file_s3` 未設定のため、plan のたびに tfplan.json / tfplan.binary を公開 Artifacts に上げている。
どちらも prior_state 由来で SSM 値などの秘密を含みうる。plan/apply・drift を止めずに、plan ファイルを公開遮断した S3 で受け渡す。

## 仕組み

- plan: `plan.out` を `s3://boxp-arch-tfaction-plan-file/tfaction_plan/<run id>/<attempt>/<target>/plan.out` へ PutObject。
  公開 Artifacts には非秘密のメタ（bucket・key・SHA-256・summary・plan_hash）だけ。JSON はどこにも上げない。
- apply: 既存の照合（plan run の head SHA = PR head SHA）で選んだ run のメタを読み、S3 から取得して SHA-256 を照合（不一致なら停止）。

## 段階

1. PR-A（本 PR）: `terraform/aws/tfaction` に
   - バケット（Block Public Access 4 項目、ACL 無効、SSE-S3、`tfaction_plan/` 30 日失効）
   - バケットポリシー: 非 TLS 拒否／object 読み取りは apply ロール以外を明示 Deny（plan ロールは ReadOnlyAccess を持つため）／object 書き込みは plan ロール以外を明示 Deny
   - plan ロールに `tfaction_plan/*` への `s3:PutObject` だけの inline policy（apply ロールは既存の Administrator のまま変更なし）
   - CI 定義（`.github/**`、`tfaction-root.yaml`）には触れない（触れると特権 plan が走らず apply できない）。
   - この PR の tfaction target の plan だけは従来どおり公開 Artifacts に出る（IAM・S3 設定のみで秘密を含まない。bootstrap 上不可避）。
2. PR-A のマージと apply 成功を確認。
3. PR-B: `tfaction-root.yaml` の root に `plan_file_s3`（bucket・`tfaction_plan/`）を設定し、ポリシーのテストを CI（path-filter）へ組み込む。
4. 合成データ確認: 実秘密でない canary 値を state に持つ確認用 target の PR で、Artifacts が `terraform_plan_meta_*` だけ・メタに canary なし・マージ後 apply が S3 取得と hash 照合に通ることを確かめる。
5. 結果と残る公開経路を BOXP-937 へ報告。

## 対象外

一般権限の拡大、無関係な apply、既存成果物の削除、鍵操作、tailscale/lolice 個別停止（BOXP-937 §8）の解除。

## 残る経路（コードでは閉じない、報告対象）

- 旧 run の Re-run は元コミットの設定（plan_file_s3 なし）で走り、公開 Artifacts に上げうる（書込権限者の手動操作のみ）。
- tfcmt の PR コメントの plan 出力（sensitive はマスクされる）は本対応の対象外。

## 検証

- `tests/plan-file-s3/test-policy.sh`: 仕様の Q1〜Q11 を簡略化した評価器で確認（実装前は失敗、実装後は全件成功。読み取り Deny を消すと Q1/Q2 が失敗することも確認）。
- `terraform fmt -check` / `terraform validate` 成功。
- Lean/TLA+: 不要（固定のポリシー文書と設定値の評価で、状態機械・並行の規則ではない。受け渡しの順序は tfaction 既存の head SHA 照合と hash 照合に依存し、本変更はそこを変えない）。
