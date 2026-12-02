# BOXP-891: Longhorn -> rclone -> Google Drive capacity test with a dedicated
# OAuth client (test only; remove together with lolice
# argoproj/longhorn-gdrive-test after the test). Restores the BOXP-869 path
# removed in #15959, plus one parameter for the dedicated client.
#
# The Owner-only consent page (longhorn-gdrive-test.b0xp.io) writes two SSM
# SecureStrings server-side:
# - rclone-drive-client: the dedicated Desktop OAuth client (ID and secret) of
#   the Personal mode project personal-mode-app, entered by the Owner on the page.
# - rclone-drive-token: the drive.file rclone token obtained with that client.
# This user may only put / read / delete those two parameters. The parameters
# are created by the page, not by Terraform, so neither the client secret nor
# the token enters Git or the Terraform state.
# Existing Longhorn S3 backup resources in this directory are not changed.

locals {
  gdrive_test_parameters = [
    "/lolice/longhorn-gdrive-test/rclone-drive-token",
    "/lolice/longhorn-gdrive-test/rclone-drive-client",
  ]
}

data "aws_caller_identity" "current" {}

resource "aws_iam_user" "longhorn_gdrive_test_token_writer" {
  name = "longhorn-gdrive-test-token-writer"
  path = "/system/"

  tags = {
    Description = "BOXP-891 test: writes the dedicated drive.file client and token to two SSM parameters"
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
        Resource = [
          for p in local.gdrive_test_parameters :
          "arn:aws:ssm:ap-northeast-1:${data.aws_caller_identity.current.account_id}:parameter${p}"
        ]
      }
    ]
  })
}

resource "aws_iam_access_key" "longhorn_gdrive_test_token_writer" {
  user = aws_iam_user.longhorn_gdrive_test_token_writer.name
}

resource "aws_ssm_parameter" "longhorn_gdrive_test_writer_access_key" {
  name        = "/lolice/longhorn-gdrive-test/writer-access-key-id"
  description = "BOXP-891 test: access key ID of longhorn-gdrive-test-token-writer"
  type        = "SecureString"
  value       = aws_iam_access_key.longhorn_gdrive_test_token_writer.id

  tags = {
    Project = "lolice"
  }
}

resource "aws_ssm_parameter" "longhorn_gdrive_test_writer_secret_key" {
  name        = "/lolice/longhorn-gdrive-test/writer-secret-access-key"
  description = "BOXP-891 test: secret access key of longhorn-gdrive-test-token-writer"
  type        = "SecureString"
  value       = aws_iam_access_key.longhorn_gdrive_test_token_writer.secret

  tags = {
    Project = "lolice"
  }
}
