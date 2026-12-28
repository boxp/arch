# BOXP-1368: 受け口と Grok Build だけが使う専用の値。AWS や R2 の鍵ではなく、この受け口でしか通用しない。
# 交換するときは keepers.rotation の値を変えて apply する。
# SSM → ExternalSecret の順に受け口と codex-workspace の両方へ届く。

# 署名付き PUT の URL を作る鍵。
resource "random_password" "signing_secret" {
  length  = 48
  special = false
  keepers = {
    rotation = "BOXP-1368"
  }
}

# クラスタ内からの一覧・取得に使うトークン。
resource "random_password" "read_token" {
  length  = 48
  special = false
  keepers = {
    rotation = "BOXP-1368"
  }
}

resource "aws_ssm_parameter" "signing_secret" {
  name        = "grok-video-storage-signing-secret"
  description = "grok-video-storage presigned PUT signing secret (BOXP-1368)"
  type        = "SecureString"
  value       = sensitive(random_password.signing_secret.result)
}

resource "aws_ssm_parameter" "read_token" {
  name        = "grok-video-storage-read-token"
  description = "grok-video-storage in-cluster read token (BOXP-1368)"
  type        = "SecureString"
  value       = sensitive(random_password.read_token.result)
}
