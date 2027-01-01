# BOXP-1562: 1 年で切れる Access service token 2 本の期限（日時だけ。client id・secret は出さない）。
#
# どちらも自動では作り直さない（作り直すと端末・アプリの入れ直しが要る）。切れる前に Cloudflare で Refresh すると、
# id も secret も変わらずに延びる。期限の 30 日前に、Obsidian の Infrastructure/Recurring Events/Events/
# cloudflare-access-kohako-*-token-refresh.md が 1 回だけ起票する。その予定日は、この output の値に合わせる
# （Refresh・作り直しの後は、予定日も次の期限に直す）。
output "kohako_phone_relay_token_expires_at" {
  description = "Expiry of the Access service token for the Kohako phone relay (timestamp only)"
  value       = cloudflare_zero_trust_access_service_token.kohako_phone_relay.expires_at
}

output "kohako_cli_device_token_expires_at" {
  description = "Expiry of the Access service token for the kohako CLI's registered devices (timestamp only)"
  value       = cloudflare_zero_trust_access_service_token.kohako_cli_device.expires_at
}
