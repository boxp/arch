output "project_id" {
  description = "Longhorn Drive 試験の OAuth クライアントを置く Personal mode プロジェクトの ID"
  value       = google_project.personal_mode_app.project_id
}

output "project_number" {
  description = "同プロジェクトの番号（秘密ではない。本人申告の候補 706050550888 との照合に使う）"
  value       = google_project.personal_mode_app.number
}

output "enabled_services" {
  description = "Terraform で有効化を宣言している API"
  value       = sort([for s in google_project_service.enabled : s.service])
}
