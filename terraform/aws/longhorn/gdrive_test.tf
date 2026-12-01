# BOXP-869: Longhorn -> rclone -> Google Drive isolation test (test only;
# remove together with lolice argoproj/longhorn-gdrive-test after the test).
#
# The Owner-only consent page (longhorn-gdrive-test.b0xp.io) writes the
# drive.file rclone token to one SSM SecureString. This user may only put /
# read / delete that single parameter (read checks whether a token is already
# stored; delete is for the cleanup, which never revokes at Google because the
# rclone client is shared, spec 2-10). The parameter itself is created by the page,
# not by Terraform, so the token never enters the Terraform state.
# Existing Longhorn S3 backup resources in this directory are not changed.

locals {
  gdrive_test_token_parameter = "/lolice/longhorn-gdrive-test/rclone-drive-token"
}

data "aws_caller_identity" "current" {}

resource "aws_iam_user" "longhorn_gdrive_test_token_writer" {
  name = "longhorn-gdrive-test-token-writer"
  path = "/system/"

  tags = {
    Description = "BOXP-869 test: writes the drive.file rclone token to one SSM parameter"
    Project     = "lolice"
  }
}

resource "aws_iam_user_policy" "longhorn_gdrive_test_token_writer" {
  name = "longhorn-gdrive-test-token-writer"
  user = aws_iam_user.longhorn_gdrive_test_token_writer.name

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect = "Allow"
        Action = [
          "ssm:PutParameter",
          "ssm:GetParameter",
          "ssm:DeleteParameter"
        ]
        Resource = "arn:aws:ssm:ap-northeast-1:${data.aws_caller_identity.current.account_id}:parameter${local.gdrive_test_token_parameter}"
      }
    ]
  })
}

resource "aws_iam_access_key" "longhorn_gdrive_test_token_writer" {
  user = aws_iam_user.longhorn_gdrive_test_token_writer.name
}

resource "aws_ssm_parameter" "longhorn_gdrive_test_writer_access_key" {
  name        = "/lolice/longhorn-gdrive-test/writer-access-key-id"
  description = "BOXP-869 test: access key ID of longhorn-gdrive-test-token-writer"
  type        = "SecureString"
  value       = aws_iam_access_key.longhorn_gdrive_test_token_writer.id

  tags = {
    Project = "lolice"
  }
}

resource "aws_ssm_parameter" "longhorn_gdrive_test_writer_secret_key" {
  name        = "/lolice/longhorn-gdrive-test/writer-secret-access-key"
  description = "BOXP-869 test: secret access key of longhorn-gdrive-test-token-writer"
  type        = "SecureString"
  value       = aws_iam_access_key.longhorn_gdrive_test_token_writer.secret

  tags = {
    Project = "lolice"
  }
}
