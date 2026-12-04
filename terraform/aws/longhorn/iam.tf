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

# BOXP-1014 (INC-10 R2): 露出の可能性があった旧キーは交換済み。
# 段階1で新キーを並べて作り、段階2(lolice)で ExternalSecret を新パラメータに切り替え、
# 段階3で旧キーと旧パラメータ2件を削除した。名前を変えると再作成になるため rotated のまま残す。
resource "aws_iam_access_key" "longhorn_backup_rotated" {
  user = aws_iam_user.longhorn_backup.name
}
