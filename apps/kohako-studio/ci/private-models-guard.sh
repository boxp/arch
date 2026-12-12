#!/usr/bin/env bash
# BOXP-1179: 本人限定の次世代モデル（kohako-next-*）のモデル・素材・動画を公開リポジトリに入れない。
# 仕様: Projects/kohako-openamika-ui/nextgen/rig-model-registry-spec.md R6（方針 BOXP-1177 §9）。
# 追跡ファイルの一覧は既定で git ls-files。試験では PRIVATE_MODELS_LIST_CMD で差し替える。
set -euo pipefail
cmd=${PRIVATE_MODELS_LIST_CMD:-git -C "$(dirname "$0")/../../.." ls-files}
found=0
while IFS= read -r path; do
  [ -n "$path" ] || continue
  base=${path##*/}
  ext=${base##*.}
  ext=${ext,,}
  case $base in kohako-next-*) ;; *) continue ;; esac
  case $ext in
    p2lrt | moc3 | psd | png | jpg | jpeg | webp | gif | mp4 | webm | mov | wav | zip)
      printf '本人限定のモデル・素材は公開リポジトリに入れない (BOXP-1179 R6): %s\n' "$path" >&2
      found=1
      ;;
  esac
done < <($cmd)
exit "$found"
