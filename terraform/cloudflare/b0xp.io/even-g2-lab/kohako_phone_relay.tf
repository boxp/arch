# BOXP-1304: コハコ用 Android 中継アプリ（boxp/arch apps/kohako-phone-relay）の端末の資格。
#
# 端末は家の BFF の「端末の口」/kohako/api/v1/phone-relay/device/... だけを使う。
# - 端末用の Access service token を 1 本作り、端末の口のパスだけに限った別の
#   Access application（non_identity policy でこの token だけを通す）を置く。
#   パス付きの application は同じ hostname の広い application（kohako_studio、
#   本人の GitHub ログイン）より優先されるので、端末の口は本人のログインでは
#   通らず、token は家の画面・ほかの API には届かない（AUD が違う）。
# - tunnel.tf の端末用 ingress（家の ingress より前）は、このパスの要求に
#   この application の AUD の JWT だけを受け付ける。
# - BFF は JWT の common_name が client id と一致することと、要求ごとの端末の鍵の
#   署名をさらに確かめる（relay-spec「HTTP の口」）。token だけでは依頼を作る・
#   承認する・停止を解く操作はできない（端末の口にそれが無い）。
# - client id・client secret・AUD は SSM（SecureString、kohako-phone-relay-access、
#   JSON）に置く。lolice の ExternalSecret は client_id と aud だけを BFF の env へ
#   渡す（secret は渡さない）。本人は SSM から client id・secret を読み、中継アプリの
#   設定に入れる（apps/kohako-phone-relay/README.md）。
# - 紛失時: 家の画面で「登録を取り消す」に加え、この token を失効させる
#   （client_secret_version を上げるか、resource を消す）。
locals {
  kohako_phone_relay_device_path = "kohako/api/v1/phone-relay/device"
}

resource "cloudflare_zero_trust_access_service_token" "kohako_phone_relay" {
  account_id = var.account_id
  name       = "kohako-phone-relay device (BOXP-1304)"
  duration   = "8760h"
}

resource "cloudflare_zero_trust_access_policy" "kohako_phone_relay_device" {
  account_id = var.account_id
  name       = "kohako-phone-relay: device service token only"
  decision   = "non_identity"
  include = [{
    service_token = {
      token_id = cloudflare_zero_trust_access_service_token.kohako_phone_relay.id
    }
  }]
}

resource "cloudflare_zero_trust_access_application" "kohako_phone_relay_device" {
  zone_id = var.zone_id
  name    = "Access application for kohako phone relay device API"
  domain  = "${local.kohako_studio_hostname}/${local.kohako_phone_relay_device_path}"
  destinations = [
    { type = "public", uri = "${local.kohako_studio_hostname}/${local.kohako_phone_relay_device_path}" },
    { type = "public", uri = "${local.kohako_home_hostname}/${local.kohako_phone_relay_device_path}" },
  ]
  type                       = "self_hosted"
  session_duration           = "24h"
  service_auth_401_redirect  = true
  enable_binding_cookie      = false
  http_only_cookie_attribute = true
  same_site_cookie_attribute = "lax"
  app_launcher_visible       = false
  policies                   = [{ id = cloudflare_zero_trust_access_policy.kohako_phone_relay_device.id }]
}

resource "aws_ssm_parameter" "kohako_phone_relay_access" {
  name        = "kohako-phone-relay-access"
  description = "BOXP-1304: Cloudflare Access service token for the Kohako phone relay app (JSON: client_id, client_secret, aud)"
  type        = "SecureString"
  value = sensitive(jsonencode({
    client_id     = cloudflare_zero_trust_access_service_token.kohako_phone_relay.client_id
    client_secret = cloudflare_zero_trust_access_service_token.kohako_phone_relay.client_secret
    aud           = cloudflare_zero_trust_access_application.kohako_phone_relay_device.aud
  }))
}
