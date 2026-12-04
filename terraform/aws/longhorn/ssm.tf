# SSM Parameters for Longhorn backup credentials
# BOXP-1014 段階1: 旧キーのパラメータ2件は旧キーのまま変えない(段階3で旧キーと一緒に削除する)。
resource "aws_ssm_parameter" "longhorn_backup_access_key" {
  name        = "/longhorn/backup/aws-access-key-id"
  description = "AWS Access Key ID for Longhorn backup"
  type        = "SecureString"
  value       = aws_iam_access_key.longhorn_backup.id

  tags = {
    Description = "Longhorn backup user access key ID"
    Project     = "lolice"
  }
}

resource "aws_ssm_parameter" "longhorn_backup_secret_key" {
  name        = "/longhorn/backup/aws-secret-access-key"
  description = "AWS Secret Access Key for Longhorn backup"
  type        = "SecureString"
  value       = aws_iam_access_key.longhorn_backup.secret

  tags = {
    Description = "Longhorn backup user secret access key"
    Project     = "lolice"
  }
}

# BOXP-1014 段階1: 交換後の新キーは ID と secret を1つのパラメータに入れる。
# 別々のパラメータを別々に読むと、読取りと更新が重なったときに新旧の混ざった組が
# Secret に入り S3 が署名を拒否する。1つのパラメータなら ExternalSecret は1回の読取りで
# 同じ組を得る(段階2で lolice の ExternalSecret を dataFrom extract でこれに切り替える)。
resource "aws_ssm_parameter" "longhorn_backup_credentials" {
  name        = "/longhorn/backup/aws-credentials"
  description = "AWS access key pair for Longhorn backup (JSON: AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY)"
  type        = "SecureString"
  value = jsonencode({
    AWS_ACCESS_KEY_ID     = aws_iam_access_key.longhorn_backup_rotated.id
    AWS_SECRET_ACCESS_KEY = aws_iam_access_key.longhorn_backup_rotated.secret
  })

  tags = {
    Description = "Longhorn backup user access key pair"
    Project     = "lolice"
  }
}

resource "aws_ssm_parameter" "longhorn_backup_endpoints" {
  name        = "/longhorn/backup/aws-endpoints"
  description = "AWS endpoints for Longhorn backup"
  type        = "String"
  value       = "s3.amazonaws.com"

  tags = {
    Description = "Longhorn backup AWS endpoints"
    Project     = "lolice"
  }
}
