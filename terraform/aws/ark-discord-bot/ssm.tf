# Discord Bot Token をSSMパラメータに保存
resource "aws_ssm_parameter" "discord_bot_token" {
  name        = "/lolice/ark-discord-bot/DISCORD_BOT_TOKEN"
  description = "Discord Bot Token for ARK Discord Bot"
  type        = "SecureString"
  value       = "dummy-value-to-be-updated-manually"
  lifecycle {
    ignore_changes = [value]
  }
}

# Discord Channel ID をSSMパラメータに保存
resource "aws_ssm_parameter" "discord_channel_id" {
  name        = "/lolice/ark-discord-bot/DISCORD_CHANNEL_ID"
  description = "Discord Channel ID for ARK Discord Bot"
  type        = "SecureString"
  value       = "dummy-value-to-be-updated-manually"
  lifecycle {
    ignore_changes = [value]
  }
}

# BOXP-1014 (INC-10 C2): ARK サーバーの管理者パスワード(=RCON パスワード)を
# Terraform の乱数に切り替え、サーバー側と Bot 側の 2 つの参照先へ同じ値を入れる。
# 片側だけ変わると Bot の RCON が通らないため、必ず同じ random_password を使う。
# 値を変えるときは keepers の rotation を書き換える。
resource "random_password" "ark_admin_password" {
  length  = 32
  special = false

  keepers = {
    rotation = "BOXP-1014-inc10"
  }
}

# RCON Password をSSMパラメータに保存 (Bot が読む)
resource "aws_ssm_parameter" "rcon_password" {
  name        = "/lolice/ark-discord-bot/RCON_PASSWORD"
  description = "RCON Password for ARK Server"
  type        = "SecureString"
  value       = random_password.ark_admin_password.result
}

# ARK サーバーの管理者パスワード (サーバーが読む、lolice ark-survival-ascended/external-secret.yaml)。
# これまで Terraform 管理外だったものを取り込む。
import {
  to = aws_ssm_parameter.ark_admin_password
  id = "/ark/onitiku-server/admin_password"
}

resource "aws_ssm_parameter" "ark_admin_password" {
  name  = "/ark/onitiku-server/admin_password"
  type  = "SecureString"
  value = random_password.ark_admin_password.result
}