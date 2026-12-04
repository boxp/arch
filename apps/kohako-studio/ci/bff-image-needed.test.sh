#!/usr/bin/env bash
# BOXP-1036: BFF イメージを作るかの判定を仕様 (Projects/kohako-home/image-split-spec.md) の例で確かめる。
# ghcr の照会は KOHAKO_DIGEST_CMD で差し替え、FAKE_<タグ> の値を digest として返す（空なら照会失敗）。
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
fail=0
fake=$(mktemp)
trap 'rm -f "$fake"' EXIT
cat >"$fake" <<'FAKE'
#!/usr/bin/env bash
tag=${1##*:}
var="FAKE_${tag//-/_}"
[ -n "${!var:-}" ] || exit 1
printf '%s\n' "${!var}"
FAKE
chmod +x "$fake"
check() { # name expected env...
  local name=$1 want=$2 got
  shift 2
  got=$(env "$@" KOHAKO_DIGEST_CMD="$fake" "$here/bff-image-needed.sh" ghcr.io/x/bff tree-abc) || got="exit:$?"
  if [ "$got" = "$want" ]; then echo "ok   $name"; else
    echo "FAIL $name: want=$want got=$got"
    fail=1
  fi
}
# web だけの変更: latest が今の tree と同じ版 → 作らない
check "web-only (latest = tree)" false FAKE_tree_abc=sha256:1 FAKE_latest=sha256:1
# bff を変えた: tree タグがまだ無い → 作る
check "bff changed (no tree tag)" true FAKE_latest=sha256:1
# bff を戻した: tree タグは過去にあるが latest は別の版 → 作る
check "bff reverted (latest differs)" true FAKE_tree_abc=sha256:1 FAKE_latest=sha256:2
# 初回: どちらも無い → 作る
check "first build (nothing)" true
# 照会失敗（latest が取れない）→ 作る側へ倒す
check "lookup failed" true FAKE_tree_abc=sha256:1
exit "$fail"
