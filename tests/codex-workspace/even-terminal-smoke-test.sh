#!/usr/bin/env bash
set -euo pipefail

# Starts a built codex-workspace image the way the Pod does (no TTY, empty
# HOME, fixed token) and checks that even-terminal comes up and answers on the
# container's eth0 address. The network uses a non-RFC1918 subnet on purpose:
# Pod IPs are outside the private ranges, where even-terminal >= 0.10 would
# otherwise listen on 127.0.0.1 only.

IMAGE="${1:-}"
SUBNET="${EVEN_TERMINAL_SMOKE_SUBNET:-203.0.113.0/24}"
TIMEOUT_SECONDS="${EVEN_TERMINAL_SMOKE_TIMEOUT_SECONDS:-90}"
PORT=3456
API_PATH=/api/providers

if [[ -z "${IMAGE}" ]]; then
  echo "usage: $0 <image>" >&2
  exit 2
fi

suffix="$$-${RANDOM}"
network="codex-workspace-smoke-${suffix}"
container="codex-workspace-smoke-${suffix}"
token="smoke-$(head -c 16 /dev/urandom | od -An -tx1 | tr -d ' \n')"

cleanup() {
  docker rm -f "${container}" >/dev/null 2>&1 || true
  docker network rm "${network}" >/dev/null 2>&1 || true
}
trap cleanup EXIT

fail() {
  echo "error: $*" >&2
  echo "--- container logs ---" >&2
  docker logs "${container}" 2>&1 | tail -n 100 >&2 || true
  exit 1
}

container_running() {
  [[ "$(docker inspect -f '{{.State.Running}}' "${container}" 2>/dev/null)" == "true" ]]
}

# Prints the HTTP status of GET <url> from inside the container (000 when the
# connection fails). Extra arguments are passed to curl.
http_status() {
  local url="$1"
  shift
  docker exec "${container}" \
    curl -s -o /dev/null -w '%{http_code}' --max-time 5 "$@" "${url}" || true
}

docker network create --subnet "${SUBNET}" "${network}" >/dev/null
docker run -d --name "${container}" --network "${network}" \
  -e EVEN_TERMINAL_TOKEN="${token}" \
  "${IMAGE}" >/dev/null

address="$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "${container}")"
[[ -n "${address}" ]] || fail "container has no IPv4 address"
base_url="http://${address}:${PORT}"

# even-terminal 0.20 dropped /api/metrics (it answers 404 even with the
# token); /api/providers is the authenticated endpoint the Even App reads first
# (BOXP-1071). Waits until it refuses a request without the token.
wait_for_auth() {
  local deadline=$((SECONDS + TIMEOUT_SECONDS)) status=000
  while ((SECONDS < deadline)); do
    container_running || fail "container exited before even-terminal answered (exit code $(docker inspect -f '{{.State.ExitCode}}' "${container}"))"
    status="$(http_status "${base_url}${API_PATH}")"
    if [[ "${status}" == "401" ]]; then
      return 0
    fi
    sleep 2
  done
  fail "expected 401 without token on ${base_url}${API_PATH}, got ${status}"
}

expect_status() {
  local expected="$1" bearer="$2" what="$3" status
  status="$(http_status "${base_url}${API_PATH}" -H "Authorization: Bearer ${bearer}")"
  [[ "${status}" == "${expected}" ]] || fail "expected ${expected} with ${what} on ${base_url}${API_PATH}, got ${status}"
}

# BOXP-1071: even-terminal 0.20 runs with its own config.v2.json (version 2,
# no token), the token from the environment is not written to disk, and 0.20
# makes no migration backup (spec: Projects/codex-workspace-even-terminal-config).
dir=/home/boxp/.even-terminal
check_config_files() {
  local stage="$1" config_stat config
  config_stat="$(docker exec "${container}" stat -c '%U:%G %a' "${dir}/config.v2.json")"
  [[ "${config_stat}" == "boxp:boxp 600" ]] || fail "${stage}: unexpected config.v2.json owner/mode: ${config_stat}"
  config="$(docker exec "${container}" cat "${dir}/config.v2.json")"
  jq -e '.version == 2 and (has("token") | not)' <<<"${config}" >/dev/null ||
    fail "${stage}: config.v2.json is not version 2 without a token"
  local leftover
  for leftover in token config.v2.json.token config.json.v1.bak; do
    if docker exec "${container}" test -e "${dir}/${leftover}"; then
      fail "${stage}: ${dir}/${leftover} exists"
    fi
  done
}

wait_for_auth
expect_status 200 "${token}" "the token"
check_config_files "fresh start"

sleep 5
container_running || fail "container exited after even-terminal started"

# BOXP-1014: the container log goes to the shared Loki, so it must not carry
# the token (full, its first 8 / last 4 characters, or in the URL) nor the QR
# code of the connection URL. The banner itself must still be there.
logs="$(docker logs "${container}" 2>&1)"
grep -q "Full token: <redacted>" <<<"${logs}" || fail "start banner with the redacted token not found in the container log"
if grep -qF -e "${token}" -e "${token:0:8}" -e "${token: -4}" <<<"${logs}"; then
  echo "error: the container log contains the even-terminal token" >&2
  exit 1
fi
if LC_ALL=C grep -qE '^[[:space:]]*(▀|▄|█)((▀|▄|█)|[[:space:]])*$' <<<"${logs}"; then
  echo "error: the container log contains a QR code line" >&2
  exit 1
fi

# BOXP-1071: a 0.10-era config.json (version 1, inline token) left on the home
# volume stays byte for byte as it is (a revert to 0.10.5 needs it), is not
# used by 0.20: its old token is refused while the environment token works.
old_token="old-$(head -c 16 /dev/urandom | od -An -tx1 | tr -d ' \n')"
docker exec -u boxp -e OLD_TOKEN="${old_token}" "${container}" bash -c '
  umask 077
  jq -n --arg t "${OLD_TOKEN}" "{version: 1, token: \$t, provider: \"codex\", cwd: \"/home/boxp\", network: {mode: \"interface\", name: \"eth0\"}, port: 3456}" \
    >/home/boxp/.even-terminal/config.json'
legacy_sum="$(docker exec "${container}" sha256sum "${dir}/config.json")"
docker restart "${container}" >/dev/null
address="$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "${container}")"
base_url="http://${address}:${PORT}"
wait_for_auth
expect_status 200 "${token}" "the token after restart with a legacy config"
expect_status 401 "${old_token}" "the legacy inline token"
check_config_files "restart with a legacy config"
[[ "$(docker exec "${container}" sha256sum "${dir}/config.json")" == "${legacy_sum}" ]] ||
  fail "the legacy config.json changed"
if grep -qF -e "${old_token}" -e "${token}" < <(docker logs "${container}" 2>&1); then
  echo "error: the container log contains an even-terminal token after restart" >&2
  exit 1
fi

# BOXP-1071: an operator's `even-terminal config` (show or set) works on
# config.v2.json too. Run without the wrapper, 0.20 would migrate config.json
# in place to version 2, which 0.10.5 refuses after a revert.
docker exec -u boxp -e HOME=/home/boxp "${container}" even-terminal config port "${PORT}" >/dev/null ||
  fail "even-terminal config port failed"
docker exec -u boxp -e HOME=/home/boxp "${container}" timeout 10 even-terminal config </dev/null >/dev/null 2>&1 || true
# Without HOME the wrapper uses the passwd home, as Node does.
docker exec -u boxp "${container}" env -u HOME timeout 10 even-terminal config </dev/null >/dev/null 2>&1 || true
# A caller --config naming the legacy config.json is refused (0.20 would
# migrate it); the 0.10-era habit `--config ~/.even-terminal/config.json`.
if docker exec -u boxp -e HOME=/home/boxp "${container}" timeout 10 even-terminal config --config "${dir}/config.json" </dev/null >/dev/null 2>&1; then
  fail "even-terminal config --config <legacy config.json> was not refused"
fi
[[ "$(docker exec "${container}" sha256sum "${dir}/config.json")" == "${legacy_sum}" ]] ||
  fail "the legacy config.json changed after even-terminal config"
check_config_files "after even-terminal config"
[[ "$(docker exec "${container}" jq .port "${dir}/config.v2.json")" == "${PORT}" ]] ||
  fail "even-terminal config port did not update config.v2.json"

echo "ok: even-terminal answers on ${base_url} ($(docker exec "${container}" even-terminal --version))"
