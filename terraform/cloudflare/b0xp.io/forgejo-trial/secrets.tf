# BOXP-880: 試用環境のために新しく生成する値。既存の資格情報は持ち込まない。
# lolice argoproj/forgejo-trial の ExternalSecret が読み、Forgejo の設定と初期管理者に使う。
# 管理者パスワードは Owner が `aws ssm get-parameter --with-decryption --name forgejo-trial-admin-password`
# で読む（ログイン案内は BOXP-880 の Notes）。

resource "random_password" "admin_password" {
  length  = 32
  special = false
}

resource "random_password" "secret_key" {
  length  = 64
  special = false
}

resource "random_password" "internal_token" {
  length  = 105
  special = false
}

resource "aws_ssm_parameter" "forgejo_trial_admin_password" {
  name        = "forgejo-trial-admin-password"
  description = "BOXP-880 forgejo-trial initial admin password"
  type        = "SecureString"
  value       = random_password.admin_password.result
}

resource "aws_ssm_parameter" "forgejo_trial_secret_key" {
  name        = "forgejo-trial-secret-key"
  description = "BOXP-880 forgejo-trial [security] SECRET_KEY"
  type        = "SecureString"
  value       = random_password.secret_key.result
}

resource "aws_ssm_parameter" "forgejo_trial_internal_token" {
  name        = "forgejo-trial-internal-token"
  description = "BOXP-880 forgejo-trial [security] INTERNAL_TOKEN"
  type        = "SecureString"
  value       = random_password.internal_token.result
}
