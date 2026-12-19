# 有効にする API は Gemini API と API キーの管理だけ。課金が発生する資源は作らない（請求先がないので作れない）。
# disable_on_destroy = false: 撤去で API は無効化しない（鍵の削除で使えなくなる）。
locals {
  enabled_services = toset([
    "generativelanguage.googleapis.com", # Gemini API
    "apikeys.googleapis.com",            # API キーの作成
  ])
}

resource "google_project_service" "enabled" {
  for_each = local.enabled_services

  project = google_project.decision_eval.project_id
  service = each.value

  disable_on_destroy         = false
  disable_dependent_services = false
}
