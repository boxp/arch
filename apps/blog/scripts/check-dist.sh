#!/usr/bin/env bash
# BOXP-1297: ビルド済み dist を配備前に確かめる（仕様 Projects/blog-b0xp-io/spec.md 2・4 章）。
#   scripts/check-dist.sh stage|stage-assets|production [DIST]
# - 両方: Worker コードや Pages 用の制御ファイル・symlink・source map・生の Markdown が無い。索引・検索・RSS がある。
# - stage-assets: 配備 job（main の checker）で使う。stage の印だけを見て、記事の有無は見ない（原稿は source_branch 側にある）。
# - stage: noindex・stage バナー・robots.txt Disallow があり、下書き記事も出ている。
# - production: noindex もバナーも無く、draft: true の記事は個別ページ・一覧・RSS・sitemap・検索のどこにも無い。
set -euo pipefail

mode=${1:?usage: check-dist.sh stage|stage-assets|production [DIST]}
dist=${2:-dist}
here=$(cd "$(dirname "$0")/.." && pwd)
posts_dir="$here/src/content/posts"

fail() {
  echo "check-dist ($mode): $*" >&2
  exit 1
}

[ -d "$dist" ] || fail "$dist がありません"
[ -z "$(find "$dist" -type l)" ] || fail "symlink があります"
for f in _worker.js _routes.json _headers _redirects functions; do
  [ ! -e "$dist/$f" ] || fail "$f があります（assets だけを配備する）"
done
[ -z "$(find "$dist" -name '*.map' -o -name '*.md' -o -name '*.mdx' | head -n 1)" ] || fail "source map か Markdown 原稿があります"
for f in index.html 404.html rss.xml robots.txt sitemap-index.xml search/index.html pagefind/pagefind-ui.js; do
  [ -s "$dist/$f" ] || fail "$f がありません"
done
[ -n "$(find "$dist/pagefind" -name '*.pf_meta' | head -n 1)" ] || fail "Pagefind の索引がありません"

# 記事ごとの draft を原稿の frontmatter から読む。YAML として false になる書き方
# （引用符付きキー・False・行末コメント）も公開と数える（仕様 2 章）。
is_published() {
  awk 'NR == 1 && $0 != "---" { exit }
       NR > 1 && $0 == "---" { exit }
       tolower($0) ~ /^["\047]?draft["\047]?[ \t]*:[ \t]*false[ \t]*(#.*)?$/ { found = 1 }
       END { exit !found }' "$1"
}
drafts=()
published=()
for d in "$posts_dir"/*/; do
  slug=$(basename "$d")
  src=
  for f in "${d}index.md" "${d}index.mdx"; do [ -f "$f" ] && src=$f; done
  [ -n "$src" ] || continue
  if is_published "$src"; then
    published+=("$slug")
  else
    drafts+=("$slug")
  fi
done

case "$mode" in
  stage | stage-assets)
    grep -q 'name="robots" content="noindex, nofollow"' "$dist/index.html" || fail "noindex がありません"
    grep -q 'data-stage-banner' "$dist/index.html" || fail "stage バナーがありません"
    grep -qx 'Disallow: /' "$dist/robots.txt" || fail "robots.txt が Disallow: / ではありません"
    if [ "$mode" = stage-assets ]; then
      echo "check-dist ($mode): ok"
      exit 0
    fi
    for slug in ${drafts[@]+"${drafts[@]}"} ${published[@]+"${published[@]}"}; do
      [ -s "$dist/posts/$slug/index.html" ] || fail "記事 $slug がありません"
    done
    ;;
  production)
    ! grep -q 'noindex' "$dist/index.html" || fail "production に noindex があります"
    ! grep -rq 'data-stage-banner' "$dist" --include='*.html' || fail "production に stage バナーがあります"
    ! grep -qx 'Disallow: /' "$dist/robots.txt" || fail "production の robots.txt が全体を Disallow しています"
    for slug in ${drafts[@]+"${drafts[@]}"}; do
      [ ! -e "$dist/posts/$slug" ] || fail "下書き $slug の個別ページがあります"
      ! grep -rqF "/posts/$slug/" "$dist" --include='*.html' --include='*.xml' || fail "下書き $slug へのリンクがあります"
      ! grep -rqF "/posts/$slug/" "$dist/pagefind" || fail "下書き $slug が検索索引にあります"
    done
    for slug in ${published[@]+"${published[@]}"}; do
      [ -s "$dist/posts/$slug/index.html" ] || fail "記事 $slug がありません"
    done
    ;;
  *) fail "mode は stage か production" ;;
esac

echo "check-dist ($mode): ok (drafts: ${#drafts[@]}, published: ${#published[@]})"
