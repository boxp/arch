#!/usr/bin/env bash
# BOXP-1014: bastion-cf-access-env.sh (bastion の Access service token を1つの JSON パラメータから
# 1回で読み、同じ token の client_id/client_secret の組を GITHUB_ENV へ渡す) の振る舞いテスト。
# 期待値は CD-14 段階2 の決まり(1回の読み取りで組を得る・取れない/壊れているときは何も書かず失敗・
# 値を標準出力に出さない・旧パラメータ2件を読まない)から作っている。aws は偽物に差し替える。
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TARGET="$SCRIPT_DIR/bastion-cf-access-env.sh"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
ROOT="$(mktemp -d)"
trap 'rm -rf "$ROOT"' EXIT

PASS=0
FAIL=0
check() { # check NAME EXPECTED ACTUAL
  if [ "$2" = "$3" ]; then
    echo "ok   $1"
    PASS=$((PASS + 1))
  else
    echo "FAIL $1 (expected '$2', got '$3')"
    FAIL=$((FAIL + 1))
  fi
}

mkdir -p "$ROOT/bin"
# 偽 aws: 呼ばれた引数を $SCEN/calls に1行ずつ記録する。
#   $SCEN/fail-count に N があれば最初の N 回は失敗(exit 254)。
#   成功時は $SCEN/value の中身をそのまま返す。
cat >"$ROOT/bin/aws" <<'EOF2'
#!/usr/bin/env bash
echo "$*" >>"$SCEN/calls"
n=$(($(cat "$SCEN/n" 2>/dev/null || echo 0) + 1))
echo "$n" >"$SCEN/n"
if [ "$n" -le "$(cat "$SCEN/fail-count" 2>/dev/null || echo 0)" ]; then
  echo "An error occurred (ThrottlingException)" >&2
  exit 254
fi
cat "$SCEN/value"
EOF2
chmod +x "$ROOT/bin/aws"

ID_A="0123456789abcdef0123456789abcdef.access"
SECRET_A="s3cr3t-value-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

run_case() { # run_case NAME VALUE FAILCOUNT -> sets RC, OUT, ENVF, CALLS
  SCEN="$ROOT/$1"
  mkdir -p "$SCEN"
  printf '%s' "$2" >"$SCEN/value"
  echo "$3" >"$SCEN/fail-count"
  ENVF="$SCEN/github_env"
  : >"$ENVF"
  OUT=$(SCEN="$SCEN" PATH="$ROOT/bin:$PATH" GITHUB_ENV="$ENVF" BASTION_CF_ACCESS_RETRY_SLEEP=0 bash "$TARGET" 2>&1)
  RC=$?
  CALLS=$(wc -l <"$SCEN/calls" 2>/dev/null | tr -d ' ' || echo 0)
}

# E1: 正しい JSON -> 1回読み、同じ組を GITHUB_ENV へ。値は add-mask 以外で出さない。
run_case e1 "{\"client_id\":\"$ID_A\",\"client_secret\":\"$SECRET_A\"}" 0
check "E1 exit 0" 0 "$RC"
check "E1 aws 1回" 1 "$CALLS"
check "E1 新パラメータを読む" 1 "$(grep -c -- '--name bastion-cf-access-credentials --with-decryption' "$SCEN/calls" 2>/dev/null || echo 0)"
check "E1 GITHUB_ENV id" "CF_ACCESS_CLIENT_ID=$ID_A" "$(grep '^CF_ACCESS_CLIENT_ID=' "$ENVF")"
check "E1 GITHUB_ENV secret" "CF_ACCESS_CLIENT_SECRET=$SECRET_A" "$(grep '^CF_ACCESS_CLIENT_SECRET=' "$ENVF")"
check "E1 GITHUB_ENV 2行のみ" 2 "$(wc -l <"$ENVF" | tr -d ' ')"
check "E1 id を mask" 1 "$(grep -cxF "::add-mask::$ID_A" <<<"$OUT")"
check "E1 secret を mask" 1 "$(grep -cxF "::add-mask::$SECRET_A" <<<"$OUT")"
check "E1 mask 以外に secret を出さない" 0 "$(grep -vF '::add-mask::' <<<"$OUT" | grep -cF "$SECRET_A")"
check "E1 mask が GITHUB_ENV 書き込みより前(出力上 mask 2行)" 2 "$(grep -c '^::add-mask::' <<<"$OUT")"

# E2: 2回失敗して3回目で取れる -> 成功、3回呼ぶ。
run_case e2 "{\"client_id\":\"$ID_A\",\"client_secret\":\"$SECRET_A\"}" 2
check "E2 exit 0" 0 "$RC"
check "E2 aws 3回" 3 "$CALLS"
check "E2 GITHUB_ENV 2行" 2 "$(wc -l <"$ENVF" | tr -d ' ')"

# E3: 3回とも失敗 -> 失敗、GITHUB_ENV は空、4回目は呼ばない。
run_case e3 "{\"client_id\":\"$ID_A\",\"client_secret\":\"$SECRET_A\"}" 9
check "E3 exit 非0" 1 "$([ "$RC" -ne 0 ] && echo 1 || echo 0)"
check "E3 aws 3回" 3 "$CALLS"
check "E3 GITHUB_ENV 空" 0 "$(wc -l <"$ENVF" | tr -d ' ')"

# E4: client_secret が無い -> 失敗、何も書かない、値を出さない。
run_case e4 "{\"client_id\":\"$ID_A\"}" 0
check "E4 exit 非0" 1 "$([ "$RC" -ne 0 ] && echo 1 || echo 0)"
check "E4 GITHUB_ENV 空" 0 "$(wc -l <"$ENVF" | tr -d ' ')"
check "E4 id を出さない(mask 除く)" 0 "$(grep -vF '::add-mask::' <<<"$OUT" | grep -cF "$ID_A")"

# E5: 空文字の client_id -> 失敗。
run_case e5 "{\"client_id\":\"\",\"client_secret\":\"$SECRET_A\"}" 0
check "E5 exit 非0" 1 "$([ "$RC" -ne 0 ] && echo 1 || echo 0)"
check "E5 GITHUB_ENV 空" 0 "$(wc -l <"$ENVF" | tr -d ' ')"

# E6: JSON でない(旧形式の素の値など) -> 失敗、中身を出さない。
run_case e6 "$SECRET_A" 0
check "E6 exit 非0" 1 "$([ "$RC" -ne 0 ] && echo 1 || echo 0)"
check "E6 GITHUB_ENV 空" 0 "$(wc -l <"$ENVF" | tr -d ' ')"
check "E6 中身を出さない" 0 "$(grep -vF '::add-mask::' <<<"$OUT" | grep -cF "$SECRET_A")"

# E7: 値に改行(GITHUB_ENV への行注入) -> 失敗、何も書かない。
run_case e7 "{\"client_id\":\"$ID_A\",\"client_secret\":\"abc\\nEVIL=1\"}" 0
check "E7 exit 非0" 1 "$([ "$RC" -ne 0 ] && echo 1 || echo 0)"
check "E7 GITHUB_ENV 空" 0 "$(wc -l <"$ENVF" | tr -d ' ')"

# E8: 文字列でない値(数値) -> 失敗。
run_case e8 "{\"client_id\":123,\"client_secret\":\"$SECRET_A\"}" 0
check "E8 exit 非0" 1 "$([ "$RC" -ne 0 ] && echo 1 || echo 0)"
check "E8 GITHUB_ENV 空" 0 "$(wc -l <"$ENVF" | tr -d ' ')"

# W1: workflow は旧パラメータ2件を読まず、bastion の資格情報は全てこのスクリプト経由で得る。
WF="$REPO_ROOT/.github/workflows"
check "W1 旧 client-id パラメータの参照 0" 0 "$(grep -l 'bastion-cf-access-client-id' "$WF"/*.yml "$WF"/*.yaml 2>/dev/null | wc -l | tr -d ' ')"
check "W1 旧 client-secret パラメータの参照 0" 0 "$(grep -l 'bastion-cf-access-client-secret' "$WF"/*.yml "$WF"/*.yaml 2>/dev/null | wc -l | tr -d ' ')"
check "W1 CF_ACCESS_CLIENT_ID を GITHUB_ENV へ直接書く workflow 0" 0 "$(grep -l 'CF_ACCESS_CLIENT_ID=.*GITHUB_ENV' "$WF"/*.yml "$WF"/*.yaml 2>/dev/null | wc -l | tr -d ' ')"
check "W1 Setup Cloudflare credentials 15か所がスクリプトを使う" 15 "$(grep -h -A2 'name: Setup Cloudflare credentials' "$WF"/*.yml | grep -c 'run: .github/scripts/bastion-cf-access-env.sh')"

echo "PASS=$PASS FAIL=$FAIL"
[ "$FAIL" -eq 0 ]
