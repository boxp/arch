output "project_id" {
  description = "Longhorn Drive 試験用 Google Cloud プロジェクトの ID"
  value       = google_project.longhorn_drive.project_id
}

output "project_number" {
  description = "Longhorn Drive 試験用 Google Cloud プロジェクトの番号（秘密ではない）"
  value       = google_project.longhorn_drive.number
}

output "enabled_services" {
  description = "Terraform で有効化を宣言している API"
  value       = sort([for s in google_project_service.enabled : s.service])
}
