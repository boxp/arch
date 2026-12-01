# BOXP-892: Longhorn の Google Drive バックアップ試験（BOXP-891）専用の Google Cloud プロジェクト。
#
# プロジェクトは本人がコンソールで作成済み（TD-01）。新規作成せず import で取り込む。
# 請求先アカウントは紐づけない（Drive API は無料枠で使い、課金を追加しない）。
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

  # 個人アカウントのため組織・フォルダに属さない。請求先も紐づけない。
  # import 後の plan で billing_account や name に差分が出たら apply せず、実物に合わせて見直す。

  deletion_policy = "PREVENT"

  lifecycle {
    prevent_destroy = true
  }
}
