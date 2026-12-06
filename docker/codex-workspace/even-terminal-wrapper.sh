#!/usr/bin/env bash
# BOXP-1071: /usr/bin/even-terminal in the image. Every invocation uses
# ~/.even-terminal/config.v2.json unless the caller names a --config itself.
# Spec: vault Projects/codex-workspace-even-terminal-config/spec.md
#
# even-terminal 0.20 defaults to ~/.even-terminal/config.json and migrates a
# version 1 file there in place (and writes config.json.v1.bak and a token
# file next to it). That file has to stay version 1 so that a revert to
# 0.10.5, which refuses version 2, still starts. The server start passes
# --config itself; this wrapper covers the commands an operator types, such as
# `even-terminal config` or `even-terminal config port 3456`.
#
# --config is a global option in 0.20 (start and config read it with
# optsWithGlobals). A caller's own --config does not override a global one
# put in front of it, so nothing is added when the caller gives one; but a
# caller --config naming the legacy config.json is refused.
# `_claude-hook` is dispatched before option parsing and is passed as is.
set -euo pipefail

real="${EVEN_TERMINAL_REAL:-/usr/lib/node_modules/@evenrealities/even-terminal/dist/main.js}"

if [[ "${1:-}" == "_claude-hook" ]]; then
  exec "${real}" "$@"
fi

# Without HOME, Node (os.homedir) falls back to the passwd home, so use the
# same one; if that is unknown too, do not start (the real binary would pick a
# home on its own and could migrate the old config.json there).
home="${HOME:-}"
if [[ -z "${home}" ]]; then
  home="$(getent passwd "$(id -u)" 2>/dev/null | cut -d: -f6 || true)"
fi
if [[ -z "${home}" ]]; then
  echo "even-terminal: cannot determine the home directory (HOME unset and no passwd entry)" >&2
  exit 1
fi
legacy="${home}/.even-terminal/config.json"

# Same resolution as even-terminal's resolveUserPath: ~ or ~/... is the home,
# anything else is relative to the working directory.
is_legacy() {
  local path="$1"
  # shellcheck disable=SC2088 # matching the literal ~ the caller typed
  if [[ "${path}" == "~" || "${path}" == "~/"* ]]; then
    path="${home}${path:1}"
  fi
  [[ "${path}" -ef "${legacy}" ]] && return 0
  [[ "$(realpath -m -- "${path}")" == "$(realpath -m -- "${legacy}")" ]]
}

caller_config=0
args=("$@")
for ((i = 0; i < ${#args[@]}; i++)); do
  arg="${args[i]}"
  value=""
  if [[ "${arg}" == "--config" ]]; then
    caller_config=1
    if ((i + 1 < ${#args[@]})); then
      value="${args[i + 1]}"
    fi
  elif [[ "${arg}" == --config=* ]]; then
    caller_config=1
    value="${arg#--config=}"
  else
    continue
  fi
  if [[ -n "${value}" ]] && is_legacy "${value}"; then
    echo "even-terminal: refusing --config ${legacy}: it is the 0.10 config kept for a revert; use ${home}/.even-terminal/config.v2.json" >&2
    exit 1
  fi
done
if ((caller_config)); then
  exec "${real}" "$@"
fi
exec "${real}" --config "${home}/.even-terminal/config.v2.json" "$@"
