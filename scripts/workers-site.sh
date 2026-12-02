#!/usr/bin/env bash
# BOXP-876: Workers Static Assets のサイト（Worker と zone route）の記録・照合・戻し・非公開の読み返し。
#
#   workers-site.sh record SCRIPT
#     配信中（最新 deployment で 100%）の version を GITHUB_OUTPUT の previous_version に書く。
#     Worker がまだ無い初回は空にする。
#   workers-site.sh verify SCRIPT URL DIST PREVIOUS_VERSION [ROUTE_PATTERN...]
#     URL の HTML が DIST/index.html と一致するまで待つ。一致しなければ戻して失敗する:
#     PREVIOUS_VERSION があればその version を 100% に戻す。無い（初回）なら、この Worker を指す
#     ROUTE_PATTERN の route を消し、hostname を元の配信先（Pages）へ返す。
#   workers-site.sh fallback SCRIPT ROUTE_PATTERN...
#     この Worker を指す ROUTE_PATTERN の route を消す（Pages への切り戻し）。
#   workers-site.sh private SCRIPT [ROUTE_PATTERN...]
#     workers.dev と preview URL が無効で、各 ROUTE_PATTERN がこの Worker を指すことを読み返す。
#   workers-site.sh rollback SCRIPT VERSION
#     VERSION（この Worker の version id）を 100% で配信する（手動の戻し）。
#   workers-site.sh served SCRIPT URL...
#     各 URL の応答に Pages の既定ヘッダー access-control-allow-origin が無いこと（= Worker が応答）を確かめる。
#
# CLOUDFLARE_API_TOKEN と CLOUDFLARE_ACCOUNT_ID を環境変数で受け取る。zone は ZONE_NAME（既定 b0xp.io）。
set -euo pipefail

: "${CLOUDFLARE_API_TOKEN:?CLOUDFLARE_API_TOKEN is required}"
: "${CLOUDFLARE_ACCOUNT_ID:?CLOUDFLARE_ACCOUNT_ID is required}"
base=https://api.cloudflare.com/client/v4
zone_name=${ZONE_NAME:-b0xp.io}

# api METHOD PATH [JSON_BODY]: prints the whole response; fails unless success is true.
api_raw() {
  local args=(-sS -m 30 -X "$1" -H "Authorization: Bearer ${CLOUDFLARE_API_TOKEN}")
  [ -z "${3:-}" ] || args+=(-H 'Content-Type: application/json' -d "$3")
  curl "${args[@]}" "${base}/$2" || true
}
api() {
  local out
  out=$(api_raw "$@")
  if [ "$(jq -r '.success' <<<"$out" 2>/dev/null)" != true ]; then
    echo "Cloudflare API error ($1 $2): $(jq -c '[.errors[]?|{code,message}]' <<<"$out" 2>/dev/null || echo "$out")" >&2
    return 1
  fi
  printf '%s' "$out"
}

summary() { [ -z "${GITHUB_STEP_SUMMARY:-}" ] || printf '%s\n' "$@" >>"$GITHUB_STEP_SUMMARY"; }
script_path() { echo "accounts/${CLOUDFLARE_ACCOUNT_ID}/workers/scripts/$1"; }

zone_routes() {
  local zone
  zone=$(api GET "zones?name=${zone_name}" | jq -r '.result[0].id // empty')
  [ -n "$zone" ] || {
    echo "zone ${zone_name} not found" >&2
    return 1
  }
  echo "$zone"
  api GET "zones/${zone}/workers/routes" | jq -c '.result'
}

# remove_routes SCRIPT PATTERN...: deletes the listed routes that point at SCRIPT.
remove_routes() {
  local script=$1 lines zone routes pattern id failed=0
  shift
  lines=$(zone_routes) || return 1
  zone=$(head -n 1 <<<"$lines")
  routes=$(tail -n +2 <<<"$lines")
  for pattern in "$@"; do
    id=$(jq -r --arg p "$pattern" --arg s "$script" '.[]|select(.pattern==$p and .script==$s)|.id' <<<"$routes")
    if [ -z "$id" ]; then
      echo "no route ${pattern} -> ${script}" >&2
      failed=1
      continue
    fi
    if ! api DELETE "zones/${zone}/workers/routes/${id}" >/dev/null; then
      echo "FAILED to remove route ${pattern} -> ${script}; the hostname may still be served by the Worker" >&2
      summary "## Route removal FAILED" "\`${pattern}\` may still point at \`${script}\`"
      failed=1
      continue
    fi
    echo "removed route ${pattern} -> ${script}; the hostname is served by its previous origin again" >&2
    summary "## Route removed" "\`${pattern}\` no longer points at \`${script}\`"
  done
  return "$failed"
}

cmd=${1:?usage: workers-site.sh record|verify|fallback|private|rollback|served SCRIPT ...}
script=${2:?script}
shift 2

case "$cmd" in
  record)
    out=$(api_raw GET "$(script_path "$script")/deployments")
    if [ "$(jq -r '.success' <<<"$out" 2>/dev/null)" = true ]; then
      current=$(jq -c '.result.deployments | sort_by(.created_on) | last // empty' <<<"$out")
      previous=""
      if [ -n "$current" ]; then
        previous=$(jq -r 'if (.versions|length)==1 and .versions[0].percentage==100 then .versions[0].version_id else "SPLIT" end' <<<"$current")
        if [ "$previous" = SPLIT ]; then
          echo "deployment of ${script} is split between versions: $current" >&2
          exit 1
        fi
      fi
      echo "serving version of ${script}: ${previous:-none}"
    elif jq -e '[.errors[]?.code] | index(10007)' <<<"$out" >/dev/null 2>&1; then
      previous=""
      echo "${script} does not exist yet; first deploy"
    else
      echo "Cloudflare API error (deployments of ${script}): $(jq -c '.errors' <<<"$out" 2>/dev/null || echo "$out")" >&2
      exit 1
    fi
    summary "## ${script} before deploy" "serving version: \`${previous:-none (first deploy)}\`"
    echo "previous_version=${previous}" >>"${GITHUB_OUTPUT:-/dev/stdout}"
    ;;
  verify)
    url=${1:?url} dist=${2:?dist} previous=${3:-}
    shift 3 || shift $#
    want=$(sha256sum "${dist}/index.html" | cut -d' ' -f1)
    got=""
    for _ in $(seq 1 "${VERIFY_ATTEMPTS:-30}"); do
      got=$(curl -fsSL --max-time 20 -H 'Cache-Control: no-cache' "${url}?v=${GITHUB_SHA:-0}-$RANDOM" | sha256sum | cut -d' ' -f1 || true)
      if [ "$got" = "$want" ]; then
        echo "${url} serves the new build (index.html sha256 ${want})"
        summary "## Verified" "${url} index.html sha256 \`${want}\`"
        exit 0
      fi
      sleep "${VERIFY_INTERVAL:-10}"
    done
    echo "${url} does not serve the new build (want ${want}, got ${got})" >&2
    if [ -n "$previous" ]; then
      body=$(jq -cn --arg v "$previous" '{strategy:"percentage",versions:[{version_id:$v,percentage:100}]}')
      api POST "$(script_path "$script")/deployments" "$body" >/dev/null
      echo "rolled ${script} back to version ${previous}" >&2
      summary "## Rolled back" "verification failed; \`${script}\` serves version \`${previous}\` again"
    elif (($#)); then
      if ! remove_routes "$script" "$@"; then
        echo "falling back to the previous origin FAILED; run the fallback command by hand" >&2
        summary "## Fallback FAILED" "verification failed and the route removal did not complete"
      fi
    else
      echo "no previous version and no route to remove" >&2
    fi
    exit 1
    ;;
  fallback)
    (($#)) || {
      echo "fallback needs at least one route pattern" >&2
      exit 2
    }
    remove_routes "$script" "$@"
    ;;
  rollback)
    version=${1:-}
    [[ "$version" =~ ^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$ ]] || {
      echo "not a version id: '${version}'" >&2
      exit 2
    }
    api GET "$(script_path "$script")/versions/${version}" >/dev/null || {
      echo "version ${version} is not a version of ${script}" >&2
      exit 1
    }
    body=$(jq -cn --arg v "$version" '{strategy:"percentage",versions:[{version_id:$v,percentage:100}]}')
    api POST "$(script_path "$script")/deployments" "$body" >/dev/null
    echo "${script} serves version ${version} at 100%"
    summary "## Rolled back by hand" "\`${script}\` serves version \`${version}\`"
    ;;
  served)
    (($#)) || {
      echo "served needs at least one URL" >&2
      exit 2
    }
    failed=0
    for url in "$@"; do
      if ! headers=$(curl -sS -m 20 -o /dev/null -D - -H 'Cache-Control: no-cache' "$url"); then
        echo "FAIL ${url} did not answer" >&2
        failed=1
      elif grep -qi '^access-control-allow-origin:' <<<"$headers"; then
        echo "FAIL ${url} is still answered by Pages (access-control-allow-origin present)" >&2
        failed=1
      else
        echo "PASS ${url} is answered by ${script} (no Pages default header)"
      fi
    done
    [ "$failed" = 0 ] || summary "## Not served by the Worker" "a URL is still answered by Pages or did not answer"
    exit "$failed"
    ;;
  private)
    failures=0
    check() {
      if [ "$2" = "$3" ]; then echo "PASS $1 ($2)"; else
        echo "FAIL $1 ($2, expected $3)"
        failures=$((failures + 1))
      fi
    }
    flags=$(api GET "$(script_path "$script")/subdomain")
    check "${script}: workers.dev disabled" "$(jq -r '.result.enabled' <<<"$flags")" false
    check "${script}: preview URLs disabled" "$(jq -r '.result.previews_enabled' <<<"$flags")" false
    if (($#)); then
      routes=$(zone_routes | tail -n +2)
      for pattern in "$@"; do
        check "route ${pattern} points at the Worker" \
          "$(jq -r --arg p "$pattern" '[.[]|select(.pattern==$p)|.script]|join(",")' <<<"$routes")" "$script"
      done
    fi
    [ "$failures" = 0 ]
    ;;
  *)
    echo "unknown command: $cmd" >&2
    exit 2
    ;;
esac
