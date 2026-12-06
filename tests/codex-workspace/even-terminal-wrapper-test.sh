#!/usr/bin/env bash
# BOXP-1071: checks docker/codex-workspace/even-terminal-wrapper.sh against the
# spec examples (vault Projects/codex-workspace-even-terminal-config/spec.md):
# every even-terminal command uses ~/.even-terminal/config.v2.json unless the
# caller names a --config, so 0.20 never migrates the 0.10-era config.json.
# A fake even-terminal records its arguments; expected lines come from the spec.
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"
wrapper="${EVEN_TERMINAL_WRAPPER:-${root}/docker/codex-workspace/even-terminal-wrapper.sh}"
work="$(mktemp -d)"
trap 'rm -rf "${work}"' EXIT
failures=0

fake="${work}/even-terminal"
printf '#!/usr/bin/env bash\nprintf "%%s\\n" "$@"\n' >"${fake}"
chmod 0755 "${fake}"
home="${work}/home"
v2="${home}/.even-terminal/config.v2.json"

# check <name> <expected args, one per line> -- <wrapper args...>
check() {
  local name="$1" expected="$2"
  shift 3
  local got
  got="$(HOME="${home}" EVEN_TERMINAL_REAL="${fake}" "${wrapper}" "$@")" || {
    echo "FAIL: ${name}: wrapper exited $?"
    failures=$((failures + 1))
    return
  }
  if [[ "${got}" == "${expected}" ]]; then
    echo "ok: ${name}"
  else
    echo "FAIL: ${name}: got [${got//$'\n'/ }] want [${expected//$'\n'/ }]"
    failures=$((failures + 1))
  fi
}

check "config show uses config.v2.json" $'--config\n'"${v2}"$'\nconfig' -- config
check "config set uses config.v2.json" $'--config\n'"${v2}"$'\nconfig\nport\n3456' -- config port 3456
check "config --reset uses config.v2.json" $'--config\n'"${v2}"$'\nconfig\n--reset' -- config --reset
check "start uses config.v2.json" $'--config\n'"${v2}"$'\n--port\n3456' -- --port 3456
check "caller --config is kept as is" $'config\n--config\n/tmp/x.json\nport\n1' -- config --config /tmp/x.json port 1
check "caller --config= is kept as is" $'--config=/tmp/x.json\nconfig' -- --config=/tmp/x.json config
check "claude hook is passed as is" $'_claude-hook' -- _claude-hook

if ((failures)); then
  echo "${failures} check(s) failed"
  exit 1
fi
echo "all checks passed"
