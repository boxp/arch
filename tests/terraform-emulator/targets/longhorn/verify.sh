#!/usr/bin/env bash
set -euo pipefail
# shellcheck disable=SC1091 # Paths are resolved from HARNESS_DIR at runtime.
source "${HARNESS_DIR}/lib.sh"
failed=0
check() {
  local name=$1 actual=$2 expected=$3
  if [[ "$actual" == "$expected" ]]; then echo "PASS: $name"; else
    echo "FAIL: $name (actual: $actual, expected: $expected)"
    failed=1
  fi
}
check versioning "$(aws s3api get-bucket-versioning --bucket boxp-longhorn-backup --query Status --output text)" Enabled
check public-access "$(aws s3api get-public-access-block --bucket boxp-longhorn-backup --query 'PublicAccessBlockConfiguration.[BlockPublicAcls,BlockPublicPolicy,IgnorePublicAcls,RestrictPublicBuckets]' --output text)" $'True\tTrue\tTrue\tTrue'
check encryption "$(aws s3api get-bucket-encryption --bucket boxp-longhorn-backup --query 'ServerSideEncryptionConfiguration.Rules[0].ApplyServerSideEncryptionByDefault.SSEAlgorithm' --output text)" AES256
check user-path "$(aws iam get-user --user-name longhorn-backup-user --query User.Path --output text)" /system/
check user-tag "$(aws iam list-user-tags --user-name longhorn-backup-user --query "Tags[?Key=='Project'].Value | [0]" --output text)" lolice
check policy-names "$(aws iam list-user-policies --user-name longhorn-backup-user --query 'PolicyNames[]' --output text)" longhorn-backup-policy
check policy-version "$(aws iam get-user-policy --user-name longhorn-backup-user --policy-name longhorn-backup-policy --query PolicyDocument.Version --output text)" 2012-10-17
check policy-count "$(aws iam get-user-policy --user-name longhorn-backup-user --policy-name longhorn-backup-policy --query 'length(PolicyDocument.Statement)' --output text)" 2
for spec in 'arn:aws:s3:::boxp-longhorn-backup|s3:GetBucketLocation s3:ListBucket' 'arn:aws:s3:::boxp-longhorn-backup/*|s3:DeleteObject s3:GetObject s3:PutObject'; do
  resource=${spec%%|*}
  expected=${spec#*|}
  check "policy $resource" "$(aws iam get-user-policy --user-name longhorn-backup-user --policy-name longhorn-backup-policy --query "PolicyDocument.Statement[?Resource=='$resource' && Effect=='Allow'].Action[]" --output text | tr '\t' '\n' | sort | xargs)" "$expected"
done
# BOXP-1014 段階3: 旧キーと旧パラメータ2件を削除し、交換後の新キー1本だけを残す。
# 新キーは ID と secret を1つの JSON パラメータに入れ、ExternalSecret が1回の読取りで同じ組を得る。
keys=$(aws iam list-access-keys --user-name longhorn-backup-user --query "AccessKeyMetadata[].AccessKeyId" --output text | tr "\t" "\n" | LC_ALL=C sort)
check access-key-count "$(aws iam list-access-keys --user-name longhorn-backup-user --query 'length(AccessKeyMetadata)' --output text)" 1
check parameter-names "$(aws ssm describe-parameters --query 'Parameters[].Name' --output text | tr '\t' '\n' | grep '^/longhorn/backup/' | LC_ALL=C sort | xargs)" '/longhorn/backup/aws-credentials /longhorn/backup/aws-endpoints'
for spec in 'aws-endpoints|String' 'aws-credentials|SecureString'; do
  name=${spec%%|*}
  type=${spec#*|}
  check "parameter $name type" "$(aws ssm get-parameter --name "/longhorn/backup/$name" --query Parameter.Type --output text)" "$type"
done
creds=$(aws ssm get-parameter --name /longhorn/backup/aws-credentials --with-decryption --query Parameter.Value --output text)
check credentials-keys "$(jq -r 'keys | join(",")' <<<"$creds" 2>/dev/null)" AWS_ACCESS_KEY_ID,AWS_SECRET_ACCESS_KEY
new_key=$(jq -r '.AWS_ACCESS_KEY_ID // empty' <<<"$creds" 2>/dev/null)
new_secret=$(jq -r '.AWS_SECRET_ACCESS_KEY // empty' <<<"$creds" 2>/dev/null)
if [[ -n "$new_key" && "$new_key" == "$keys" ]]; then echo 'PASS: credentials use the only user key'; else
  echo 'FAIL: credentials key is not the only user key'
  failed=1
fi
if [[ -n "$new_secret" && "$new_secret" != None ]]; then echo 'PASS: credentials secret present'; else
  echo 'FAIL: credentials secret missing'
  failed=1
fi
check endpoint "$(aws ssm get-parameter --name /longhorn/backup/aws-endpoints --query Parameter.Value --output text)" s3.amazonaws.com
exit "$failed"
