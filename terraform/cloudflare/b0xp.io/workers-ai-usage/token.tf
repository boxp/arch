# BOXP-1312: Workers AI の当日（UTC）neurons を読むためだけの専用トークン。
# lolice の monitoring/workers-ai-usage-metrics（exporter）だけが ExternalSecret 経由で持つ。
# Runner と Hermes には渡さない（両者は既存の Grafana 読取経路で指標だけを読む）。
#
# - 権限は Account Analytics Read だけ（GraphQL Analytics API の読取。公式の案内どおりの最小）。対象はこのアカウントだけ。
#   Workers AI Read はモデルの実行に足りるため使わない。トークン管理・設定変更・課金の権限も持たせない。
# - 値は SSM へ value_wo（書き込み専用）で渡し、SSM 資源の state には残さない。
#   cloudflare_account_token の value は state（非公開 S3）に残る（プロバイダーに書き込み専用の属性がない）。
# - 入れ替えるときは value_wo_version を上げる（新しい値が SSM に書かれ、ExternalSecret が 1 時間以内に取り込む）。

# 権限グループの ID は名前で引く（読取）。
data "cloudflare_account_api_token_permission_groups_list" "account_analytics_read" {
  account_id = var.account_id
  name       = "Account Analytics Read"
}

resource "cloudflare_account_token" "workers_ai_usage" {
  account_id = var.account_id
  name       = "BOXP-1312 workers-ai-usage exporter (Account Analytics Read)"

  policies = [{
    effect            = "allow"
    permission_groups = [{ id = local.account_analytics_read_id }]
    resources         = jsonencode({ "com.cloudflare.api.account.${var.account_id}" = "*" })
  }]
}

resource "aws_ssm_parameter" "cloudflare_api_token" {
  name        = "/lolice/workers-ai-usage/cloudflare-api-token"
  description = "BOXP-1312: Account Analytics Read token for the Workers AI neurons exporter (monitoring namespace only)"
  type        = "SecureString"

  value_wo         = cloudflare_account_token.workers_ai_usage.value
  value_wo_version = 1

  tags = {
    Project = "lolice"
    Purpose = "workers-ai-usage"
    Ticket  = "BOXP-1312"
  }
}

locals {
  # 名前の完全一致で 1 件に決まらなければ plan を失敗させる（別の権限を取り違えない）。
  account_analytics_read_id = one([
    for g in data.cloudflare_account_api_token_permission_groups_list.account_analytics_read.result : g.id
    if g.name == "Account Analytics Read"
  ])
}
