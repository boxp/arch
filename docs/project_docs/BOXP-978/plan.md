# BOXP-978: 公開 Terraform plan 成果物の新規生成を止める（止血）

## 背景
- tfaction（main は v2.3.5）は `plan_file_s3` 未設定のため、plan ごとに `terraform_plan_file_*`（tfplan.binary）と `terraform_plan_json_*`（tfplan.json）を公開 Artifacts へ上げる。prior_state 由来で SSM パラメータ値などの秘密を含みうる（BOXP-968/975）。
- #16063（BOXP-937 TD-04）で止めたのは terraform/tailscale/lolice のみ。

## 方針（最小の止血）
- `plan_file_s3` は plan ロール（terraform-aws-tfaction v0.2.5）に保存先 S3 への書込権限がなく、権限拡大と apply が要るため今回は行わない。
- `wc-plan.yaml` の job `plan` の先頭 step を、target によらず失敗する guard にする（認証・checkout・tfaction より前）。
- `schedule-detect-drifts.yaml`（workflow_dispatch、tfaction plan で同じ成果物を上げる）の job `detect-drift` の先頭にも同じ guard を置く。
- Terraform target を含まない PR は従来どおり（wc-test.yaml は target が空なら plan を呼ばない）。Terraform target に触れる PR は status-check 失敗で fail-closed。

## 仕様とテスト
- 仕様: Obsidian `Projects/arch-required-ci-migration/spec.md` §9（R13〜R15、例 H1〜H6）。
- テスト: `.github/scripts/test-plan-paused-target-guard.sh`（期待値は仕様の例から）。
- Lean/TLA+: 不要（入力によらず失敗する step と step 順の構文検査のみ）。

## 閉じられない経路（報告）
- 旧 run の Re-run は元コミットの workflow 定義で走るため guard を通らない（書込権限者の手動操作が必要）。

## 範囲外
既存 run・成果物の削除、鍵の交換・失効、Terraform apply、権限拡大、plan_file_s3 導入、無関係な CI 変更。
