# Store Cloudflare Access credentials in AWS SSM Parameter Store
# BOXP-1014 (INC-10) 段階1: 新 token の ID と secret を1つの値にまとめ、読み手が1回の
# 読み取りで必ず同じ token のペアを得るようにする(段階2で workflow をこれに切り替える)。
# policy が新 token を許可してから書き込む(depends_on)。
resource "aws_ssm_parameter" "cf_access_credentials" {
  name        = "bastion-cf-access-credentials"
  description = "Cloudflare Access service token for bastion (JSON: client_id, client_secret)"
  type        = "SecureString"
  value = sensitive(jsonencode({
    client_id     = cloudflare_zero_trust_access_service_token.github_actions_rotated.client_id
    client_secret = cloudflare_zero_trust_access_service_token.github_actions_rotated.client_secret
  }))

  depends_on = [cloudflare_zero_trust_access_policy.bastion]
}
