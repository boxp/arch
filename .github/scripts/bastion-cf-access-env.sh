#!/usr/bin/env bash
# BOXP-1014 (CD-14 段階2): bastion の Cloudflare Access service token を1つの JSON パラメータ
# (bastion-cf-access-credentials: {"client_id": ..., "client_secret": ...}) から1回の読み取りで得て、
# 同じ token の client_id と client_secret の組を GITHUB_ENV (CF_ACCESS_CLIENT_ID/SECRET) へ渡す。
# ID と secret を別々のパラメータから読むと、交換の途中で新旧が混ざった組を得ることがあるため。
# 取れない・壊れている・空・文字列でない・改行を含むときは何も書かずに失敗する。値は add-mask 以外で出さない。
# テスト: .github/scripts/bastion-cf-access-env.test.sh
set -euo pipefail

param="${BASTION_CF_ACCESS_PARAMETER:-bastion-cf-access-credentials}"
attempts="${BASTION_CF_ACCESS_ATTEMPTS:-3}"
retry_sleep="${BASTION_CF_ACCESS_RETRY_SLEEP:-5}"
: "${GITHUB_ENV:?GITHUB_ENV is required}"

raw=""
for i in $(seq 1 "$attempts"); do
  if raw=$(aws ssm get-parameter --name "$param" --with-decryption --query "Parameter.Value" --output text) && [ -n "$raw" ]; then
    break
  fi
  raw=""
  echo "Retry $i: Failed to get $param"
  if [ "$i" -lt "$attempts" ]; then
    sleep "$retry_sleep"
  fi
done
if [ -z "$raw" ]; then
  echo "::error::Failed to retrieve $param after $attempts attempts"
  exit 1
fi

# 文字列で、空でなく、改行・CR を含まない値だけを取り出す(jq のエラー出力は値を含みうるので捨てる)。
extract() {
  jq -er --arg k "$1" '.[$k] | select(type == "string" and length > 0 and (test("[\r\n]") | not))' <<<"$raw" 2>/dev/null
}
if ! cf_id=$(extract client_id) || ! cf_secret=$(extract client_secret); then
  echo "::error::$param is not a JSON object with non-empty single-line client_id and client_secret"
  exit 1
fi

echo "::add-mask::$cf_id"
echo "::add-mask::$cf_secret"
{
  echo "CF_ACCESS_CLIENT_ID=$cf_id"
  echo "CF_ACCESS_CLIENT_SECRET=$cf_secret"
} >>"$GITHUB_ENV"
