# BOXP-1305 (CD-05): Decision 候補（Gemini）の無料枠を 1 回だけ測るための、請求先なしの一時プロジェクト。
#
# - 本人指示により、プロジェクトの作成も Terraform で行う（import ではなく新規作成）。
# - 請求先（billing_account）は書かない。API で作ったプロジェクトに請求先は自動では付かない。
#   apply 後の output billing_account が空であることを確かめてから、次の PR で API キーを発行する。
# - この PR では API キーを作らない（秘密は state に入らない）。
# - 測定が済んだらこのディレクトリの資源を消す（deletion_policy = "DELETE"。プロジェクトごと撤去する）。
# - 組織のない個人アカウントでは、サービスアカウントによるプロジェクト作成は Google 側で拒否されうる
#   （../README.md「権限の範囲と継承」）。apply が拒否されたら、この PR を revert して本人の作成に切り替える。

locals {
  project_id = "boxp-decision-eval-1305"
  # PR の plan 用サービスアカウント（../README.md）。秘密ではない。
  plan_service_account = "tfaction-plan@boxp-terraform-ci.iam.gserviceaccount.com"
}

# GCP-0010: 請求先がなく Compute Engine API を有効にしないので、既定ネットワークは作られない。
# GCP-0079: 監査ログ設定は一時プロジェクトの範囲外。
#trivy:ignore:GCP-0010
#trivy:ignore:GCP-0079
resource "google_project" "decision_eval" {
  project_id = local.project_id
  name       = "decision-eval"

  deletion_policy = "DELETE"
}

# 作成したサービスアカウント（tfaction-apply）は自動で owner になる。
# 以後の PR の plan がこのプロジェクトを読めるよう、plan 用に viewer だけを付ける（他のプロジェクトと同じ役割）。
resource "google_project_iam_member" "plan_viewer" {
  project = google_project.decision_eval.project_id
  role    = "roles/viewer"
  member  = "serviceAccount:${local.plan_service_account}"
}
