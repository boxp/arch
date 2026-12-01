# BOXP-892: Longhorn の Google Drive バックアップ試験（BOXP-891）専用の Google Cloud プロジェクト。
#
# プロジェクトは本人がコンソールで作成済み（TD-01）。新規作成せず import で取り込む。
# 請求先は本人がコンソールで設定した既存の状態をそのまま維持する（BOXP-892 CD-03）。
# Terraform は請求先を設定・変更・解除しない（ignore_changes）。
# OAuth の同意画面・クライアントは公式に API / Terraform で作れないため、ここでは管理しない
# （README.md「コード化しないもの」を参照）。

locals {
  project_id = "boxp-longhorn-drive"
}

import {
  to = google_project.longhorn_drive
  id = local.project_id
}

resource "google_project" "longhorn_drive" {
  project_id = local.project_id
  name       = "boxp-longhorn-drive"

  # 個人アカウントのため組織・フォルダに属さない。
  # billing_account は書かない。書かないまま管理すると、既存の請求先があるとき plan が
  # 「請求先 → null」を出し、apply で請求先を外してしまう（provider の updateProjectBillingAccount）。
  # そのため ignore_changes で読むだけにし、既存の請求先を変えない。
  # import 後の plan で name に差分や削除・再作成が出たら apply せず、実物に合わせて見直す。

  deletion_policy = "PREVENT"

  lifecycle {
    prevent_destroy = true
    ignore_changes  = [billing_account]
  }
}
