# BOXP-1297: blog.b0xp.io ブログ（boxp/arch apps/blog）の非公開プレビュー blog-stage.b0xp.io。
#
# - 配信は Workers Static Assets の Worker boxp-blog-stage（route blog-stage.b0xp.io/*、.github/workflows/deploy-blog-stage.yml
#   が wrangler で作る）。Worker と route は wrangler の管理で、ここでは DNS と Cloudflare Access だけを持つ。
# - stage は本人の確認用なので、portfolio stage（terraform/cloudflare/b0xp.io/portfolio/access.tf）と同じく、
#   GitHub IdP 経由でログインした本人のメールアドレスだけを許可する。noindex / robots.txt Disallow は併用するが
#   アクセス制御の代わりではない。原稿は公開リポジトリにあるので、機微情報は置かない。
# - 公開ドメイン blog.b0xp.io の DNS・production の Worker はここでは作らない（公開 DNS・本番公開は別承認）。

locals {
  blog_stage_domain = "blog-stage.b0xp.io"

  github_idp_id = [
    for p in data.cloudflare_zero_trust_access_identity_providers.all.result :
    p.id if p.type == "github"
  ][0]

  # stage を閲覧できる本人の GitHub アカウントのメールアドレス（portfolio stage と同じ値）。
  blog_stage_owner_emails = ["tiyotiyouda@gmail.com"]
}

data "cloudflare_zero_trust_access_identity_providers" "all" {
  account_id = var.account_id
}

# Worker の route が全リクエストに応答するので、レコードは proxied であればよい。
# 100:: は Cloudflare が案内している originless の宛先（lolice-lineage / lolice-architecture と同じ）。
resource "cloudflare_dns_record" "blog_stage" {
  zone_id = var.zone_id
  name    = local.blog_stage_domain
  content = "100::"
  type    = "AAAA"
  ttl     = 1
  proxied = true

  # Access を先に置き、名前が引けた時点で Access の内側にあるようにする。
  depends_on = [cloudflare_zero_trust_access_application.blog_stage]
}

resource "cloudflare_zero_trust_access_policy" "blog_stage_owner" {
  account_id = var.account_id
  name       = "policy for ${local.blog_stage_domain} (owner only)"
  decision   = "allow"
  include = [
    for email in local.blog_stage_owner_emails : {
      email = { email = email }
    }
  ]
  require = [{
    login_method = {
      id = local.github_idp_id
    }
  }]
}

resource "cloudflare_zero_trust_access_application" "blog_stage" {
  zone_id          = var.zone_id
  name             = "Access application for ${local.blog_stage_domain}"
  domain           = local.blog_stage_domain
  session_duration = "24h"
  type             = "self_hosted"
  policies         = [{ id = cloudflare_zero_trust_access_policy.blog_stage_owner.id }]
}
