# BOXP-1315 (CD-05): レビュー往復削減の試行（trial-id BOXP-1315-r1）で、判断点の識別子なし特徴量 7 項目だけを
# Clef 2 (Workers AI) に送って予測を記録するための、期限つき・最小権限の専用トークン。予測は判断に使わない。
#
# - 権限は Workers AI Read だけ（モデルの実行に足りる最小）。対象はこのアカウントだけ。
#   BOXP-1305 の測定用トークン（撤去済み）や BOXP-1312 の Account Analytics Read のトークンは流用しない。
# - expires_on（試行終了の翌日）を過ぎると Cloudflare 側で使えなくなる。撤去はこのディレクトリの資源を消す PR で行う。
# - 持つのは lolice の codex-workspace の clef2-auth-proxy（envoy）だけ。Runner とエージェントのコンテナには渡さない。
#   中継は POST /clef-2 の 1 経路・本文 4KB・1 日 30 件に限る（仕様 Projects/review-loop-trial/spec.md §8）。
# - 値は SSM へ value_wo（書き込み専用）で渡し、SSM 資源の state には残さない。
#   cloudflare_account_token の value は state（非公開 S3）に残る（プロバイダーに書き込み専用の属性がない）。
# - apply には CI 用 Cloudflare トークンの「Account API Tokens Write」が要る（BOXP-1305 で本人が追加）。無ければ apply は失敗し、何も作られない。

# 権限グループの ID は名前で引く（読取）。
data "cloudflare_account_api_token_permission_groups_list" "workers_ai_read" {
  account_id = var.account_id
  name       = "Workers AI Read"
}

resource "cloudflare_account_token" "review_loop_trial_clef2" {
  account_id = var.account_id
  name       = "BOXP-1315 review-loop-trial Clef 2 (expires with the trial)"
  expires_on = var.expires_on

  policies = [{
    effect            = "allow"
    permission_groups = [{ id = local.workers_ai_read_id }]
    resources         = jsonencode({ "com.cloudflare.api.account.${var.account_id}" = "*" })
  }]
}

resource "aws_ssm_parameter" "cloudflare_api_token" {
  name        = "/lolice/codex-workspace/clef2-trial-cloudflare-api-token"
  description = "BOXP-1315: Workers AI token for the review-loop-trial Clef 2 relay (codex-workspace clef2-auth-proxy only)"
  type        = "SecureString"

  value_wo         = cloudflare_account_token.review_loop_trial_clef2.value
  value_wo_version = 1

  tags = {
    Project = "lolice"
    Purpose = "review-loop-trial-clef2"
    Ticket  = "BOXP-1315"
  }
}

locals {
  # 名前の完全一致で 1 件に決まらなければ plan を失敗させる（別の権限を取り違えない）。
  workers_ai_read_id = one([
    for g in data.cloudflare_account_api_token_permission_groups_list.workers_ai_read.result : g.id
    if g.name == "Workers AI Read"
  ])
}
