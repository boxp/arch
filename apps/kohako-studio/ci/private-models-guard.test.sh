#!/usr/bin/env bash
# BOXP-1179: 本人限定モデルの検査を仕様 (Projects/kohako-openamika-ui/nextgen/rig-model-registry-spec.md R6) の例で確かめる。
# 追跡ファイルの一覧は PRIVATE_MODELS_LIST_CMD で差し替える（1 行 1 パス）。
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
fail=0
list=$(mktemp)
trap 'rm -f "$list"' EXIT
check() { # name expected(pass|fail) paths...
  local name=$1 want=$2 got
  shift 2
  printf '%s\n' "$@" >"$list"
  if PRIVATE_MODELS_LIST_CMD="cat $list" "$here/private-models-guard.sh" >/dev/null 2>&1; then got=pass; else got=fail; fi
  if [ "$got" = "$want" ]; then echo "ok   $name"; else
    echo "FAIL $name: want=$want got=$got"
    fail=1
  fi
}
check "next の p2lrt" fail apps/kohako-studio/web/public/kohako/live2d/kohako/kohako-next-v1.p2lrt
check "作り方のコード" pass apps/kohako-studio/rig/kohako-next-v1/build.py apps/kohako-studio/rig/kohako-next-v1/README.md
check "公開モデル v11r" pass apps/kohako-studio/web/public/kohako/live2d/kohako/kohako-full-v11r.p2lrt
check "next の画像" fail apps/kohako-studio/docs/kohako-next-v1-neutral.png
check "next の動画（大文字の拡張子）" fail apps/kohako-studio/x/kohako-next-v2-slow.MP4
check "混在でも 1 つあれば失敗" fail apps/kohako-studio/rig/kohako-next-v1/build.py apps/kohako-studio/web/public/kohako/live2d/kohako/kohako-next-v1.p2lrt
check "空の一覧" pass ""
check "next の作業場所の部品画像" fail apps/kohako-studio/rig/kohako-next-v1/layout/face.png
check "next の psd2live 出力" fail apps/kohako-studio/rig/kohako-next-v1/out/kohako-next-v1.psd2live
check "名前だけ next の psd2live" fail tmp/kohako-next-v2.psd2live
check "作業場所の設定・照合" pass apps/kohako-studio/rig/kohako-next-v1/parts.json apps/kohako-studio/rig/kohako-next-v1/parts.sha256
check "v11r の作業場所の画像" pass apps/kohako-studio/rig/kohako-full-v11r/mask.png
# 一覧を取れないときは通さない
if PRIVATE_MODELS_LIST_CMD="false" "$here/private-models-guard.sh" >/dev/null 2>&1; then
  echo "FAIL 一覧の失敗: want=fail got=pass"
  fail=1
else echo "ok   一覧の失敗"; fi
exit "$fail"
