# BOXP-1557: kohako CLI（IS01・PC）の「登録した端末」の入口。
# 仕様: Obsidian Projects/is01/kohako-cui-trusted-device.md
#
# スマホ中継（kohako_phone_relay.tf）と同じ形。
# - 端末用の Access service token を 1 本作り、/kohako/cli-device/ の下だけに限った Access application を置く。
#   本人のログインでは通らず、token は家の画面・ほかの API には届かない（AUD が違う）。
# - tunnel.tf の端末用 ingress（家の ingress より前）は、この application の AUD の JWT だけを受け付ける。
# - token は「家の署名の確認の手前」まで通すだけ。読む・話すには、家に登録した端末ごとの鍵の署名が要る（BFF が確かめる）。
# - client id・client secret・AUD は SSM（SecureString、JSON）に置き、lolice の ExternalSecret が BFF の env へ渡す。
#   BFF は、本人が QR ログイン中に登録した端末にだけ、id と secret を渡す。
# - 端末の紛失時: 家の画面の 設定 →「登録した端末」でその 1 台を失効する（この token は替えなくてよい）。
#   token が漏れた時: client_secret_version を上げる。登録した端末は、QR を通して ^G で新しい token を受け取る。
# - token の期限は 1 年。切れる前に Cloudflare で Refresh すると、id も secret も変わらずに延びる（端末の作業は要らない）。
resource "cloudflare_zero_trust_access_service_token" "kohako_cli_device" {
  account_id = var.account_id
  name       = "kohako CLI registered devices (BOXP-1557)"
  duration   = "8760h"
}

resource "cloudflare_zero_trust_access_policy" "kohako_cli_device" {
  account_id = var.account_id
  name       = "kohako CLI: registered devices' service token only"
  decision   = "non_identity"
  include = [{
    service_token = {
      token_id = cloudflare_zero_trust_access_service_token.kohako_cli_device.id
    }
  }]
}

resource "cloudflare_zero_trust_access_application" "kohako_cli_device" {
  zone_id = var.zone_id
  name    = "Access application for kohako CLI registered devices"
  domain  = "${local.kohako_home_hostname}/kohako/cli-device"
  destinations = [
    { type = "public", uri = "${local.kohako_home_hostname}/kohako/cli-device" },
  ]
  type                       = "self_hosted"
  session_duration           = "24h"
  service_auth_401_redirect  = true
  enable_binding_cookie      = false
  http_only_cookie_attribute = true
  same_site_cookie_attribute = "lax"
  app_launcher_visible       = false
  policies                   = [{ id = cloudflare_zero_trust_access_policy.kohako_cli_device.id }]
}

resource "aws_ssm_parameter" "kohako_cli_device_access" {
  name        = "kohako-cli-device-access"
  description = "BOXP-1557: Cloudflare Access service token for the kohako CLI's registered devices (JSON: client_id, client_secret, aud)"
  type        = "SecureString"
  value = sensitive(jsonencode({
    client_id     = cloudflare_zero_trust_access_service_token.kohako_cli_device.client_id
    client_secret = cloudflare_zero_trust_access_service_token.kohako_cli_device.client_secret
    aud           = cloudflare_zero_trust_access_application.kohako_cli_device.aud
  }))
}
