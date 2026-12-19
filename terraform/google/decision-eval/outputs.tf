output "project_id" {
  description = "Decision 候補（Gemini）の測定用一時プロジェクトの ID"
  value       = google_project.decision_eval.project_id
}

output "project_number" {
  description = "同プロジェクトの番号（秘密ではない）"
  value       = google_project.decision_eval.number
}

output "billing_account_empty" {
  description = "請求先が付いていなければ true。plan の表示で確かめる（false なら鍵の precondition で止まる）"
  value       = local.billing_account_empty
}

output "enabled_services" {
  description = "Terraform で有効化を宣言している API"
  value       = sort([for s in google_project_service.enabled : s.service])
}
