# BOXP-1016（一時・比較後にこのファイルごと削除する）
#
# codex-workspace-home の連続 2 世代のブロック一覧（backup_*.cfg）だけを読むための
# 期限付きロール。.github/workflows/boxp-1016-longhorn-backup-cfg-compare.yml からのみ使う。
# - 許可は s3:GetObject だけ、対象は下の 2 オブジェクトだけ（一覧・ワイルドカード・書込・削除なし）
# - 長期のアクセスキーは作らない（GitHub Actions の OIDC で、main ブランチの上記 workflow ファイルからのみ引き受け。
#   main の他の workflow は引き受けられない）
# - 期限を過ぎると、ロールが残っていても引き受けも読み取りもできない
locals {
  boxp_1016_expires_at = "2026-12-06T00:00:00Z"
  boxp_1016_cfg_keys = [
    "backupstore/volumes/1f/27/pvc-f81b80fe-11e7-4539-b36a-dbe28416f524/backups/backup_backup-062e513fb4b347a9.cfg",
    "backupstore/volumes/1f/27/pvc-f81b80fe-11e7-4539-b36a-dbe28416f524/backups/backup_backup-89b2c694a0aa4075.cfg",
  ]
}

data "aws_caller_identity" "boxp_1016" {}

data "aws_iam_policy_document" "boxp_1016_backup_cfg_read_assume_role_policy" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRoleWithWebIdentity"]
    principals {
      type        = "Federated"
      identifiers = ["arn:aws:iam::${data.aws_caller_identity.boxp_1016.account_id}:oidc-provider/token.actions.githubusercontent.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:aud"
      values   = ["sts.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:sub"
      values   = ["repo:boxp/arch:ref:refs/heads/main"]
    }
    # main の他の workflow（定期実行など）は同じ aud・sub を持つので、比較用の workflow ファイルに限る
    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:job_workflow_ref"
      values   = ["boxp/arch/.github/workflows/boxp-1016-longhorn-backup-cfg-compare.yml@refs/heads/main"]
    }
    condition {
      test     = "DateLessThan"
      variable = "aws:CurrentTime"
      values   = [local.boxp_1016_expires_at]
    }
  }
}

resource "aws_iam_role" "boxp_1016_backup_cfg_read" {
  name                 = "GitHubActions_LonghornBackupCfgRead_BOXP1016"
  description          = "BOXP-1016 temporary: read two Longhorn backup cfg objects only. Delete after the comparison."
  assume_role_policy   = data.aws_iam_policy_document.boxp_1016_backup_cfg_read_assume_role_policy.json
  max_session_duration = 3600

  tags = {
    Project   = "lolice"
    Ticket    = "BOXP-1016"
    Temporary = "true"
    ExpiresAt = local.boxp_1016_expires_at
  }
}

resource "aws_iam_role_policy" "boxp_1016_backup_cfg_read" {
  name = "boxp-1016-backup-cfg-read"
  role = aws_iam_role.boxp_1016_backup_cfg_read.id

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect   = "Allow"
        Action   = ["s3:GetObject"]
        Resource = [for key in local.boxp_1016_cfg_keys : "${aws_s3_bucket.longhorn_backup.arn}/${key}"]
        Condition = {
          DateLessThan = {
            "aws:CurrentTime" = local.boxp_1016_expires_at
          }
        }
      }
    ]
  })
}
