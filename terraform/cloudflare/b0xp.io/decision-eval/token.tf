# BOXP-1305 (CD-05): Clef 2 (Workers AI) を合成例 40 件・1 回だけ測るための、期限つき・最小権限のトークン。
# 測定が済んだら、このディレクトリの資源を消す PR で撤去する（README.md）。
#
# - 権限は Workers AI Read だけ（モデルの実行に足りる最小）。対象はこのアカウントだけ。
# - expires_on を過ぎると Cloudflare 側で使えなくなる（撤去を忘れても止まる）。
# - 値は SSM へ value_wo（書き込み専用）で渡し、SSM 資源の state には残さない。
#   cloudflare_account_token の value は state に残る（プロバイダーに書き込み専用の属性がない）。
#   残った値を無害にするのは失効と削除。
# - apply には CI 用 Cloudflare トークンの「Account API Tokens Write」が要る（本人が 2026-12-19 に追加、CD-05）。無ければ apply は失敗し、何も作られない。

# 権限グループの ID は名前で引く（読取）。
data "cloudflare_account_api_token_permission_groups_list" "workers_ai_read" {
  account_id = var.account_id
  name       = "Workers AI Read"
}

resource "cloudflare_account_token" "decision_eval_clef2" {
  account_id = var.account_id
  name       = "BOXP-1305 decision-eval Clef 2 (temporary)"
  expires_on = var.expires_on

  policies = [{
    effect            = "allow"
    permission_groups = [{ id = local.workers_ai_read_id }]
    resources         = jsonencode({ "com.cloudflare.api.account.${var.account_id}" = "*" })
  }]
}

resource "aws_ssm_parameter" "cloudflare_api_token" {
  name        = "/lolice/decision-eval/cloudflare-api-token"
  description = "BOXP-1305: Workers AI token for the one-off Clef 2 measurement (temporary)"
  type        = "SecureString"

  value_wo         = cloudflare_account_token.decision_eval_clef2.value
  value_wo_version = 1

  tags = {
    Project = "lolice"
    Purpose = "decision-eval"
    Ticket  = "BOXP-1305"
  }
}

locals {
  # 名前の完全一致で 1 件に決まらなければ plan を失敗させる（別の権限を取り違えない）。
  workers_ai_read_id = one([
    for g in data.cloudflare_account_api_token_permission_groups_list.workers_ai_read.result : g.id
    if g.name == "Workers AI Read"
  ])
}
