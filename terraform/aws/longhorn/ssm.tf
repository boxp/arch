# SSM Parameters for Longhorn backup credentials
# BOXP-1014: 交換後の新キーは ID と secret を1つのパラメータに入れる。
# 別々のパラメータを別々に読むと、読取りと更新が重なったときに新旧の混ざった組が
# Secret に入り S3 が署名を拒否する。1つのパラメータなら ExternalSecret は1回の読取りで
# 同じ組を得る(lolice の ExternalSecret は dataFrom extract でこれを読む)。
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
