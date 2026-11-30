# BOXP-865: lolice 内の Unity Editor（VRChat アバター用）の noVNC 画面の入口。
#
# この画面からは Unity Hub のサインイン状態、将来は購入素材入りのプロジェクトと
# VRChat のログインセッションを操作できるので、本人だけが開けるようにする。
# - lean-reading と同じ方式: include は Owner の email のみ、require で既存の
#   GitHub IdP 経由のログインを要求する。allowed_idps も GitHub のみ。
# - tunnel 側でも Access JWT（この application の AUD）を検証する（tunnel.tf）。
# - noVNC / x11vnc 自体はパスワード無し。認証は Access に一本化し、Pod へ届く経路は
#   lolice の NetworkPolicy で同じ namespace の cloudflared に限る。
# - sd-webui などより厳しめにするため session_duration は短くする。
data "cloudflare_zero_trust_organization" "current" {
  account_id = var.account_id
}

data "cloudflare_zero_trust_access_identity_providers" "all" {
  account_id = var.account_id
}

locals {
  vrchat_unity_hostname     = "vrchat-unity.b0xp.io"
  vrchat_unity_owner_emails = ["tiyotiyouda@gmail.com"]
  github_idp_id = [
    for p in data.cloudflare_zero_trust_access_identity_providers.all.result :
    p.id if p.type == "github"
  ][0]
  # <team>.cloudflareaccess.com -> <team>, used by cloudflared JWT validation.
  zero_trust_team_name = trimsuffix(data.cloudflare_zero_trust_organization.current.auth_domain, ".cloudflareaccess.com")
}

resource "cloudflare_zero_trust_access_policy" "vrchat_unity_owner" {
  account_id = var.account_id
  name       = "policy for ${local.vrchat_unity_hostname} (owner via GitHub)"
  decision   = "allow"
  include = [
    for email in local.vrchat_unity_owner_emails : {
      email = { email = email }
    }
  ]
  require = [{
    login_method = {
      id = local.github_idp_id
    }
  }]
}

resource "cloudflare_zero_trust_access_application" "vrchat_unity" {
  zone_id                     = var.zone_id
  name                        = "Access application for ${local.vrchat_unity_hostname}"
  domain                      = local.vrchat_unity_hostname
  type                        = "self_hosted"
  session_duration            = "4h"
  allow_authenticate_via_warp = false
  allowed_idps                = [local.github_idp_id]
  auto_redirect_to_identity   = true
  enable_binding_cookie       = false
  http_only_cookie_attribute  = true
  same_site_cookie_attribute  = "lax"
  app_launcher_visible        = false
  policies                    = [{ id = cloudflare_zero_trust_access_policy.vrchat_unity_owner.id }]
}
