# BOXP-978 TD-02: private store of the Terraform plan files (tfaction plan_file_s3).
# Spec: Obsidian Projects/arch-required-ci-migration/spec.md section 10 (R16-R21).
# Since TD-03 (root plan_file_s3) this target's own plan is also stored in this bucket; manual recovery is spec R30.
# tfaction stores plan.out here instead of the public GitHub Artifacts and uploads
# only a non-secret metadata file (bucket, key, SHA-256, summary) to the Artifacts.
# The plan role can be assumed from any PR branch and has ReadOnlyAccess, so the
# bucket policy explicitly denies reading objects to everyone but the apply role
# (main branch only), and writing objects to everyone but the plan role.

locals {
  plan_file_bucket     = "boxp-arch-tfaction-plan-file"
  plan_file_key_prefix = "tfaction_plan/"
}

resource "aws_s3_bucket" "plan_file" {
  bucket = local.plan_file_bucket
}

resource "aws_s3_bucket_public_access_block" "plan_file" {
  bucket = aws_s3_bucket.plan_file.id

  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "plan_file" {
  bucket = aws_s3_bucket.plan_file.id

  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "plan_file" {
  bucket = aws_s3_bucket.plan_file.id

  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

# The plan role is shared by every PR branch, so IAM cannot bind a run to its own
# keys: a run can overwrite another run's plan file. apply reads only the key named
# by the metadata artifact of the run it selected (head SHA check) and verifies its
# SHA-256, so an overwritten file stops the apply (fail-closed) and a key created
# for another run is never read. Versioning keeps the overwritten version (R23).
# tfaction v2.3.5 sends no If-None-Match, so the bucket policy cannot forbid the
# overwrite without failing every plan upload; the remaining availability risk and
# its recovery (re-plan with a new attempt key) are in spec R25.
resource "aws_s3_bucket_versioning" "plan_file" {
  bucket = aws_s3_bucket.plan_file.id

  versioning_configuration {
    status = "Enabled"
  }
}

# Apply normally runs right after the merge. A PR older than this re-runs its plan.
resource "aws_s3_bucket_lifecycle_configuration" "plan_file" {
  bucket = aws_s3_bucket.plan_file.id

  depends_on = [aws_s3_bucket_versioning.plan_file]

  rule {
    id     = "expire-plan-files"
    status = "Enabled"

    filter {
      prefix = local.plan_file_key_prefix
    }

    expiration {
      days = 30
    }

    noncurrent_version_expiration {
      noncurrent_days = 30
    }

    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }
}

resource "aws_s3_bucket_policy" "plan_file" {
  bucket = aws_s3_bucket.plan_file.id
  policy = templatefile("${path.module}/policies/plan_file_bucket_policy.json.tftpl", {
    bucket         = aws_s3_bucket.plan_file.id
    # BOXP-1114: the GitHub settings apply role reads only terraform/github/** plan
    # files (its own identity policy, github_apply_role.tf).
    apply_role_arns = [
      module.aws.aws_iam_role_terraform_apply_arn,
      aws_iam_role.github_terraform_apply.arn,
    ]
    # BOXP-991 TD-07 (spec section 13.2, C2, stage P3): only the v2 plan role, which
    # only the current CI can assume, writes plan files.
    plan_role_arns = [
      aws_iam_role.terraform_plan_v2.arn,
    ]
  })

  depends_on = [aws_s3_bucket_public_access_block.plan_file]
}

# BOXP-991 TD-07 (spec section 13.2, C2, stage P3): the old plan role's put-plan-file
# policy is removed; the v2 plan role has the same policy (plan_role_v2.tf). The residual
# overwrite risk of BOXP-978 CD-06 / spec R25 applies to that role as before.
