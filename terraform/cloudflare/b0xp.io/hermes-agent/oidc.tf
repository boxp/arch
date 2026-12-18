# BOXP-1298: Hermes v1.0.0 の gateway Webapp は、webapp.public_url を設定すると loopback bind でも
# Hermes 側のサインインを要求する。旧 dashboard と同じく Cloudflare Access だけで入れるよう、
# Access for SaaS の OIDC アプリを Hermes の self-hosted OIDC provider の IdP にする（前例:
# ../langfuse/oidc.tf）。policy は access.tf の Owner 限定 policy を共用するので、この issuer は
# Owner 以外に ID token を発行しない。Access の前段（hermes_agent アプリ）はそのまま残す。
# boxp/lolice argoproj/hermes-agent の ExternalSecret がこの SSM パラメータを読む。
data "cloudflare_zero_trust_organization" "current" {
  account_id = var.account_id
}

resource "cloudflare_zero_trust_access_application" "hermes_agent_webapp_oidc" {
  account_id                = var.account_id
  name                      = "Access for SaaS application for hermes-agent Webapp login"
  type                      = "saas"
  app_launcher_visible      = false
  allowed_idps              = [local.github_idp_id]
  auto_redirect_to_identity = true
  policies                  = [{ id = cloudflare_zero_trust_access_policy.hermes_agent_owner.id }]
  saas_app = {
    auth_type     = "oidc"
    redirect_uris = ["https://hermes-agent.b0xp.io/auth/callback"]
    # refresh_tokens: Hermes の session は ID token の期限で切れ、期限切れ時は refresh token で
    # 更新する。無いと API 呼び出しの 401 でログイン画面に戻ることがある。
    grant_types                      = ["authorization_code_with_pkce", "refresh_tokens"]
    scopes                           = ["openid", "email", "profile"]
    allow_pkce_without_client_secret = false
    refresh_token_options = {
      # Access 前段の session_duration と同じ。
      lifetime = "24h"
    }
  }
}

resource "aws_ssm_parameter" "hermes_agent_webapp_oidc_credentials" {
  name        = "hermes-agent-webapp-oidc-credentials"
  description = "for hermes-agent Webapp login through Cloudflare Access (JSON: HERMES_DASHBOARD_OIDC_ISSUER, HERMES_DASHBOARD_OIDC_CLIENT_ID, HERMES_DASHBOARD_OIDC_CLIENT_SECRET)"
  type        = "SecureString"
  # キー名は Hermes の env 名そのまま。ExternalSecret の dataFrom extract で1回に読み、
  # 同じアプリの組だけが Secret に入る。
  value = sensitive(jsonencode({
    HERMES_DASHBOARD_OIDC_ISSUER        = "https://${data.cloudflare_zero_trust_organization.current.auth_domain}/cdn-cgi/access/sso/oidc/${cloudflare_zero_trust_access_application.hermes_agent_webapp_oidc.saas_app.client_id}"
    HERMES_DASHBOARD_OIDC_CLIENT_ID     = cloudflare_zero_trust_access_application.hermes_agent_webapp_oidc.saas_app.client_id
    HERMES_DASHBOARD_OIDC_CLIENT_SECRET = cloudflare_zero_trust_access_application.hermes_agent_webapp_oidc.saas_app.client_secret
  }))

  lifecycle {
    # Cloudflare returns the secret only when the application is created.
    ignore_changes = [value]
  }
}
