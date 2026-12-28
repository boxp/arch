#!/usr/bin/env bash
# usage: fetch-bundle.sh OUT_DIR
# 配布物だけを置く非公開リポジトリ boxp/hitohako-gbc-play を、読取り専用の deploy key で OUT_DIR へ取り出す。
# ログは公開されるので、出すのは配布物のコミットと ROM の sha256 と大きさだけ。中身や commit message は出さない。
# GITHUB_OUTPUT に ready (true/false)、rev、rom_sha256、action_rom_sha256（アクションのページが無ければ none）、
# next_rom_sha256（候補のページ /action-next/ が無ければ none）、trial_rom_sha256（原画の小試験のページ /action-trial/ が無ければ none）、
# gpt_rom_sha256（ChatGPT の原画からの候補のページ /action-gpt/ が無ければ none）、
# turret_rom_sha256（ドリーム砲台の動きの試作のページ /turret/ が無ければ none）、
# stage2_rom_sha256（2 面とドリーム砲台の候補版のページ /action-stage2/ が無ければ none）、
# rush_rom_sha256（疾走版 P1 の候補のページ /action-rush/ が無ければ none）、
# sprite_rom_sha256（走りの絵の作り方の見比べのページ /action-sprite/ が無ければ none）、
# sprite_c_rom_sha256（走りの比較の候補 C のページ /action-sprite-c/ が無ければ none）、
# rush_b_rom_sha256（疾走版 2 面の山場の候補「はね玉」のページ /action-rush-b/ が無ければ none）を書く。
set -euo pipefail

out=${1:?usage: fetch-bundle.sh OUT_DIR}
: "${HITOHAKO_GBC_PLAY_DEPLOY_KEY:?HITOHAKO_GBC_PLAY_DEPLOY_KEY is required}"
repo=${PLAY_SITE_REPO:-git@github.com:boxp/hitohako-gbc-play.git}
output=${GITHUB_OUTPUT:-/dev/stdout}

# 配布物のファイルの一覧。これ以外があれば配備しない（ソースや原画が紛れ込んだ時に止める。原画の小試験の比べるページ用の絵 3 つと、/action-gpt/ の比べるページ用の絵 30 個だけは、下の trial_files・gpt_files に名前で載せる）。
# 1 つでも欠けていても配備しない（欠けた配布物で、動いているページを壊さない）。
allowed='
NOTICE.txt
_headers
index.html
play.css
play.js
robots.txt
rom/hitohako_gbc.gbc
save.js
vendor/binjgb/LICENSE
vendor/binjgb/LICENSE.gbstudio
vendor/binjgb/binjgb.js
vendor/binjgb/binjgb.wasm
version.json
'
# 横スクロールアクション 1 面試作のページ（/action/、BOXP-704）。boxp/hitohako-gbc の CI が足すまでは無い。
# 1 つも無ければ今までどおり（SRPG のページだけ）配備し、1 つでもあれば 5 つ全部がそろっていることを求める。
action_files='
action/NOTICE.txt
action/index.html
action/play.js
action/rom/hitohako_action.gbc
action/version.json
'
# 人物の絵の候補を本人が確かめるページ（/action-next/、BOXP-740）。/action/ と同じ 5 つで、/action/ の公開中の ROM は上書きしない。
# 無ければ今までどおり。1 つでもあれば 5 つ全部がそろっていることを求める（/action/ と同じ確かめ方）。
next_files='
action-next/NOTICE.txt
action-next/index.html
action-next/play.js
action-next/rom/hitohako_action.gbc
action-next/version.json
'
# 人物原画の小試験を本人が確かめるページ（/action-trial/、BOXP-740 TD-01）。/action/ と同じ 5 つと、原画と GBC の実寸を比べるページの 5 つ。
# /action/ と /action-next/ の ROM は上書きしない。無ければ今までどおり。1 つでもあれば 10 個全部がそろっていることを求める。
trial_files='
action-trial/NOTICE.txt
action-trial/art/hito_serious_48.png
action-trial/art/hito_serious_gbc.png
action-trial/art/hito_serious_orig.jpg
action-trial/compare.css
action-trial/compare.html
action-trial/index.html
action-trial/play.js
action-trial/rom/hitohako_action.gbc
action-trial/version.json
'

# ChatGPT の完成原画から変換した人物の絵の候補を本人が確かめるページ（/action-gpt/、BOXP-740 TD-01 rev 853aeec4）。/action/ と同じ 5 つと、
# 15 枚の原画と GBC の実寸を比べるページ（compare.html・compare.css と art/ の絵 30 個）。/action/・/action-next/・/action-trial/ の ROM は上書きしない。
# 無ければ今までどおり。1 つでもあれば 37 個全部がそろっていることを求める。
gpt_files='
action-gpt/NOTICE.txt
action-gpt/art/demo_eyes_gbc.png
action-gpt/art/demo_eyes_orig.jpg
action-gpt/art/demo_friends_gbc.png
action-gpt/art/demo_friends_orig.jpg
action-gpt/art/demo_guard_gbc.png
action-gpt/art/demo_guard_orig.jpg
action-gpt/art/demo_hero_gbc.png
action-gpt/art/demo_hero_orig.jpg
action-gpt/art/face_hito_serious_gbc.png
action-gpt/art/face_hito_serious_orig.jpg
action-gpt/art/face_hito_shy_gbc.png
action-gpt/art/face_hito_shy_orig.jpg
action-gpt/art/face_hito_smile_gbc.png
action-gpt/art/face_hito_smile_orig.jpg
action-gpt/art/face_kid_joy_gbc.png
action-gpt/art/face_kid_joy_orig.jpg
action-gpt/art/face_kujo_gbc.png
action-gpt/art/face_kujo_grave_gbc.png
action-gpt/art/face_kujo_grave_orig.jpg
action-gpt/art/face_kujo_orig.jpg
action-gpt/art/face_oba_smile_gbc.png
action-gpt/art/face_oba_smile_orig.jpg
action-gpt/art/face_oba_worry_gbc.png
action-gpt/art/face_oba_worry_orig.jpg
action-gpt/art/face_rio_gbc.png
action-gpt/art/face_rio_orig.jpg
action-gpt/art/face_sana_gbc.png
action-gpt/art/face_sana_orig.jpg
action-gpt/art/face_town_gbc.png
action-gpt/art/face_town_orig.jpg
action-gpt/compare.css
action-gpt/compare.html
action-gpt/index.html
action-gpt/play.js
action-gpt/rom/hitohako_action.gbc
action-gpt/version.json
'
# ドリーム砲台の動きの試作を本人が試すページ（/turret/、BOXP-804）。本編とは別の ROM（rom/dream_turret.gbc）で、ページの形は /action/ と同じ 5 つ。
# 本編の ROM（rom/・action*/）は上書きしない。無ければ今までどおり。1 つでもあれば 5 つ全部がそろっていることを求める。
turret_files='
turret/NOTICE.txt
turret/index.html
turret/play.js
turret/rom/dream_turret.gbc
turret/version.json
'
# アクションの 2 面とドリーム砲台の候補版を本人が確かめるページ（/action-stage2/、BOXP-821）。/action/ と同じ 5 つで、ROM の名前も同じ（中身は候補版の ROM）。
# /action/ の公開中の ROM も、ほかの道（rom/・action-next/・action-trial/・action-gpt/・turret/）も上書きしない。
# 無ければ今までどおり。1 つでもあれば 5 つ全部がそろっていることを求める（/action/ と同じ確かめ方）。
stage2_files='
action-stage2/NOTICE.txt
action-stage2/index.html
action-stage2/play.js
action-stage2/rom/hitohako_action.gbc
action-stage2/version.json
'
# アクションの疾走版 P1 の候補（1 面前半の手触りの試作）を本人が確かめるページ（/action-rush/、BOXP-872）。/action/ と同じ 5 つで、ROM の名前も同じ（中身は候補の ROM）。
# /action/ の公開中の ROM も、ほかの道（rom/・action-next/・action-trial/・action-gpt/・turret/・action-stage2/）も上書きしない。
# 無ければ今までどおり。1 つでもあれば 5 つ全部がそろっていることを求める（/action/ と同じ確かめ方）。
rush_files='
action-rush/NOTICE.txt
action-rush/index.html
action-rush/play.js
action-rush/rom/hitohako_action.gbc
action-rush/version.json
'
# 疾走版 2 面の山場「夜咲きの影」の試遊候補「はね玉」（/action-rush-b/、BOXP-1318 TD-01）。/action/ と同じ 5 つで、ROM の名前も同じ（中身は候補の ROM）。
# /action-rush/（いまの 2 面候補 v0.35）も、ほかの道も上書きしない。無ければ今までどおり。1 つでもあれば 5 つ全部がそろっていることを求める（/action/ と同じ確かめ方）。
rush_b_files='
action-rush-b/NOTICE.txt
action-rush-b/index.html
action-rush-b/play.js
action-rush-b/rom/hitohako_action.gbc
action-rush-b/version.json
'
# ひとはこの走りの絵の作り方の見比べ（/action-sprite/、BOXP-875）。/action/ と同じ 5 つ（ROM の名前も同じ。中身は走りの 6 コマだけを手で打った候補の ROM）と、
# 2 つの ROM を同じ操作で動かして撮った画面を並べるページ（compare.html・compare.css・compare.js、動画の PNG 2 つ・loops.json・コマを並べた絵 frames.png）。
# /action/ の公開中の ROM も、ほかの道も上書きしない。無ければ今までどおり。1 つでもあれば 12 個全部がそろっていることを求める。
sprite_files='
action-sprite/NOTICE.txt
action-sprite/compare.css
action-sprite/compare.html
action-sprite/compare.js
action-sprite/frames.png
action-sprite/index.html
action-sprite/loop_a.png
action-sprite/loop_b.png
action-sprite/loops.json
action-sprite/play.js
action-sprite/rom/hitohako_action.gbc
action-sprite/version.json
'
# ひとはこの走りの比較の候補 C（/action-sprite-c/、BOXP-875 TD-01。足運びを見直した脚）。/action/ と同じ 5 つ（ROM の名前も同じ）と、
# B（/action-sprite/）と C の ROM を同じ操作で動かして撮った画面を並べるページ（compare.html・compare.css・compare.js、動画の PNG 2 つ (loop_b.png・loop_c.png)・loops.json・frames.png）。
# /action-sprite/ (B) も、ほかの道も上書きしない。無ければ今までどおり。1 つでもあれば 12 個全部がそろっていることを求める。
sprite_c_files='
action-sprite-c/NOTICE.txt
action-sprite-c/compare.css
action-sprite-c/compare.html
action-sprite-c/compare.js
action-sprite-c/frames.png
action-sprite-c/index.html
action-sprite-c/loop_b.png
action-sprite-c/loop_c.png
action-sprite-c/loops.json
action-sprite-c/play.js
action-sprite-c/rom/hitohako_action.gbc
action-sprite-c/version.json
'
# 無い道を開いた時のページ（404.html、BOXP-804 TD-02）。これが配布物に無いと Cloudflare Pages は無い道すべてに index.html を 200 で返し、
# その道からはスクリプトを読めないので、ページが「版を確かめています…」のまま黙って止まる。
# boxp/hitohako-gbc の CI が足すまでは無いので、無ければ今までどおり配備する。あれば、空でなく、スクリプトを持たないことを求める。
optional_files='
404.html
'

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
(
  umask 077
  printf '%s\n' "$HITOHAKO_GBC_PLAY_DEPLOY_KEY" >"$tmp/key"
)
# GitHub が公開しているホスト鍵（https://api.github.com/meta の ssh_keys）
echo "github.com ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl" >"$tmp/known_hosts"
export GIT_SSH_COMMAND="ssh -i $tmp/key -o IdentitiesOnly=yes -o UserKnownHostsFile=$tmp/known_hosts -o StrictHostKeyChecking=yes"

rm -rf "$out"
git clone -q --depth 1 --branch main "$repo" "$out"
rev=$(git -C "$out" rev-parse HEAD)
rm -rf "$out/.git"

if [ ! -f "$out/index.html" ]; then
  echo "the bundle repository has no site yet (rev $rev)"
  echo "ready=false" >>"$output"
  exit 0
fi

unexpected=$(cd "$out" && find . -type f -o -type l | sed 's|^\./||' | LC_ALL=C sort | grep -vxF -f <(printf '%s%s%s%s%s%s%s%s%s%s%s%s' "$allowed" "$action_files" "$next_files" "$trial_files" "$gpt_files" "$turret_files" "$stage2_files" "$rush_files" "$rush_b_files" "$sprite_files" "$sprite_c_files" "$optional_files" | sed '/^$/d') || true)
if [ -n "$unexpected" ]; then
  echo "the bundle has $(wc -l <<<"$unexpected") file(s) outside the allowlist; refusing to deploy" >&2
  exit 1
fi
if [ -n "$(find "$out" -type l)" ]; then
  echo "the bundle has a symlink; refusing to deploy" >&2
  exit 1
fi
# 一覧の物は全部そろっていて、空でないこと。ページは 1 つでも欠けると起動しないので、
# 欠けた配布物で配信中の正常なページを上書きしない。
while IFS= read -r f; do
  [ -n "$f" ] || continue
  [ -f "$out/$f" ] && [ -s "$out/$f" ] || {
    echo "the bundle lacks $f (or it is empty)" >&2
    exit 1
  }
done <<<"$allowed"
if [ -e "$out/404.html" ]; then
  [ -s "$out/404.html" ] || {
    echo "the bundle's 404.html is empty" >&2
    exit 1
  }
  # 無い道はどの深さでも開かれるので、道によって読めなくなる物（スクリプト）に頼らないこと。
  if grep -qi '<script' "$out/404.html"; then
    echo "the bundle's 404.html has a script" >&2
    exit 1
  fi
fi
# ページが読む物が、ページから実際に参照されていること（名前だけ合って中身が別物、を減らす）。
for ref in play.css save.js play.js; do
  grep -qF "$ref" "$out/index.html" || {
    echo "the bundle's index.html does not refer to $ref" >&2
    exit 1
  }
done
[ "$(head -c 4 "$out/vendor/binjgb/binjgb.wasm" | od -An -tx1 | tr -d ' \n')" = "0061736d" ] || {
  echo "the bundle's emulator is not a wasm module" >&2
  exit 1
}
jq -e 'type == "object"' "$out/version.json" >/dev/null || {
  echo "the bundle's version.json is not a JSON object" >&2
  exit 1
}
grep -q 'X-Robots-Tag: noindex' "$out/_headers" || {
  echo "the bundle's _headers lacks noindex" >&2
  exit 1
}
want=$(jq -r '.rom_sha256' "$out/version.json")
got=$(sha256sum "$out/rom/hitohako_gbc.gbc" | cut -d' ' -f1)
[[ "$want" =~ ^[0-9a-f]{64}$ ]] && [ "$want" = "$got" ] || {
  echo "version.json does not match the ROM" >&2
  exit 1
}
# アクションのページ（action/ と、候補の action-next/、原画の小試験の action-trial/）: 5 つのうち 1 つでもあれば、全部そろって空でなく、
# ページが自分の物を参照し、version.json と ROM が合うこと。
check_action_dir() { # check_action_dir DIR FILES [ROM] → ROM の sha256 を出す（ROM は DIR の中の道。既定 rom/hitohako_action.gbc）
  local d=$1 files=$2 rom=${3:-rom/hitohako_action.gbc} f ref want sha
  while IFS= read -r f; do
    [ -n "$f" ] || continue
    [ -f "$out/$f" ] && [ -s "$out/$f" ] || {
      echo "the bundle lacks $f (or it is empty)" >&2
      return 1
    }
  done <<<"$files"
  for ref in ../play.css ../vendor/binjgb/binjgb.js play.js; do
    grep -qF "\"$ref\"" "$out/$d/index.html" || {
      echo "the bundle's $d/index.html does not refer to $ref" >&2
      return 1
    }
  done
  jq -e 'type == "object"' "$out/$d/version.json" >/dev/null || {
    echo "the bundle's $d/version.json is not a JSON object" >&2
    return 1
  }
  want=$(jq -r '.rom_sha256' "$out/$d/version.json")
  [ "$(jq -r .rom "$out/$d/version.json")" = "$rom" ] || {
    echo "$d/version.json does not name $rom" >&2
    return 1
  }
  sha=$(sha256sum "$out/$d/$rom" | cut -d' ' -f1)
  [[ "$want" =~ ^[0-9a-f]{64}$ ]] && [ "$want" = "$sha" ] || {
    echo "$d/version.json does not match the $d ROM" >&2
    return 1
  }
  echo "$sha"
}
action_sha256=""
if [ -e "$out/action" ]; then
  action_sha256=$(check_action_dir action "$action_files") || exit 1
fi
next_sha256=""
if [ -e "$out/action-next" ]; then
  next_sha256=$(check_action_dir action-next "$next_files") || exit 1
fi
trial_sha256=""
if [ -e "$out/action-trial" ]; then
  trial_sha256=$(check_action_dir action-trial "$trial_files") || exit 1
fi
gpt_sha256=""
if [ -e "$out/action-gpt" ]; then
  gpt_sha256=$(check_action_dir action-gpt "$gpt_files") || exit 1
fi
turret_sha256=""
if [ -e "$out/turret" ]; then
  turret_sha256=$(check_action_dir turret "$turret_files" rom/dream_turret.gbc) || exit 1
fi
stage2_sha256=""
if [ -e "$out/action-stage2" ]; then
  stage2_sha256=$(check_action_dir action-stage2 "$stage2_files") || exit 1
fi
rush_sha256=""
if [ -e "$out/action-rush" ]; then
  rush_sha256=$(check_action_dir action-rush "$rush_files") || exit 1
fi
rush_b_sha256=""
if [ -e "$out/action-rush-b" ]; then
  rush_b_sha256=$(check_action_dir action-rush-b "$rush_b_files") || exit 1
fi
sprite_sha256=""
if [ -e "$out/action-sprite" ]; then
  sprite_sha256=$(check_action_dir action-sprite "$sprite_files") || exit 1
  # 見比べのページの loops.json は、動画の大きさ (160 × 144 を frames 枚) を書いた JSON であること
  jq -e '(.frames | type == "number") and .width == 160 and .height == 144' "$out/action-sprite/loops.json" >/dev/null || {
    echo "the bundle's action-sprite/loops.json is not the expected JSON" >&2
    exit 1
  }
fi
sprite_c_sha256=""
if [ -e "$out/action-sprite-c" ]; then
  sprite_c_sha256=$(check_action_dir action-sprite-c "$sprite_c_files") || exit 1
  jq -e '(.frames | type == "number") and .width == 160 and .height == 144' "$out/action-sprite-c/loops.json" >/dev/null || {
    echo "the bundle's action-sprite-c/loops.json is not the expected JSON" >&2
    exit 1
  }
fi
# 大きさの上限 (思いがけず大きい配布物を止めるため)。/action-rush/ (BOXP-872。256 KiB の ROM) を足すと 8,000,000 に近づく
# (2026-12-01 の配布物は約 7.7 MB + ディレクトリ) ので、10,000,000 にした。Cloudflare Pages の 1 ファイル 25 MiB の上限よりずっと小さい。
# 疾走版の ROM が 2 面の山場の絵で 1 MiB になり (BOXP-1318)、/action-rush-b/ (1 MiB の ROM) も足すと約 10.9 MB になるので、16,000,000 にした。
size=$(du -sb "$out" | cut -f1)
[ "$size" -lt 16000000 ] || {
  echo "the bundle is unexpectedly large ($size bytes)" >&2
  exit 1
}

echo "bundle rev $rev, ROM sha256 $got, action ROM sha256 ${action_sha256:-none}, action-next ROM sha256 ${next_sha256:-none}, action-trial ROM sha256 ${trial_sha256:-none}, action-gpt ROM sha256 ${gpt_sha256:-none}, turret ROM sha256 ${turret_sha256:-none}, action-stage2 ROM sha256 ${stage2_sha256:-none}, action-rush ROM sha256 ${rush_sha256:-none}, action-rush-b ROM sha256 ${rush_b_sha256:-none}, action-sprite ROM sha256 ${sprite_sha256:-none}, action-sprite-c ROM sha256 ${sprite_c_sha256:-none}, $size bytes"
{
  echo "ready=true"
  echo "rev=$rev"
  echo "rom_sha256=$got"
  echo "action_rom_sha256=${action_sha256:-none}"
  echo "next_rom_sha256=${next_sha256:-none}"
  echo "trial_rom_sha256=${trial_sha256:-none}"
  echo "gpt_rom_sha256=${gpt_sha256:-none}"
  echo "turret_rom_sha256=${turret_sha256:-none}"
  echo "stage2_rom_sha256=${stage2_sha256:-none}"
  echo "rush_rom_sha256=${rush_sha256:-none}"
  echo "rush_b_rom_sha256=${rush_b_sha256:-none}"
  echo "sprite_rom_sha256=${sprite_sha256:-none}"
  echo "sprite_c_rom_sha256=${sprite_c_sha256:-none}"
} >>"$output"
