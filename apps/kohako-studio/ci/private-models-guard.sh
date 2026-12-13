#!/usr/bin/env bash
# BOXP-1179: 本人限定の次世代モデル（kohako-next-*）のモデル・素材・動画を公開リポジトリに入れない。
# 仕様: Projects/kohako-openamika-ui/nextgen/rig-model-registry-spec.md R6（方針 BOXP-1177 §9）・R6a（BOXP-1222 の例外）。
# 追跡ファイルの一覧は既定で git ls-files。試験では PRIVATE_MODELS_LIST_CMD で差し替える。
# 対象: ファイル名か途中のディレクトリ名が kohako-next- で始まり、拡張子がモデル・素材・動画・音声のもの。
# 例外 (R6a): 許可リスト（sha256sum 形式。既定 private-models-allowed.sha256）に書いたパスと中身の sha256 の組だけ通す。
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=${PRIVATE_MODELS_ROOT:-$here/../../..}
allow=${PRIVATE_MODELS_ALLOW:-$here/private-models-allowed.sha256}
cmd=${PRIVATE_MODELS_LIST_CMD:-git -C "$root" ls-files}
# 一覧を先に取り、取れなければ（コマンドの失敗）このまま失敗する。
list=$($cmd)
# 許可リストの「パス -> sha256」。無ければ空（R6 のまま）。
declare -A allowed=()
if [ -f "$allow" ]; then
  while read -r sum apath; do
    case $sum in '' | '#'*) continue ;; esac
    allowed[$apath]=$sum
  done <"$allow"
fi
found=0
while IFS= read -r path; do
  [ -n "$path" ] || continue
  base=${path##*/}
  ext=${base##*.}
  ext=${ext,,}
  case /$path in */kohako-next-*) ;; *) continue ;; esac
  case $ext in
    p2lrt | psd2live | moc3 | psd | png | jpg | jpeg | webp | gif | mp4 | webm | mov | wav | zip)
      want=${allowed[$path]:-}
      if [ -n "$want" ] && [ -f "$root/$path" ]; then
        got=$(sha256sum "$root/$path" | cut -d' ' -f1)
        [ "$got" = "$want" ] && continue
        printf '許可リストの sha256 と中身が違う (BOXP-1222 R6a): %s\n' "$path" >&2
      fi
      printf '本人限定のモデル・素材は公開リポジトリに入れない (BOXP-1179 R6): %s\n' "$path" >&2
      found=1
      ;;
  esac
done <<<"$list"
exit "$found"
