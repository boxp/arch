output "project_id" {
  description = "Decision 候補（Gemini）の測定用一時プロジェクトの ID"
  value       = google_project.decision_eval.project_id
}

output "project_number" {
  description = "同プロジェクトの番号（秘密ではない）"
  value       = google_project.decision_eval.number
}

output "billing_account" {
  description = "請求先。空（請求先なし）であることを apply の出力で確かめる"
  value       = google_project.decision_eval.billing_account
}

output "enabled_services" {
  description = "Terraform で有効化を宣言している API"
  value       = sort([for s in google_project_service.enabled : s.service])
}
