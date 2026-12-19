# Gemini API だけに使える API キー。期限の項目がないので、測定後にこの資源を消して失効させる。
#
# - 請求先が空でなければ作らない（precondition）。Gemini は「請求先なし・追加請求ゼロ」限定（CD-05）。
# - 値は SSM へ value_wo（書き込み専用）で渡し、SSM 資源の state には残さない。
#   google_apikeys_key の key_string は state に残る（書き込み専用の属性がない）。無害にするのは削除。
resource "google_apikeys_key" "decision_eval_gemini" {
  project      = google_project.decision_eval.project_id
  name         = "boxp-1305-decision-eval-gemini-1"
  display_name = "BOXP-1305 decision-eval Gemini (temporary)"

  restrictions {
    api_targets {
      service = "generativelanguage.googleapis.com"
    }
  }

  lifecycle {
    precondition {
      condition     = local.billing_account_empty
      error_message = "boxp-decision-eval-1305 に請求先が付いている。Gemini は請求先なし限定（BOXP-1305 CD-05）なので鍵を作らない。"
    }
  }

  depends_on = [google_project_service.enabled]
}

resource "aws_ssm_parameter" "gemini_api_key" {
  name        = "/lolice/decision-eval/gemini-api-key"
  description = "BOXP-1305: Gemini API key (no-billing project) for the one-off measurement (temporary)"
  type        = "SecureString"

  value_wo         = google_apikeys_key.decision_eval_gemini.key_string
  value_wo_version = 1

  tags = {
    Project = "lolice"
    Purpose = "decision-eval"
    Ticket  = "BOXP-1305"
  }
}
