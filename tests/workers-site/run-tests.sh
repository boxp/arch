#!/usr/bin/env bash
# BOXP-876: tests for scripts/workers-site.sh with a fake curl. Expected results come from
# docs/project_docs/BOXP-876/plan.md (sections 3 and 6), not from the script.
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
subject="$root/scripts/workers-site.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
failures=0

# The fake curl answers from $FAKE/responses: one line per rule, "METHOD URL-GLOB FILE".
# The first matching rule wins. Every call is logged to $FAKE/calls as "METHOD URL [BODY]".
mkdir -p "$work/bin"
cat >"$work/bin/curl" <<'STUB'
#!/usr/bin/env bash
method=GET url="" body=""
while (($#)); do
  case "$1" in
    -X) method=$2; shift ;;
    -d | --data) body=$2; shift ;;
    -H | -m | --max-time | -o | -w | -D) shift ;;
    https://*) url=$1 ;;
  esac
  shift
done
echo "$method ${url%%\?*} $body" >>"$FAKE/calls"
while read -r m glob file; do
  # shellcheck disable=SC2053
  if [ "$m" = "$method" ] && [[ "${url%%\?*}" == $glob ]]; then
    cat "$FAKE/$file"
    exit 0
  fi
done <"$FAKE/responses"
echo "fake curl: no rule for $method $url" >&2
exit 7
STUB
chmod +x "$work/bin/curl"

export PATH="$work/bin:$PATH" CLOUDFLARE_API_TOKEN=token CLOUDFLARE_ACCOUNT_ID=acc
export VERIFY_ATTEMPTS=2 VERIFY_INTERVAL=0
api=https://api.cloudflare.com/client/v4

# Prepares a fresh fake world. Arguments are "METHOD GLOB NAME=JSON-or-text" rules.
setup() {
  export FAKE="$work/case-$1"
  shift
  mkdir -p "$FAKE/dist"
  : >"$FAKE/calls"
  : >"$FAKE/responses"
  echo '<html>new</html>' >"$FAKE/dist/index.html"
  local i=0
  while (($#)); do
    i=$((i + 1))
    printf '%s %s r%d\n' "$1" "$2" "$i" >>"$FAKE/responses"
    printf '%s' "$3" >"$FAKE/r$i"
    shift 3
  done
  export GITHUB_OUTPUT="$FAKE/out"
  : >"$GITHUB_OUTPUT"
}

expect() {
  local label=$1
  shift
  if "$@"; then echo "PASS $label"; else
    echo "FAIL $label"
    failures=$((failures + 1))
  fi
}
called() { grep -qF -- "$1" "$FAKE/calls"; }
not_called() { ! grep -qF -- "$1" "$FAKE/calls"; }
fails() { ! "$@"; }
output_is() { grep -qxF -- "$1" "$GITHUB_OUTPUT"; }

zone='{"success":true,"result":[{"id":"z1"}]}'
deployments='{"success":true,"result":{"deployments":[
  {"id":"d-old","created_on":"2026-11-01T00:00:00Z","versions":[{"version_id":"v-old","percentage":100}]},
  {"id":"d-cur","created_on":"2026-12-01T00:00:00Z","versions":[{"version_id":"v-cur","percentage":100}]}]}}'

# record: an existing Worker gives the version that serves 100% in the newest deployment.
setup record-existing GET "$api/accounts/acc/workers/scripts/site/deployments" "$deployments"
expect "record: existing Worker -> newest 100% version" "$subject" record site
expect "record: writes previous_version=v-cur" output_is previous_version=v-cur

# record: a Worker that does not exist yet (first deploy) gives an empty previous version.
setup record-first GET "$api/accounts/acc/workers/scripts/site/deployments" \
  '{"success":false,"errors":[{"code":10007,"message":"workers.api.error.script_not_found"}],"result":null}'
expect "record: missing Worker succeeds" "$subject" record site
expect "record: writes empty previous_version" output_is previous_version=

# record: any other API refusal stops the deploy.
setup record-refused GET "$api/accounts/acc/workers/scripts/site/deployments" \
  '{"success":false,"errors":[{"code":10000,"message":"Authentication error"}],"result":null}'
expect "record: other API errors fail" fails "$subject" record site

# record: a split deployment is not a state these workflows create, so it is refused.
setup record-split GET "$api/accounts/acc/workers/scripts/site/deployments" \
  '{"success":true,"result":{"deployments":[{"id":"d","created_on":"2026-12-01T00:00:00Z","versions":[{"version_id":"a","percentage":50},{"version_id":"b","percentage":50}]}]}}'
expect "record: split deployment fails" fails "$subject" record site

# verify: the live HTML equals dist/index.html -> success, nothing is rolled back.
setup verify-ok GET 'https://example.test/' '<html>new</html>
'
expect "verify: matching HTML succeeds" "$subject" verify site https://example.test/ "$FAKE/dist" v-cur 'example.test/*'
expect "verify: no rollback when matching" not_called POST
expect "verify: no route removal when matching" not_called DELETE

# verify: mismatch with a previous version -> 100% back to it, then fail.
setup verify-rollback GET 'https://example.test/' '<html>old</html>' \
  POST "$api/accounts/acc/workers/scripts/site/deployments" '{"success":true,"result":{"id":"d-new"}}'
expect "verify: mismatch fails" fails "$subject" verify site https://example.test/ "$FAKE/dist" v-cur 'example.test/*'
expect "verify: rolls back to the previous version at 100%" \
  called "POST $api/accounts/acc/workers/scripts/site/deployments {\"strategy\":\"percentage\",\"versions\":[{\"version_id\":\"v-cur\",\"percentage\":100}]}"
expect "verify: keeps routes when a previous version exists" not_called DELETE

# verify: mismatch on the first deploy -> remove only this Worker's listed routes (back to Pages), then fail.
setup verify-first GET 'https://example.test/' '<html>old</html>' \
  GET "$api/zones" "$zone" \
  GET "$api/zones/z1/workers/routes" '{"success":true,"result":[
    {"id":"r1","pattern":"example.test/*","script":"site"},
    {"id":"r2","pattern":"www.example.test/*","script":"site"},
    {"id":"r3","pattern":"other.example.test/*","script":"site"},
    {"id":"r4","pattern":"example.test/api/*","script":"other"}]}' \
  DELETE "$api/zones/z1/workers/routes/*" '{"success":true,"result":{}}'
expect "verify: first deploy mismatch fails" \
  fails "$subject" verify site https://example.test/ "$FAKE/dist" "" 'example.test/*' 'www.example.test/*'
expect "verify: removes route r1" called "DELETE $api/zones/z1/workers/routes/r1"
expect "verify: removes route r2" called "DELETE $api/zones/z1/workers/routes/r2"
expect "verify: keeps an unlisted route" not_called "routes/r3"
expect "verify: keeps another Worker's route" not_called "routes/r4"
expect "verify: no version rollback on first deploy" not_called POST

# verify / fallback: a refused route DELETE is reported as a failure, not as "removed".
setup delete-refused GET 'https://example.test/' '<html>old</html>' \
  GET "$api/zones" "$zone" \
  GET "$api/zones/z1/workers/routes" '{"success":true,"result":[{"id":"r1","pattern":"example.test/*","script":"site"}]}' \
  DELETE "$api/zones/z1/workers/routes/*" '{"success":false,"errors":[{"code":10000,"message":"Authentication error"}]}'
"$subject" verify site https://example.test/ "$FAKE/dist" "" 'example.test/*' 2>"$FAKE/err" || true
expect "verify: refused DELETE is reported as FAILED" grep -q 'FAILED to remove route example.test/\*' "$FAKE/err"
expect "verify: refused DELETE is not reported as removed" fails grep -q '^removed route' "$FAKE/err"
expect "verify: refused DELETE tells to fall back by hand" grep -q 'Fallback\|fallback command by hand' "$FAKE/err"
expect "fallback: refused DELETE fails" fails "$subject" fallback site 'example.test/*'

# fallback: removes the listed routes of this Worker so the hostname goes back to Pages.
setup fallback GET "$api/zones" "$zone" \
  GET "$api/zones/z1/workers/routes" '{"success":true,"result":[{"id":"r1","pattern":"example.test/*","script":"site"}]}' \
  DELETE "$api/zones/z1/workers/routes/*" '{"success":true,"result":{}}'
expect "fallback: succeeds" "$subject" fallback site 'example.test/*'
expect "fallback: removes the route" called "DELETE $api/zones/z1/workers/routes/r1"

# fallback: a listed route that is missing or points elsewhere is reported as a failure.
setup fallback-missing GET "$api/zones" "$zone" \
  GET "$api/zones/z1/workers/routes" '{"success":true,"result":[{"id":"r4","pattern":"example.test/*","script":"other"}]}'
expect "fallback: route of another Worker fails" fails "$subject" fallback site 'example.test/*'
expect "fallback: does not delete another Worker's route" not_called DELETE

# private: workers.dev and preview URLs off, every listed route points at the Worker.
routes_ok='{"success":true,"result":[{"id":"r1","pattern":"stage.example.test/*","script":"site"}]}'
setup private-ok GET "$api/accounts/acc/workers/scripts/site/subdomain" '{"success":true,"result":{"enabled":false,"previews_enabled":false}}' \
  GET "$api/zones" "$zone" GET "$api/zones/z1/workers/routes" "$routes_ok"
expect "private: closed Worker passes" "$subject" private site 'stage.example.test/*'

setup private-open GET "$api/accounts/acc/workers/scripts/site/subdomain" '{"success":true,"result":{"enabled":true,"previews_enabled":false}}' \
  GET "$api/zones" "$zone" GET "$api/zones/z1/workers/routes" "$routes_ok"
expect "private: workers.dev enabled fails" fails "$subject" private site 'stage.example.test/*'

setup private-preview GET "$api/accounts/acc/workers/scripts/site/subdomain" '{"success":true,"result":{"enabled":false,"previews_enabled":true}}' \
  GET "$api/zones" "$zone" GET "$api/zones/z1/workers/routes" "$routes_ok"
expect "private: preview URLs enabled fails" fails "$subject" private site 'stage.example.test/*'

setup private-noroute GET "$api/accounts/acc/workers/scripts/site/subdomain" '{"success":true,"result":{"enabled":false,"previews_enabled":false}}' \
  GET "$api/zones" "$zone" GET "$api/zones/z1/workers/routes" '{"success":true,"result":[]}'
expect "private: missing route fails" fails "$subject" private site 'stage.example.test/*'

# rollback: an operator restores a known earlier version of this Worker at 100%.
v1=0d5e0f6a-1111-4222-8333-944455556666
setup rollback-ok GET "$api/accounts/acc/workers/scripts/site/versions/$v1" "{\"success\":true,\"result\":{\"id\":\"$v1\"}}" \
  POST "$api/accounts/acc/workers/scripts/site/deployments" '{"success":true,"result":{"id":"d-new"}}'
expect "rollback: known version succeeds" "$subject" rollback site "$v1"
expect "rollback: deploys that version at 100%" \
  called "POST $api/accounts/acc/workers/scripts/site/deployments {\"strategy\":\"percentage\",\"versions\":[{\"version_id\":\"$v1\",\"percentage\":100}]}"

setup rollback-bad-id POST "$api/accounts/acc/workers/scripts/site/deployments" '{"success":true,"result":{}}'
expect "rollback: a value that is not a version id fails" fails "$subject" rollback site 'v1; rm -rf /'
expect "rollback: empty version id fails" fails "$subject" rollback site ''
expect "rollback: nothing deployed for a bad id" not_called POST

setup rollback-unknown GET "$api/accounts/acc/workers/scripts/site/versions/*" \
  '{"success":false,"errors":[{"code":10007,"message":"version not found"}]}' \
  POST "$api/accounts/acc/workers/scripts/site/deployments" '{"success":true,"result":{}}'
expect "rollback: a version of another Worker or none fails" fails "$subject" rollback site "$v1"
expect "rollback: nothing deployed for an unknown version" not_called POST

# served: Pages adds access-control-allow-origin to every response and Workers Static Assets
# does not, so its presence means the hostname is still answered by Pages.
worker_headers=$'HTTP/2 200\r\ncontent-type: text/html; charset=utf-8\r\nx-content-type-options: nosniff\r\n\r\n'
pages_headers=$'HTTP/2 200\r\ncontent-type: text/html; charset=utf-8\r\nAccess-Control-Allow-Origin: *\r\n\r\n'
setup served-ok GET 'https://example.test/' "$worker_headers" GET 'https://www.example.test/' "$worker_headers"
expect "served: Worker answers on every URL" "$subject" served site https://example.test/ https://www.example.test/
setup served-pages GET 'https://example.test/' "$worker_headers" GET 'https://www.example.test/' "$pages_headers"
expect "served: one URL still on Pages fails" fails "$subject" served site https://example.test/ https://www.example.test/
setup served-down GET 'https://example.test/' "$worker_headers"
expect "served: an unreachable URL fails" fails "$subject" served site https://example.test/ https://www.example.test/

echo "failures: $failures"
[ "$failures" = 0 ]
