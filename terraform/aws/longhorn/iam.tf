# IAM User for Longhorn S3 backup access
resource "aws_iam_user" "longhorn_backup" {
  name = "longhorn-backup-user"
  path = "/system/"

  tags = {
    Description = "User for Longhorn S3 backup access"
    Project     = "lolice"
  }
}

resource "aws_iam_user_policy" "longhorn_backup" {
  name = "longhorn-backup-policy"
  user = aws_iam_user.longhorn_backup.name

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect = "Allow"
        Action = [
          "s3:ListBucket",
          "s3:GetBucketLocation"
        ]
        Resource = aws_s3_bucket.longhorn_backup.arn
      },
      {
        Effect = "Allow"
        Action = [
          "s3:GetObject",
          "s3:PutObject",
          "s3:DeleteObject"
        ]
        Resource = "${aws_s3_bucket.longhorn_backup.arn}/*"
      }
    ]
  })
}

resource "aws_iam_access_key" "longhorn_backup" {
  user = aws_iam_user.longhorn_backup.name
}

# BOXP-1014 (INC-10 R2): 露出の可能性がある旧キーの交換。
# 段階1: 新キーを並べて作り、ID と secret を1つの SSM パラメータ(/longhorn/backup/aws-credentials)に入れる(旧キーと旧パラメータは残す)。
# 段階2(lolice): ExternalSecret を新パラメータの dataFrom extract に切り替える(1回の読取りで同じ組)。
# 段階3: Longhorn の Secret が新キーに切り替わったのを確かめてから、旧キーと旧パラメータ2件を別PRで削除する。
resource "aws_iam_access_key" "longhorn_backup_rotated" {
  user = aws_iam_user.longhorn_backup.name
}
