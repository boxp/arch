# 有効にする API は Drive だけ（rclone の Drive 呼び出しは OAuth クライアントのプロジェクトに割り当てられる）。
# 課金が発生する資源は作らない。Terraform の読取・API 有効化の割当は基盤プロジェクト boxp-terraform-ci 側で受ける。
# disable_on_destroy = false: コードから外しても API は止めない。
locals {
  enabled_services = toset([
    "drive.googleapis.com",
  ])
}

resource "google_project_service" "enabled" {
  for_each = local.enabled_services

  project = google_project.personal_mode_app.project_id
  service = each.value

  disable_on_destroy         = false
  disable_dependent_services = false
}
