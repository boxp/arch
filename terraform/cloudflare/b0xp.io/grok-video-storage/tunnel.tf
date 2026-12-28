# BOXP-1368: Grok Build の動画アップロード専用の外部入口（boxp/lolice argoproj/grok-video-storage）。
# 仕様: Obsidian Projects/grok-video-storage/spec.md
#
# Access は付けない。xAI 側のアップローダは Access を通れないため、受け口が S3 の短命署名
# （最長 15 分・動画 1 件への PUT 専用・1 回限り）を自分で検証する。取得・一覧・削除は受け口に存在しない。
# 署名は URL のクエリに入り、TLS を終端する Cloudflare には見える（最長 31 日残り得る）。
# Owner がこの入口に限って許容した（BOXP-1368 Conditions CD-05）。
locals {
  grok_video_hostname = "grok-video.b0xp.io"
}

resource "random_password" "tunnel_secret" {
  length = 64
}

resource "cloudflare_zero_trust_tunnel_cloudflared" "grok_video" {
  account_id    = var.account_id
  name          = "cloudflare grok-video-storage tunnel"
  config_src    = "cloudflare"
  tunnel_secret = sensitive(base64sha256(random_password.tunnel_secret.result))
}

resource "cloudflare_zero_trust_tunnel_cloudflared_config" "grok_video" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.grok_video.id

  config = {
    ingress = [
      {
        # 動画 1 件のパスだけを通す。内部用の 8081（一覧・取得）はどの経路にも載せない。
        hostname = local.grok_video_hostname
        path     = "^/grok-video/grok-videos/[0-9a-f-]{36}\\.mp4$"
        service  = "http://receiver.grok-video-storage.svc.cluster.local:8080"
      },
      {
        service = "http_status:404"
      }
    ]
  }
}

data "cloudflare_zero_trust_tunnel_cloudflared_token" "grok_video" {
  account_id = var.account_id
  tunnel_id  = cloudflare_zero_trust_tunnel_cloudflared.grok_video.id
}

resource "aws_ssm_parameter" "tunnel_token" {
  name        = "grok-video-storage-tunnel-token"
  description = "grok-video-storage cloudflared tunnel token (BOXP-1368)"
  type        = "SecureString"
  value       = sensitive(data.cloudflare_zero_trust_tunnel_cloudflared_token.grok_video.token)
}
