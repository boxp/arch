#!/usr/bin/env bash
# BOXP-1179: 本人限定の次世代モデル（kohako-next-*）のモデル・素材・動画を公開リポジトリに入れない。
# 仕様: Projects/kohako-openamika-ui/nextgen/rig-model-registry-spec.md R6（方針 BOXP-1177 §9）。
# 追跡ファイルの一覧は既定で git ls-files。試験では PRIVATE_MODELS_LIST_CMD で差し替える。
# 対象: ファイル名か途中のディレクトリ名が kohako-next- で始まり、拡張子がモデル・素材・動画・音声のもの。
set -euo pipefail
cmd=${PRIVATE_MODELS_LIST_CMD:-git -C "$(dirname "$0")/../../.." ls-files}
# 一覧を先に取り、取れなければ（コマンドの失敗）このまま失敗する。
list=$($cmd)
found=0
while IFS= read -r path; do
  [ -n "$path" ] || continue
  base=${path##*/}
  ext=${base##*.}
  ext=${ext,,}
  case /$path in */kohako-next-*) ;; *) continue ;; esac
  case $ext in
    p2lrt | psd2live | moc3 | psd | png | jpg | jpeg | webp | gif | mp4 | webm | mov | wav | zip)
      printf '本人限定のモデル・素材は公開リポジトリに入れない (BOXP-1179 R6): %s\n' "$path" >&2
      found=1
      ;;
  esac
done <<<"$list"
exit "$found"
