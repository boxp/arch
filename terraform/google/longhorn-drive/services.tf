# 有効にする API。請求先の有無に関係なく有効化できるもの（課金が発生する資源は作らない）。
# disable_on_destroy = false: コードから外しても API は止めない（WIF 認証の自己切断を避ける）。
locals {
  enabled_services = toset([
    # Longhorn バックアップ試験で rclone が使う
    "drive.googleapis.com",
    # GitHub Actions からの Workload Identity Federation（bootstrap.sh で先に有効化済みのものを宣言として持つ）
    "iam.googleapis.com",
    "iamcredentials.googleapis.com",
    "sts.googleapis.com",
    "cloudresourcemanager.googleapis.com",
    "serviceusage.googleapis.com",
    # google_project の読取で請求先の有無を確かめるのに使う（請求先の紐づけはしない）
    "cloudbilling.googleapis.com",
  ])
}

resource "google_project_service" "enabled" {
  for_each = local.enabled_services

  project = google_project.longhorn_drive.project_id
  service = each.value

  disable_on_destroy         = false
  disable_dependent_services = false
}
