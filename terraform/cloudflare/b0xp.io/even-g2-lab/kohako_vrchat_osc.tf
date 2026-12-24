# BOXP-1403: VRChat on the Owner's Windows PC -> contact signal (OSC over UDP) -> kohako-home BFF.
#
# VRChat's official launch option --osc=9000:10.104.181.161:9001 sends OSC straight
# to this address, so no relay app runs on the PC. Path (same shape as
# kohako_evenai.tf): the Owner's WARP -> split tunnel Include /32
# (../k8s/split_tunnel.tf) -> Gateway network policies below -> this dedicated
# tunnel's CIDR route -> the pinned ClusterIP of boxp/lolice
# argoproj/kohako-studio/service-vrchat-osc.yaml. Nothing is published to the
# Internet or the LAN and no DNS record or hostname is added.
#
# Why a dedicated tunnel: cloudflared carries private-network UDP only over the
# QUIC transport. The existing connectors are pinned to --protocol http2, and
# switching one of them would change the path of kohako-home / G2.
#
# OSC over UDP has no authentication of its own. What limits the sender is:
# 1. Gateway network policies: only the Owner's WARP identity, only UDP 9001.
#    This identifies the Owner's enrolled devices, not one particular PC.
#    Members and service-token devices (codex-workspace) are blocked.
# 2. lolice NetworkPolicy: only this tunnel's connector Pod reaches the port.
# 3. The BFF opens the port only while the Owner has started it in
#    kohako-home, reads one allowed boolean and never treats it as an instruction.
locals {
  # Pinned in boxp/lolice argoproj/kohako-studio/service-vrchat-osc.yaml (spec.clusterIP).
  kohako_vrchat_osc_cluster_ip = "10.104.181.161"
  kohako_vrchat_osc_port       = 9001
}

# Read-only. Gateway applies network policies to UDP only while its UDP proxy is
# enabled, so without it the Owner-only rules below would not cover this path.
data "cloudflare_zero_trust_device_settings" "current" {
  account_id = var.account_id
}

resource "random_password" "kohako_vrchat_osc_tunnel_secret" {
  length = 64
}

resource "cloudflare_zero_trust_tunnel_cloudflared" "kohako_vrchat_osc" {
  account_id    = var.account_id
  name          = "kohako vrchat osc tunnel"
  config_src    = "cloudflare"
  tunnel_secret = sensitive(base64sha256(random_password.kohako_vrchat_osc_tunnel_secret.result))
}

# No published hostname: this tunnel only serves the private /32 route below.
resource "cloudflare_zero_trust_tunnel_cloudflared_config" "kohako_vrchat_osc" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.kohako_vrchat_osc.id

  config = {
    ingress = [
      {
        service = "http_status:404"
      }
    ]
  }
}

data "cloudflare_zero_trust_tunnel_cloudflared_token" "kohako_vrchat_osc" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.kohako_vrchat_osc.id
}

resource "aws_ssm_parameter" "kohako_vrchat_osc_tunnel_token" {
  name        = "kohako-vrchat-osc-tunnel-token"
  description = "for kohako vrchat osc tunnel token (BOXP-1403)"
  type        = "SecureString"
  value       = sensitive(data.cloudflare_zero_trust_tunnel_cloudflared_token.kohako_vrchat_osc.token)
}

resource "cloudflare_zero_trust_gateway_policy" "kohako_vrchat_osc_allow_owner" {
  account_id  = var.account_id
  name        = "kohako-vrchat-osc: allow Owner"
  description = "BOXP-1403: only the Owner's WARP identity may send VRChat OSC (UDP 9001) to kohako-home"
  action      = "allow"
  enabled     = true
  filters     = ["l4"]
  precedence  = 1539
  identity    = local.kohako_evenai_owner_identity
  traffic     = format("net.dst.ip == %s and net.dst.port == %d and net.protocol == \"udp\"", local.kohako_vrchat_osc_cluster_ip, local.kohako_vrchat_osc_port)

  lifecycle {
    precondition {
      condition     = coalesce(data.cloudflare_zero_trust_device_settings.current.gateway_udp_proxy_enabled, false)
      error_message = "The Gateway UDP proxy is not enabled (or could not be read): the Owner-only policies would not apply to UDP, so the VRChat OSC path must not exist."
    }
  }
}

resource "cloudflare_zero_trust_gateway_policy" "kohako_vrchat_osc_block_others" {
  account_id  = var.account_id
  name        = "kohako-vrchat-osc: block everyone else"
  description = "BOXP-1403: deny every other device/identity (and other ports and protocols) to the VRChat OSC address"
  action      = "block"
  enabled     = true
  filters     = ["l4"]
  precedence  = 1540
  traffic     = format("net.dst.ip == %s", local.kohako_vrchat_osc_cluster_ip)

  depends_on = [cloudflare_zero_trust_gateway_policy.kohako_vrchat_osc_allow_owner]
}

resource "cloudflare_zero_trust_tunnel_cloudflared_route" "kohako_vrchat_osc" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.kohako_vrchat_osc.id
  network    = "${local.kohako_vrchat_osc_cluster_ip}/32"
  comment    = "BOXP-1403: lolice kohako-vrchat-osc ClusterIP (VRChat contact OSC) for the Owner's WARP"

  # Create the route only after the Owner-only allow/deny policies exist.
  depends_on = [cloudflare_zero_trust_gateway_policy.kohako_vrchat_osc_block_others]
}
