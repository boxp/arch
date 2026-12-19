# BOXP-1305 (CD-05): Decision 候補（Gemini）の無料枠を 1 回だけ測るための、請求先なしの一時プロジェクト。
#
# - プロジェクトは本人が Cloud Shell で作成済み（2026-12-19。サービスアカウントは親なしで作れず、
#   arch#17035 の apply が 403 で拒否されたため）。新規作成せず import で取り込む。
# - plan=viewer / apply=owner は本人が grant-project.sh で付与済み（読み戻し OK）。ここでは IAM を触らない。
# - 請求先（billing_account）は書かない・変えない（ignore_changes）。読むだけにして、
#   空でなければ鍵を作らない（key.tf の precondition）。
# - 測定が済んだら、鍵と SSM を消す PR → state から外す PR の順で撤去する（README.md）。
#   プロジェクト自体の削除は本人の判断（Terraform では消さない）。

locals {
  project_id = "boxp-decision-eval-1305"
}

import {
  to = google_project.decision_eval
  id = local.project_id
}

# GCP-0010: 既存プロジェクトの import で、auto_create_network は作成時だけ効く。Compute Engine API は有効にしない。
# GCP-0079: 監査ログ設定は一時プロジェクトの範囲外。
#trivy:ignore:GCP-0010
#trivy:ignore:GCP-0079
resource "google_project" "decision_eval" {
  project_id = local.project_id
  name       = "decision-eval"

  deletion_policy = "PREVENT"

  lifecycle {
    # 書かないまま管理すると、請求先があるとき apply で外してしまう。読むだけにする。
    ignore_changes = [billing_account]
  }
}

locals {
  # 請求先が付いていないこと。読めなかった場合（provider がエラーにする）は plan 自体が失敗する。
  billing_account_empty = (
    google_project.decision_eval.billing_account == null ||
    google_project.decision_eval.billing_account == ""
  )
}
