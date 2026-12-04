module "aws" {
  source = "github.com/suzuki-shunsuke/terraform-aws-tfaction?ref=v0.2.5"

  name                             = "AWS"
  repo                             = "boxp/arch"
  main_branch                      = "main"
  s3_bucket_tfmigrate_history_name = "tfaction-history"
  s3_bucket_terraform_state_name   = "tfaction-state"

  # BOXP-991 TD-07 (plan A, stage P3; spec section 13.2, C1): the old PR plan roles
  # (terraform_plan, tfmigrate_plan) trust only main. PR plans use the v2 roles
  # (plan_role_v2.tf) since stage P2, so a re-run of an old definition (R28) or a PR
  # based on a pre-switch branch (R27) can assume neither. main keeps the old
  # terraform plan role for tailscale-wif-plan.yaml (workflow_dispatch on main).
  assume_role_policy_pr_conditions = jsondecode(file("${path.module}/policies/plan_role_old_trust_conditions.json"))
}

# Attach Policies

resource "aws_iam_role_policy_attachment" "terraform_apply_admin" {
  role       = module.aws.aws_iam_role_terraform_apply_name
  policy_arn = "arn:aws:iam::aws:policy/AdministratorAccess"
}

resource "aws_iam_role_policy_attachment" "terraform_plan_readonly" {
  role       = module.aws.aws_iam_role_terraform_plan_name
  policy_arn = "arn:aws:iam::aws:policy/ReadOnlyAccess"
}

resource "aws_iam_role_policy_attachment" "tfmigrate_plan_readonly" {
  role       = module.aws.aws_iam_role_tfmigrate_plan_name
  policy_arn = "arn:aws:iam::aws:policy/ReadOnlyAccess"
}

resource "aws_iam_role_policy_attachment" "tfmigrate_apply_readonly" {
  role       = module.aws.aws_iam_role_tfmigrate_apply_name
  policy_arn = "arn:aws:iam::aws:policy/ReadOnlyAccess"
}