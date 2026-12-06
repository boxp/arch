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

# A caller --config naming the legacy config.json (any spelling) is refused:
# 0.20 would migrate it to version 2 and break a revert to 0.10.5.
legacy="${home}/.even-terminal/config.json"
mkdir -p "${home}/.even-terminal"
printf '{"version":1}\n' >"${legacy}"
ln -s "${legacy}" "${work}/legacy-link.json"
check_refused() {
  local name="$1" dir="$2"
  shift 3
  local got rc=0
  got="$(cd "${dir}" && HOME="${home}" EVEN_TERMINAL_REAL="${fake}" "${wrapper}" "$@" 2>/dev/null)" || rc=$?
  if [[ "${rc}" == 1 && -z "${got}" ]]; then
    echo "ok: ${name}"
  else
    echo "FAIL: ${name}: rc=${rc} got [${got//$'\n'/ }] want rc=1 and no call"
    failures=$((failures + 1))
  fi
}
# shellcheck disable=SC2088 # the literal ~ is what the caller types
check_refused "caller --config ~/ legacy is refused" "${work}" -- config --config '~/.even-terminal/config.json'
check_refused "caller --config= legacy is refused" "${work}" -- --config="${legacy}" config
check_refused "caller relative legacy is refused" "${home}/.even-terminal" -- config --config ./config.json
check_refused "caller symlink to legacy is refused" "${work}" -- config --config "${work}/legacy-link.json"
check_refused "caller //-spelled legacy is refused" "${work}" -- config --config "${home}//.even-terminal/../.even-terminal/config.json"
check "caller config.v2.json is kept as is" $'config\n--config\n'"${v2}" -- config --config "${v2}"

# HOME unset: same home as Node os.homedir() (passwd entry), via a fake getent.
bin="${work}/bin"
mkdir -p "${bin}"
pwhome="${work}/pwhome"
# shellcheck disable=SC2016 # the fake getent expands these itself
printf '#!/usr/bin/env bash\n[[ -n "${FAKE_PW_HOME:-}" ]] || exit 2\nprintf "boxp:x:1000:1000::%%s:/bin/bash\\n" "$FAKE_PW_HOME"\n' >"${bin}/getent"
chmod 0755 "${bin}/getent"
check_nohome() {
  local name="$1" pw="$2" want_rc="$3" expected="$4"
  shift 5
  local got rc=0
  got="$(env -u HOME FAKE_PW_HOME="${pw}" PATH="${bin}:${PATH}" EVEN_TERMINAL_REAL="${fake}" "${wrapper}" "$@" 2>/dev/null)" || rc=$?
  if [[ "${rc}" == "${want_rc}" && "${got}" == "${expected}" ]]; then
    echo "ok: ${name}"
  else
    echo "FAIL: ${name}: rc=${rc} got [${got//$'\n'/ }] want rc=${want_rc} [${expected//$'\n'/ }]"
    failures=$((failures + 1))
  fi
}
check_nohome "HOME unset uses passwd home" "${pwhome}" 0 $'--config\n'"${pwhome}/.even-terminal/config.v2.json"$'\nconfig' -- config
check_nohome "HOME unset without passwd home refuses" "" 1 "" -- config

if ((failures)); then
  echo "${failures} check(s) failed"
  exit 1
fi
echo "all checks passed"
