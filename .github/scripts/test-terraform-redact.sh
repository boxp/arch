#!/usr/bin/env bash
# Tests the terraform output filter of the public PR plan and apply jobs (BOXP-1014).
# Requirement (spec in the header of .github/scripts/terraform-redact/terraform):
#   R1 plan/apply/destroy/refresh/show print no value inside a tunnel resource/data block
#      (every attribute, also conns_active_at and future ones) and no value of origin_ip,
#      opened_at, conns_active_at or conns_inactive_at elsewhere,
#      on stdout or stderr, whatever the value's format (fractional seconds,
#      IPv6, old -> new, quoted key), and no AWS access key ID (AKIA/ASIA) on any line nor
#      any value inside an aws_iam_access_key block (R1c), and no Access service token client
#      ID nor any value inside an Access service token block (R1d), and no value inside
#      the saas_app of an Access application nor a client ID in an SSO URL (R1e); every other line
#      is unchanged.
#   R2 the exit code of terraform is kept (plan -detailed-exitcode returns 2).
#   R3 every other subcommand, and any -json output, is passed through byte for byte
#      with stdin (state pull/push, show -json, version, init ...).
#   R4 global options before the subcommand (-chdir=DIR) do not change R1-R3.
#   R5 when no real terraform is found besides the filter itself, it fails (127) and
#      prints nothing from terraform.
#   R6 the plan, apply and drift jobs put the filter first in PATH before tfaction runs
#      terraform, for every target, and fail when it does not resolve.
# The fixtures use documentation addresses (RFC 5737 / RFC 3849), not real values.
# Usage: .github/scripts/test-terraform-redact.sh [path/to/.github/workflows]
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
workflows="${1:-${script_dir}/../workflows}"
filter_dir="${script_dir}/terraform-redact"
failures=0

expect() {
  local label="$1" want="$2" got="$3"
  if [[ "$want" == "$got" ]]; then
    echo "ok: ${label}"
  else
    echo "FAIL: ${label}"
    echo "  want: $(printf '%q' "$want")"
    echo "  got:  $(printf '%q' "$got")"
    failures=$((failures + 1))
  fi
}

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# A fake real terraform: prints $FAKE_TF_STDOUT / $FAKE_TF_STDERR (files), copies stdin to
# $FAKE_TF_STDIN_COPY when set, records its arguments and exits with $FAKE_TF_EXIT.
mkdir -p "$tmp/real"
cat >"$tmp/real/terraform" <<'FAKE'
#!/usr/bin/env bash
printf '%s\n' "$*" >"$FAKE_TF_ARGS"
if [[ -n "${FAKE_TF_STDIN_COPY-}" ]]; then cat >"$FAKE_TF_STDIN_COPY"; fi
cat "$FAKE_TF_STDOUT"
cat "$FAKE_TF_STDERR" >&2
exit "${FAKE_TF_EXIT:-0}"
FAKE
chmod +x "$tmp/real/terraform"
export FAKE_TF_ARGS="$tmp/args" FAKE_TF_STDOUT="$tmp/out" FAKE_TF_STDERR="$tmp/err"
: >"$tmp/err"

run_filter() { # run_filter EXIT ARGS... ; sets rc, out_got, err_got
  set +e
  FAKE_TF_EXIT="$1" PATH="${filter_dir}:${tmp}/real:/usr/bin:/bin" terraform "${@:2}" >"$tmp/out_got" 2>"$tmp/err_got"
  rc=$?
  set -e
  out_got="$(cat "$tmp/out_got")"
  err_got="$(cat "$tmp/err_got")"
}

plan_text='  # cloudflare_zero_trust_tunnel_cloudflared.lean_reading will be updated in-place
  ~ resource "cloudflare_zero_trust_tunnel_cloudflared" "lean_reading" {
      ~ account_tag       = "acct" -> (known after apply)
      ~ connections      = [
          - {
              - client_id            = "c1"
              - colo_name            = "nrt01"
              - is_pending_reconnect = false
              - opened_at            = "2026-12-03T01:02:03.123456Z"
              - origin_ip            = "192.0.2.10"
            },
          - {
              - "opened_at" = "2026-12-03T01:02:04Z"
              - "origin_ip" = "2001:db8::1"
            },
        ] -> (known after apply)
      ~ conns_active_at   = "2026-12-03T01:02:07Z" -> (known after apply)
      + conns_inactive_at = (known after apply)
      ~ created_at        = "2026-12-01T00:00:00Z" -> (known after apply)
      + future_field_at   = (known after apply)
      ~ ips              = [
          - "192.0.2.11",
        ]
      ~ opened_at        = "2026-12-03T01:02:05Z" -> "2026-12-03T01:02:06Z"
      ~ origin_ip        = "198.51.100.7" -> "203.0.113.5"
      + origin_ip        = (known after apply)
        name             = "lean-reading"
        # (3 unchanged attributes hidden)
    }

  # random_password.tunnel_secret must be replaced
-/+ resource "random_password" "tunnel_secret" {
      ~ id          = "none" -> (known after apply)
        length      = 64
    }

Plan: 0 to add, 1 to change, 0 to destroy.'
plan_want='  # cloudflare_zero_trust_tunnel_cloudflared.lean_reading will be updated in-place
  ~ resource "cloudflare_zero_trust_tunnel_cloudflared" "lean_reading" {
      ~ account_tag       = (redacted by BOXP-1014)
      ~ connections      = (redacted by BOXP-1014)
          - {
              - client_id            = (redacted by BOXP-1014)
              - colo_name            = (redacted by BOXP-1014)
              - is_pending_reconnect = (redacted by BOXP-1014)
              - opened_at            = (redacted by BOXP-1014)
              - origin_ip            = (redacted by BOXP-1014)
            },
          - {
              - "opened_at" = (redacted by BOXP-1014)
              - "origin_ip" = (redacted by BOXP-1014)
            },
        ] -> (known after apply)
      ~ conns_active_at   = (redacted by BOXP-1014)
      + conns_inactive_at = (redacted by BOXP-1014)
      ~ created_at        = (redacted by BOXP-1014)
      + future_field_at   = (redacted by BOXP-1014)
      ~ ips              = (redacted by BOXP-1014)
          - (redacted by BOXP-1014)
        ]
      ~ opened_at        = (redacted by BOXP-1014)
      ~ origin_ip        = (redacted by BOXP-1014)
      + origin_ip        = (redacted by BOXP-1014)
        name             = (redacted by BOXP-1014)
        # (3 unchanged attributes hidden)
    }

  # random_password.tunnel_secret must be replaced
-/+ resource "random_password" "tunnel_secret" {
      ~ id          = "none" -> (known after apply)
        length      = 64
    }

Plan: 0 to add, 1 to change, 0 to destroy.'
printf '%s\n' "$plan_text" >"$tmp/out"

# F1 (R1, R2): an in-place update plan; every value form is redacted, exit code 2 is kept.
run_filter 2 plan -no-color -detailed-exitcode -out /tmp/x -input=false
expect "F1 plan output is redacted" "$plan_want" "$out_got"
expect "F1 plan exit code 2 is kept" "2" "$rc"
expect "F1 arguments reach terraform unchanged" "plan -no-color -detailed-exitcode -out /tmp/x -input=false" "$(cat "$tmp/args")"

# F2 (R1): stderr is redacted as well (tfaction captures both streams).
printf '%s\n' "$plan_text" >"$tmp/err"
run_filter 1 plan -destroy
expect "F2 destroy plan stdout is redacted" "$plan_want" "$out_got"
expect "F2 stderr is redacted" "$plan_want" "$err_got"
expect "F2 exit code 1 is kept" "1" "$rc"
: >"$tmp/err"

# F3 (R1, R4): apply, refresh, show (text) and a -chdir global option are filtered.
for args in "apply -auto-approve plan.bin" "refresh" "show" "-chdir=sub plan" "-chdir sub apply"; do
  # shellcheck disable=SC2086 # split the argument list on purpose
  run_filter 0 $args
  expect "F3 '${args}' output is redacted" "$plan_want" "$out_got"
done

# F4 (R3): -json output and other subcommands are byte-identical; stdin reaches terraform.
json='{"resources":[{"connections":[{"origin_ip":"192.0.2.10","opened_at":"2026-12-03T01:02:03Z"}]}]}
origin_ip = "192.0.2.10"'
printf '%s\n' "$json" >"$tmp/out"
for args in "show -json plan.bin" "plan -json" "state pull" "version" "init -input=false" "providers"; do
  # shellcheck disable=SC2086
  run_filter 3 $args
  expect "F4 '${args}' passes through" "$json" "$out_got"
  expect "F4 '${args}' exit code is kept" "3" "$rc"
done
printf 'state-bytes\n' >"$tmp/stdin"
set +e
FAKE_TF_STDIN_COPY="$tmp/stdin_copy" PATH="${filter_dir}:${tmp}/real:/usr/bin:/bin" terraform state push - <"$tmp/stdin" >/dev/null 2>&1
set -e
expect "F4 stdin reaches terraform state push" "state-bytes" "$(cat "$tmp/stdin_copy")"

# F5 (R5): without a real terraform the filter fails and does not call itself.
set +e
f5_out="$(PATH="${filter_dir}:${filter_dir}:/usr/bin:/bin" terraform plan 2>&1)"
f5_rc=$?
set -e
expect "F5 no real terraform exits 127" "127" "$f5_rc"
expect "F5 no real terraform prints the reason" "1" "$(grep -c 'no terraform found' <<<"$f5_out" || true)"

# F6 (R6): each job that runs terraform through tfaction puts the filter first in PATH
# before the tfaction step, without a target condition.
check_job() { # check_job FILE ACTION
  local file="$1" action="$2" use_line action_line
  use_line="$(grep -n 'use-terraform-redact.sh' "$file" | head -n 1 | cut -d: -f1)"
  action_line="$(grep -n "action: ${action}\$" "$file" | head -n 1 | cut -d: -f1)"
  if [[ -n "$use_line" && -n "$action_line" && "$use_line" -lt "$action_line" ]]; then
    echo before
  else
    echo "missing-or-after (use=${use_line:-none} ${action}=${action_line:-none})"
  fi
}
expect "F6 plan job filters before tfaction plan" "before" "$(check_job "$workflows/wc-plan-private.yaml" plan)"
expect "F6 apply job filters before tfaction apply" "before" "$(check_job "$workflows/apply.yaml" apply)"
expect "F6 drift job filters before tfaction plan" "before" "$(check_job "$workflows/schedule-detect-drifts.yaml" plan)"
expect "F6 the old API pre-fetch mask is gone" "0" "$(grep -c 'mask-tunnel-connections' "$workflows/wc-plan-private.yaml" || true)"

# F7 (R6): the setup script puts the filter first in PATH and refuses a PATH where it does
# not resolve to the filter or the filter finds no real terraform.
gh_path="$tmp/github_path"
: >"$gh_path"
set +e
PATH="${tmp}/real:/usr/bin:/bin" GITHUB_PATH="$gh_path" "${script_dir}/use-terraform-redact.sh" >/dev/null 2>&1
f7_rc=$?
set -e
expect "F7 setup succeeds with a real terraform" "0" "$f7_rc"
expect "F7 setup adds the filter directory to GITHUB_PATH" "$filter_dir" "$(cat "$gh_path")"
: >"$gh_path"
set +e
PATH="/usr/bin:/bin" GITHUB_PATH="$gh_path" "${script_dir}/use-terraform-redact.sh" >/dev/null 2>&1
f7b_rc=$?
set -e
expect "F7 setup fails without a real terraform" "1" "$f7b_rc"
expect "F7 setup adds nothing when it fails" "" "$(cat "$gh_path")"

# F8 (R1): other block headers of the tunnel type (state show, replace, destroy, data read)
# are redacted to their closing brace; the next non-tunnel block is unchanged.
block_text='# cloudflare_zero_trust_tunnel_cloudflared.a:
resource "cloudflare_zero_trust_tunnel_cloudflared" "a" {
    conns_active_at = "2026-12-03T01:02:07Z"
    status          = "healthy"
}
-/+ resource "cloudflare_zero_trust_tunnel_cloudflared" "b" {
      - conns_active_at = "2026-12-03T01:02:08Z" -> null
    }
  - resource "cloudflare_tunnel" "c" {
      - opened_at = <<-EOT
            2026-12-03T01:02:09Z
        EOT
    }
 <= data "cloudflare_zero_trust_tunnel_cloudflared" "d" {
      + conns_active_at = "2026-12-03T01:02:10Z"
    }
  ~ resource "cloudflare_zero_trust_tunnel_cloudflared_config" "e" {
        tunnel_id = "t1"
    }'
block_want='# cloudflare_zero_trust_tunnel_cloudflared.a:
resource "cloudflare_zero_trust_tunnel_cloudflared" "a" {
    conns_active_at = (redacted by BOXP-1014)
    status          = (redacted by BOXP-1014)
}
-/+ resource "cloudflare_zero_trust_tunnel_cloudflared" "b" {
      - conns_active_at = (redacted by BOXP-1014)
    }
  - resource "cloudflare_tunnel" "c" {
      - opened_at = (redacted by BOXP-1014)
            (redacted by BOXP-1014)
        (redacted by BOXP-1014)
    }
 <= data "cloudflare_zero_trust_tunnel_cloudflared" "d" {
      + conns_active_at = (redacted by BOXP-1014)
    }
  ~ resource "cloudflare_zero_trust_tunnel_cloudflared_config" "e" {
        tunnel_id = "t1"
    }'
printf '%s\n' "$block_text" >"$tmp/out"
run_filter 0 show
expect "F8 every tunnel block form is redacted, other blocks are kept" "$block_want" "$out_got"

# F9 (R1): connection keys outside a tunnel block (an output, a module) are still redacted.
printf '%s\n' '  + conns_active_at = "2026-12-03T01:02:11Z"' '  ~ conns_inactive_at = "x" -> "y"' '  + other = "kept"' >"$tmp/out"
run_filter 0 apply
expect "F9 connection keys are redacted outside a block" '  + conns_active_at = (redacted by BOXP-1014)
  ~ conns_inactive_at = (redacted by BOXP-1014)
  + other = "kept"' "$out_got"

# F10 (R1c): an AWS access key ID (AKIA/ASIA + 16 characters) is redacted on any line
# (refresh, creation, destroy, outputs), and an aws_iam_access_key block is redacted to its
# closing brace whatever the attribute; other text is unchanged. The IDs are the examples
# of the AWS documentation.
key_text='aws_iam_access_key.longhorn_backup: Refreshing state... [id=AKIAIOSFODNN7EXAMPLE]
aws_iam_access_key.longhorn_backup_rotated: Creation complete after 1s [id=AKIAI44QH8DHBEXAMPLE]
aws_iam_access_key.old: Destroying... [id=ASIAIOSFODNN7EXAMPLE]
  + key_id = "xAKIAIOSFODNN7EXAMPLEx"
  # aws_iam_access_key.longhorn_backup will be destroyed
  - resource "aws_iam_access_key" "longhorn_backup" {
      - create_date = "2020-01-01T00:00:00Z" -> null
      - id          = "AKIAIOSFODNN7EXAMPLE" -> null
      - status      = "Active" -> null
      - user        = "longhorn-backup-user" -> null
    }
  + resource "aws_ssm_parameter" "p" {
      + name  = "/longhorn/backup/aws-credentials"
      + value = (sensitive value)
    }
AKIA-not-a-key AKIASHORT'
key_want='aws_iam_access_key.longhorn_backup: Refreshing state... [id=(redacted by BOXP-1014)]
aws_iam_access_key.longhorn_backup_rotated: Creation complete after 1s [id=(redacted by BOXP-1014)]
aws_iam_access_key.old: Destroying... [id=(redacted by BOXP-1014)]
  + key_id = "x(redacted by BOXP-1014)x"
  # aws_iam_access_key.longhorn_backup will be destroyed
  - resource "aws_iam_access_key" "longhorn_backup" {
      - create_date = (redacted by BOXP-1014)
      - id          = (redacted by BOXP-1014)
      - status      = (redacted by BOXP-1014)
      - user        = (redacted by BOXP-1014)
    }
  + resource "aws_ssm_parameter" "p" {
      + name  = "/longhorn/backup/aws-credentials"
      + value = (sensitive value)
    }
AKIA-not-a-key AKIASHORT'
printf '%s\n' "$key_text" >"$tmp/out"
printf '%s\n' "$key_text" >"$tmp/err"
run_filter 0 apply
expect "F10 access key IDs and aws_iam_access_key blocks are redacted (stdout)" "$key_want" "$out_got"
expect "F10 access key IDs and aws_iam_access_key blocks are redacted (stderr)" "$key_want" "$err_got"
: >"$tmp/err"

# F11 (R1d): a Cloudflare Access service token client ID (32 hex characters + ".access") is
# redacted on any line, and a cloudflare_zero_trust_access_service_token (or the old
# cloudflare_access_service_token) block is redacted to its closing brace whatever the
# attribute; other text is unchanged. The IDs are made up for the test.
st_text='cloudflare_zero_trust_access_service_token.github_actions: Refreshing state... [id=00000000-0000-4000-8000-000000000001]
  + note = "x0123456789abcdef0123456789abcdef.accessx"
  # cloudflare_zero_trust_access_service_token.codex_workspace_warp will be destroyed
  - resource "cloudflare_zero_trust_access_service_token" "codex_workspace_warp" {
      - account_id    = "0123456789abcdef0123456789abcdef" -> null
      - client_id     = "fedcba9876543210fedcba9876543210.access" -> null
      - client_secret = (sensitive value) -> null
      - duration      = "8760h" -> null
      - expires_at    = "2027-12-04T00:00:00Z" -> null
      - name          = "Codex workspace WARP enrollment" -> null
    }
  + resource "cloudflare_access_service_token" "old" {
      + client_id = (known after apply)
      + name      = "old"
    }
  + resource "aws_ssm_parameter" "p" {
      + name  = "bastion-cf-access-client-id"
      + value = (sensitive value)
    }
0123456789abcdef0123456789abcdef.accessible 0123.access'
st_want='cloudflare_zero_trust_access_service_token.github_actions: Refreshing state... [id=00000000-0000-4000-8000-000000000001]
  + note = "x(redacted by BOXP-1014)x"
  # cloudflare_zero_trust_access_service_token.codex_workspace_warp will be destroyed
  - resource "cloudflare_zero_trust_access_service_token" "codex_workspace_warp" {
      - account_id    = (redacted by BOXP-1014)
      - client_id     = (redacted by BOXP-1014)
      - client_secret = (redacted by BOXP-1014)
      - duration      = (redacted by BOXP-1014)
      - expires_at    = (redacted by BOXP-1014)
      - name          = (redacted by BOXP-1014)
    }
  + resource "cloudflare_access_service_token" "old" {
      + client_id = (redacted by BOXP-1014)
      + name      = (redacted by BOXP-1014)
    }
  + resource "aws_ssm_parameter" "p" {
      + name  = "bastion-cf-access-client-id"
      + value = (sensitive value)
    }
(redacted by BOXP-1014)ible 0123.access'
printf '%s\n' "$st_text" >"$tmp/out"
printf '%s\n' "$st_text" >"$tmp/err"
run_filter 0 plan
expect "F11 Access service token client IDs and blocks are redacted (stdout)" "$st_want" "$out_got"
expect "F11 Access service token client IDs and blocks are redacted (stderr)" "$st_want" "$err_got"
: >"$tmp/err"


# F12 (R1e): the saas_app attribute of an Access application (client ID, issuer, endpoints and
# any future SaaS attribute) is redacted to its closing brace, a one-line saas_app gets the
# marker, and the client ID inside an OIDC issuer or SAML endpoint URL is redacted on any
# line; the other attributes of the application and other blocks are unchanged. The IDs are
# made up for the test.
app_text='cloudflare_zero_trust_access_application.langfuse_oidc: Refreshing state... [id=00000000-0000-4000-8000-000000000002]
  # cloudflare_zero_trust_access_application.langfuse_oidc will be destroyed
  - resource "cloudflare_zero_trust_access_application" "langfuse_oidc" {
      - name     = "Access for SaaS application for Langfuse login" -> null
      - saas_app = {
          - auth_type     = "oidc" -> null
          - client_id     = "made-up-client-id-0001" -> null
          - client_secret = (sensitive value) -> null
          - custom_claims = [
              - {
                  - name = "x" -> null
                },
            ] -> null
          - public_key    = "made-up-public-key" -> null
          - redirect_uris = [
              - "https://langfuse.example/api/auth/callback/custom",
            ] -> null
          - new_attr      = "made-up-future" -> null
        } -> null
      - type     = "saas" -> null
    }
  + resource "cloudflare_zero_trust_access_application" "langfuse_oidc_rotated" {
      + name     = "Access for SaaS application for Langfuse login"
      + saas_app = (known after apply)
    }
  + resource "cloudflare_access_application" "old" {
      + saas_app {
          + client_id = "made-up-client-id-0002"
        }
      + type = "saas"
    }
  + resource "aws_ssm_parameter" "p" {
      + name  = "langfuse-oidc-credentials"
      + value = (sensitive value)
    }
  + resource "cloudflare_record" "saas_app" {
      + name = "saas_app"
    }
issuer https://team.example/cdn-cgi/access/sso/oidc/made-up-client-id-0003 and https://team.example/cdn-cgi/access/sso/saml/made-up-0004/x'
app_want='cloudflare_zero_trust_access_application.langfuse_oidc: Refreshing state... [id=00000000-0000-4000-8000-000000000002]
  # cloudflare_zero_trust_access_application.langfuse_oidc will be destroyed
  - resource "cloudflare_zero_trust_access_application" "langfuse_oidc" {
      - name     = "Access for SaaS application for Langfuse login" -> null
      - saas_app = {
          - auth_type     = (redacted by BOXP-1014)
          - client_id     = (redacted by BOXP-1014)
          - client_secret = (redacted by BOXP-1014)
          - custom_claims = (redacted by BOXP-1014)
              - {
                  - name = (redacted by BOXP-1014)
                },
            (redacted by BOXP-1014)
          - public_key    = (redacted by BOXP-1014)
          - redirect_uris = (redacted by BOXP-1014)
              - (redacted by BOXP-1014)
            (redacted by BOXP-1014)
          - new_attr      = (redacted by BOXP-1014)
        }
      - type     = "saas" -> null
    }
  + resource "cloudflare_zero_trust_access_application" "langfuse_oidc_rotated" {
      + name     = "Access for SaaS application for Langfuse login"
      + saas_app = (redacted by BOXP-1014)
    }
  + resource "cloudflare_access_application" "old" {
      + saas_app {
          + client_id = (redacted by BOXP-1014)
        }
      + type = "saas"
    }
  + resource "aws_ssm_parameter" "p" {
      + name  = "langfuse-oidc-credentials"
      + value = (sensitive value)
    }
  + resource "cloudflare_record" "saas_app" {
      + name = "saas_app"
    }
issuer https://team.example/cdn-cgi/access/sso/oidc/(redacted by BOXP-1014) and https://team.example/cdn-cgi/access/sso/saml/(redacted by BOXP-1014)/x'
printf '%s\n' "$app_text" >"$tmp/out"
printf '%s\n' "$app_text" >"$tmp/err"
run_filter 0 plan
expect "F12 Access application saas_app and SSO URLs are redacted (stdout)" "$app_want" "$out_got"
expect "F12 Access application saas_app and SSO URLs are redacted (stderr)" "$app_want" "$err_got"
: >"$tmp/err"

if ((failures > 0)); then
  echo "${failures} failure(s)"
  exit 1
fi
echo "all passed"
