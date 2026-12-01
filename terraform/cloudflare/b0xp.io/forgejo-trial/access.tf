# BOXP-880: GitHub 代替候補 Forgejo の試用環境（forgejo-trial.b0xp.io）を本人限定にする。
#
# - 既存の本人限定入口と同じ方式（hitohako-stage / portfolio-stage と同じ）:
#   include は Owner の email のみ、require で GitHub IdP 経由のログインを要求する。
#   GitHub でログインした全員（login_method のみの include）にはしない。
# - Forgejo 自体もサインイン必須・新規登録無効にする（lolice argoproj/forgejo-trial）。
#   Access はその手前の入口で、Forgejo のログインの代替ではない。
# - 試用のみ。外部公開・利用者追加はしない。片付けはこのディレクトリの削除で行う。

data "cloudflare_zero_trust_access_identity_providers" "all" {
  account_id = var.account_id
}

locals {
  github_idp_id = [
    for p in data.cloudflare_zero_trust_access_identity_providers.all.result :
    p.id if p.type == "github"
  ][0]

  # 試用環境を使える Owner のメールアドレス（hitohako-stage の stage_owner_emails と同じ値）。
  owner_emails = ["tiyotiyouda@gmail.com"]
}

resource "cloudflare_zero_trust_access_policy" "forgejo_trial_owner" {
  account_id = var.account_id
  name       = "policy for ${local.domain} (owner only)"
  decision   = "allow"
  include = [
    for email in local.owner_emails : {
      email = { email = email }
    }
  ]
  require = [{
    login_method = {
      id = local.github_idp_id
    }
  }]
}

resource "cloudflare_zero_trust_access_application" "forgejo_trial" {
  zone_id          = var.zone_id
  name             = "Access application for ${local.domain}"
  domain           = local.domain
  session_duration = "24h"
  type             = "self_hosted"
  policies         = [{ id = cloudflare_zero_trust_access_policy.forgejo_trial_owner.id }]
}
