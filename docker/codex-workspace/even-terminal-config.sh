#!/usr/bin/env bash
# BOXP-1071: prepare the even-terminal 0.20.x configuration before it starts.
# Spec: vault Projects/codex-workspace-even-terminal-config/spec.md
#
# even-terminal 0.20 runs with its own file, config.v2.json (--config), and
# keeps the pairing token out of it (in config.v2.json.token when needed).
# The 0.10-era config.json (version 1, token inline) is never changed or
# removed, and even-terminal 0.20 never reads it: 0.10.5 refuses a version 2
# file, so leaving it alone keeps a revert to 0.10.5 working, and 0.20 makes
# no migration backup of it (config.json.v1.bak, token inline) either.
#   - config.v2.json missing -> write a version 2 config without a token; only
#     when no token comes from the environment, carry the legacy inline token
#     over to config.v2.json.token so the phone pairing stays the same
#   - config.v2.json present -> leave it alone
# EVEN_TERMINAL_TOKEN_GIVEN=1 says a token comes from the environment. That
# token is not passed to this script and never written to disk: the entrypoint
# passes it with --token, and then even-terminal neither reads nor creates the
# token file.
#
# usage: EVEN_TERMINAL_TOKEN_GIVEN=0|1 even-terminal-config <dir> <provider> <cwd> <interface> <port>
set -euo pipefail

if (($# != 5)); then
  echo "usage: $0 <config dir> <provider> <cwd> <interface> <port>" >&2
  exit 2
fi
config_dir="$1"
provider="$2"
cwd="$3"
interface="$4"
port="$5"
config="${config_dir}/config.v2.json"
token_file="${config}.token"
legacy="${config_dir}/config.json"
umask 077

temporaries=()
cleanup() {
  if ((${#temporaries[@]})); then
    rm -f "${temporaries[@]}"
  fi
}
trap cleanup EXIT

# Sets tmp to a new temporary file that is removed on exit. Not called in a
# command substitution: the subshell would lose the cleanup entry.
new_temporary() {
  tmp="$(mktemp "${config_dir}/.even-terminal-config.XXXXXX")"
  temporaries+=("${tmp}")
}

# Publishes <tmp> as <target> with link(2): atomic, and it fails if <target>
# appeared meanwhile, so a file created by someone else is never replaced.
publish() {
  if ! ln -T "$1" "$2" 2>/dev/null && [[ ! -e "$2" ]]; then
    echo "even-terminal-config: failed to create $2" >&2
    exit 1
  fi
}

if [[ -e "${config}" || -L "${config}" ]]; then
  exit 0
fi

legacy_filter='type == "object" and .version == 1
  and (.token | type) == "string" and (.token | test("\\S"))'
if [[ "${EVEN_TERMINAL_TOKEN_GIVEN:-0}" != 1 && ! -e "${token_file}" && ! -L "${token_file}" ]] &&
  [[ -f "${legacy}" && ! -L "${legacy}" ]] &&
  jq -e "${legacy_filter}" "${legacy}" >/dev/null 2>&1; then
  new_temporary
  tmp_token="${tmp}"
  # Trimmed like even-terminal does; the value goes file to file, never
  # through arguments or output.
  jq -r '.token | gsub("^\\s+|\\s+$"; "")' "${legacy}" >"${tmp_token}"
  publish "${tmp_token}" "${token_file}"
fi

new_temporary
tmp_config="${tmp}"
jq -n \
  --arg provider "${provider}" \
  --arg cwd "${cwd}" \
  --arg interface "${interface}" \
  --argjson port "${port}" \
  '{
    version: 2,
    provider: $provider,
    cwd: $cwd,
    network: {mode: "interface", name: $interface},
    port: $port
  }' >"${tmp_config}"
publish "${tmp_config}" "${config}"
