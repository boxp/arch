# BOXP-428: lets a person who passed Cloudflare Access enter Langfuse without a second password.
# The application reuses the Owner-only policy of access.tf, so this issuer never signs a token for
# anyone else. boxp/lolice argoproj/langfuse reads these parameters.
data "cloudflare_zero_trust_organization" "current" {
  account_id = var.account_id
}

data "cloudflare_zero_trust_access_identity_providers" "all" {
  account_id = var.account_id
}

locals {
  github_idp_id = one([
    for p in data.cloudflare_zero_trust_access_identity_providers.all.result :
    p.id if p.type == "github"
  ])
  owner_policy = one([
    for p in data.cloudflare_zero_trust_access_policies.all.result :
    p if p.name == local.owner_policy_name
  ])
  # The account that holds OWNER in Langfuse follows the policy instead of being written twice.
  owner_emails         = [for rule in local.owner_policy.include : rule.email.email if rule.email != null]
  langfuse_oidc_issuer = "https://${data.cloudflare_zero_trust_organization.current.auth_domain}/cdn-cgi/access/sso/oidc/${cloudflare_zero_trust_access_application.langfuse_oidc.saas_app.client_id}"
}

resource "cloudflare_zero_trust_access_application" "langfuse_oidc" {
  account_id                = var.account_id
  name                      = "Access for SaaS application for Langfuse login"
  type                      = "saas"
  app_launcher_visible      = false
  allowed_idps              = [local.github_idp_id]
  auto_redirect_to_identity = true
  policies                  = [{ id = local.owner_policy_id }]
  saas_app = {
    auth_type                        = "oidc"
    redirect_uris                    = ["https://langfuse.b0xp.io/api/auth/callback/custom"]
    grant_types                      = ["authorization_code_with_pkce"]
    scopes                           = ["openid", "email", "profile"]
    allow_pkce_without_client_secret = false
  }

  lifecycle {
    precondition {
      condition     = length(local.owner_emails) == 1
      error_message = "The Owner policy must name exactly one email: Langfuse gives it OWNER."
    }
  }
}

resource "aws_ssm_parameter" "langfuse_oidc_issuer" {
  name        = "langfuse-oidc-issuer"
  description = "for langfuse login through Cloudflare Access"
  type        = "SecureString"
  value       = local.langfuse_oidc_issuer
}

resource "aws_ssm_parameter" "langfuse_oidc_client_id" {
  name        = "langfuse-oidc-client-id"
  description = "for langfuse login through Cloudflare Access"
  type        = "SecureString"
  value       = cloudflare_zero_trust_access_application.langfuse_oidc.saas_app.client_id
}

resource "aws_ssm_parameter" "langfuse_oidc_client_secret" {
  name        = "langfuse-oidc-client-secret"
  description = "for langfuse login through Cloudflare Access"
  type        = "SecureString"
  value       = cloudflare_zero_trust_access_application.langfuse_oidc.saas_app.client_secret

  lifecycle {
    # Cloudflare returns the secret only when the application is created.
    ignore_changes = [value]
  }
}

resource "aws_ssm_parameter" "langfuse_owner_email" {
  name        = "langfuse-owner-email"
  description = "Langfuse account that holds OWNER; same as the Access policy"
  type        = "SecureString"
  value       = local.owner_emails[0]
}

# BOXP-1014 (INC-10) 段階1: client secret は作成時にしか返らないため、正規の再発行は
# アプリの作り直しになる。旧アプリと旧 SSM 3件は変えずに新アプリを並べ、その issuer・
# client ID・client secret を1つの JSON 値にまとめる(読み手が1回の読み取りで必ず同じ
# アプリの組を得る)。段階2で lolice の ExternalSecret をこれに切り替え、段階3で旧アプリと
# 旧 SSM を削除する。
resource "cloudflare_zero_trust_access_application" "langfuse_oidc_rotated" {
  account_id                = var.account_id
  name                      = "Access for SaaS application for Langfuse login v2"
  type                      = "saas"
  app_launcher_visible      = false
  allowed_idps              = [local.github_idp_id]
  auto_redirect_to_identity = true
  policies                  = [{ id = local.owner_policy_id }]
  saas_app = {
    auth_type                        = "oidc"
    redirect_uris                    = ["https://langfuse.b0xp.io/api/auth/callback/custom"]
    grant_types                      = ["authorization_code_with_pkce"]
    scopes                           = ["openid", "email", "profile"]
    allow_pkce_without_client_secret = false
  }

  lifecycle {
    precondition {
      condition     = length(local.owner_emails) == 1
      error_message = "The Owner policy must name exactly one email: Langfuse gives it OWNER."
    }
  }
}

resource "aws_ssm_parameter" "langfuse_oidc_credentials" {
  name        = "langfuse-oidc-credentials"
  description = "for langfuse login through Cloudflare Access (JSON: ISSUER, CLIENT_ID, CLIENT_SECRET)"
  type        = "SecureString"
  value = sensitive(jsonencode({
    ISSUER        = "https://${data.cloudflare_zero_trust_organization.current.auth_domain}/cdn-cgi/access/sso/oidc/${cloudflare_zero_trust_access_application.langfuse_oidc_rotated.saas_app.client_id}"
    CLIENT_ID     = cloudflare_zero_trust_access_application.langfuse_oidc_rotated.saas_app.client_id
    CLIENT_SECRET = cloudflare_zero_trust_access_application.langfuse_oidc_rotated.saas_app.client_secret
  }))

  lifecycle {
    # Cloudflare returns the secret only when the application is created.
    ignore_changes = [value]
  }
}
