data "aws_iam_policy_document" "github_actions_ansible_assume_role_policy" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRoleWithWebIdentity"]
    principals {
      type        = "Federated"
      identifiers = ["arn:aws:iam::${var.aws_account_id}:oidc-provider/token.actions.githubusercontent.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:aud"
      values   = ["sts.amazonaws.com"]
    }

    # Allow from main branch only
    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:sub"
      values   = ["repo:boxp/arch:ref:refs/heads/main"]
    }
  }
}

resource "aws_iam_role" "github_actions_ansible" {
  name               = "GitHubActions_Ansible_Apply"
  assume_role_policy = data.aws_iam_policy_document.github_actions_ansible_assume_role_policy.json
}

resource "aws_iam_policy" "ssm_read" {
  name        = "GitHubActions_Ansible_SSMRead"
  path        = "/"
  description = "Policy for GitHub Actions Ansible to read SSM parameters for Cloudflare bastion access"

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect = "Allow"
        Action = [
          "ssm:GetParameter",
          "ssm:GetParameters"
        ]
        Resource = [
          "arn:aws:ssm:ap-northeast-1:${var.aws_account_id}:parameter/bastion-tunnel-token",
          "arn:aws:ssm:ap-northeast-1:${var.aws_account_id}:parameter/bastion-cf-access-client-id",
          "arn:aws:ssm:ap-northeast-1:${var.aws_account_id}:parameter/bastion-cf-access-client-secret",
          # BOXP-1014: 交換後の token(JSON: client_id, client_secret)
          "arn:aws:ssm:ap-northeast-1:${var.aws_account_id}:parameter/bastion-cf-access-credentials"
        ]
      }
    ]
  })
}

resource "aws_iam_role_policy_attachment" "github_actions_ansible_ssm_read" {
  role       = aws_iam_role.github_actions_ansible.name
  policy_arn = aws_iam_policy.ssm_read.arn
}

# Plan role for PR (read-only operations with --check --diff)
data "aws_iam_policy_document" "github_actions_ansible_plan_assume_role_policy" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRoleWithWebIdentity"]
    principals {
      type        = "Federated"
      identifiers = ["arn:aws:iam::${var.aws_account_id}:oidc-provider/token.actions.githubusercontent.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:aud"
      values   = ["sts.amazonaws.com"]
    }

    # Allow from pull requests
    condition {
      test     = "StringLike"
      variable = "token.actions.githubusercontent.com:sub"
      values   = ["repo:boxp/arch:pull_request"]
    }
  }
}

resource "aws_iam_role" "github_actions_ansible_plan" {
  name               = "GitHubActions_Ansible_Plan"
  assume_role_policy = data.aws_iam_policy_document.github_actions_ansible_plan_assume_role_policy.json
}

resource "aws_iam_role_policy_attachment" "github_actions_ansible_plan_ssm_read" {
  role       = aws_iam_role.github_actions_ansible_plan.name
  policy_arn = aws_iam_policy.ssm_read.arn
}

# S3 read policy for downloading Orange Pi images (used by write-sdcard-image workflow)
resource "aws_iam_policy" "orangepi_images_s3_read" {
  name        = "GitHubActions_Ansible_OrangePiImagesS3Read"
  path        = "/"
  description = "Allow GitHub Actions Ansible role to read Orange Pi images from S3"

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect = "Allow"
        Action = [
          "s3:GetObject"
        ]
        Resource = "arn:aws:s3:::arch-orange-pi-images/images/orange-pi-zero3/*"
      },
      {
        Effect = "Allow"
        Action = [
          "s3:ListBucket"
        ]
        Resource = "arn:aws:s3:::arch-orange-pi-images"
        Condition = {
          StringLike = {
            "s3:prefix" = ["images/orange-pi-zero3/*"]
          }
        }
      }
    ]
  })
}

resource "aws_iam_role_policy_attachment" "github_actions_ansible_orangepi_s3_read" {
  role       = aws_iam_role.github_actions_ansible.name
  policy_arn = aws_iam_policy.orangepi_images_s3_read.arn
}
