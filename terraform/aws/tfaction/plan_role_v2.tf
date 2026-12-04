# BOXP-991 TD-02 (plan A, stage P1): plan roles that only the current CI can assume.
# Spec: Obsidian Projects/arch-required-ci-migration/spec.md section 13 (A1-A8, T1-T13).
#
# The old plan roles of the module trust every run of this repository
# (sub repo:boxp/arch:*). A re-run of a run made before the private plan store (R28)
# or a PR based on a pre-switch branch (R27) runs the old definition, which uploads
# plan json/binary to the public Artifacts, and can still assume them. These roles
# trust only the PR plan job of the reusable workflow wc-plan-private.yaml, a name that
# only definitions after stage P2 have, so no old definition can assume them.
#
# Stage P1 (this file) only adds the roles; CI still uses the old roles. Stage P2 renames
# wc-plan.yaml to wc-plan-private.yaml and points tfaction-root.yaml at these roles.
# Stage P3 (section 13.2) narrows the old roles' trust to main (iam.tf) and removes their
# plan file writes. Roll back each stage by reverting it.

locals {
  plan_role_v2_repo     = "boxp/arch"
  plan_role_v2_workflow = ".github/workflows/wc-plan-private.yaml"
  plan_role_v2_trust = templatefile("${path.module}/policies/plan_role_v2_trust.json.tftpl", {
    oidc_provider_arn = "arn:aws:iam::${data.aws_caller_identity.current.account_id}:oidc-provider/token.actions.githubusercontent.com"
    repo              = local.plan_role_v2_repo
    workflow          = local.plan_role_v2_workflow
  })
  # Policies are created by the module (terraform-aws-tfaction v0.2.5) under fixed names.
  plan_role_v2_account = data.aws_caller_identity.current.account_id
}

data "aws_caller_identity" "current" {}

resource "aws_iam_role" "terraform_plan_v2" {
  name                  = "GitHubActions_Terraform_AWS_terraform_plan_v2"
  assume_role_policy    = local.plan_role_v2_trust
  force_detach_policies = false
  max_session_duration  = 3600
}

resource "aws_iam_role" "tfmigrate_plan_v2" {
  name                  = "GitHubActions_Terraform_AWS_tfmigrate_plan_v2"
  assume_role_policy    = local.plan_role_v2_trust
  force_detach_policies = false
  max_session_duration  = 3600
}

# The same permissions as the old roles (spec A5).
resource "aws_iam_role_policy_attachment" "terraform_plan_v2_readonly" {
  role       = aws_iam_role.terraform_plan_v2.name
  policy_arn = "arn:aws:iam::aws:policy/ReadOnlyAccess"
}

resource "aws_iam_role_policy_attachment" "terraform_plan_v2_read_terraform_state" {
  role       = aws_iam_role.terraform_plan_v2.name
  policy_arn = "arn:aws:iam::${local.plan_role_v2_account}:policy/GitHubActions_Terraform_AWS_read_terraform_state"

  # The module (v0.2.5) has no output for its policy ARNs: wait for it to create them.
  depends_on = [module.aws]
}

resource "aws_iam_role_policy_attachment" "terraform_plan_v2_lock_terraform_state" {
  role       = aws_iam_role.terraform_plan_v2.name
  policy_arn = "arn:aws:iam::${local.plan_role_v2_account}:policy/GitHubActions_Terraform_AWS_lock_terraform_state"

  # The module (v0.2.5) has no output for its policy ARNs: wait for it to create them.
  depends_on = [module.aws]
}

resource "aws_iam_role_policy_attachment" "tfmigrate_plan_v2_readonly" {
  role       = aws_iam_role.tfmigrate_plan_v2.name
  policy_arn = "arn:aws:iam::aws:policy/ReadOnlyAccess"
}

resource "aws_iam_role_policy_attachment" "tfmigrate_plan_v2_read_terraform_state" {
  role       = aws_iam_role.tfmigrate_plan_v2.name
  policy_arn = "arn:aws:iam::${local.plan_role_v2_account}:policy/GitHubActions_Terraform_AWS_read_terraform_state"

  # The module (v0.2.5) has no output for its policy ARNs: wait for it to create them.
  depends_on = [module.aws]
}

resource "aws_iam_role_policy_attachment" "tfmigrate_plan_v2_read_tfmigrate_history" {
  role       = aws_iam_role.tfmigrate_plan_v2.name
  policy_arn = "arn:aws:iam::${local.plan_role_v2_account}:policy/GitHubActions_Terraform_AWS_read_tfmigrate_history"

  # The module (v0.2.5) has no output for its policy ARNs: wait for it to create them.
  depends_on = [module.aws]
}

# Write plan files to the private bucket, like the old plan role (spec section 10).
resource "aws_iam_role_policy" "terraform_plan_v2_put_plan_file" {
  name = "put-plan-file"
  role = aws_iam_role.terraform_plan_v2.name
  policy = templatefile("${path.module}/policies/plan_file_put_policy.json.tftpl", {
    bucket     = aws_s3_bucket.plan_file.id
    key_prefix = local.plan_file_key_prefix
  })

  # R26: no plan file is written before the read Deny and versioning are in place.
  depends_on = [
    aws_s3_bucket_policy.plan_file,
    aws_s3_bucket_versioning.plan_file,
  ]
}
