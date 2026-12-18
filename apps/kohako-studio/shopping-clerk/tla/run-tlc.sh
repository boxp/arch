#!/usr/bin/env bash
# BOXP-1303: ShoppingCommit.tla を版ごと・性質ごとに TLC にかけ、結果 (ok / violated) を expected.tsv と比べる。
# CI の必須 check ではない（tests/codex-workspace/tla-lock-model/ と同じ扱い）。
#
# 使い方:
#   JAVA=/path/to/java TLA2TOOLS_JAR=/path/to/tla2tools.jar ./run-tlc.sh
#   ./run-tlc.sh --fetch DIR      # tla2tools.jar v1.7.4 を DIR に取得 (sha256 を確認)
# 出力: 1 行 = 版 性質 結果。expected.tsv と違えば終了コード 1。反例は $TLC_OUT/<版>.<性質>.out に残る。
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

# v1.8.0 は作り直され続ける pre-release で sha256 が変わるため、安定版 v1.7.4 に固定する。
JAR_URL="https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar"
JAR_SHA256="936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88"

if [[ "${1:-}" == "--fetch" ]]; then
  dir="${2:?usage: run-tlc.sh --fetch DIR}"
  mkdir -p "${dir}"
  curl -fsSL -o "${dir}/tla2tools.jar" "${JAR_URL}"
  echo "${JAR_SHA256}  ${dir}/tla2tools.jar" | sha256sum -c -
  exit 0
fi

JAVA="${JAVA:-java}"
: "${TLA2TOOLS_JAR:?set TLA2TOOLS_JAR (or run ./run-tlc.sh --fetch DIR)}"
echo "${JAR_SHA256}  ${TLA2TOOLS_JAR}" | sha256sum -c --quiet - || {
  echo "tla2tools.jar sha256 mismatch" >&2
  exit 2
}

out="${TLC_OUT:-$(mktemp -d)}"
mkdir -p "${out}"

# 版: 名前 Serialized Recheck MaxAttempts
variants=(
  "impl                TRUE  TRUE  1"
  "no-lock             FALSE TRUE  1"
  "no-recheck          TRUE  FALSE 1"
  "no-lock-no-recheck  FALSE FALSE 1"
  "firefox-default     TRUE  TRUE  2"
)
properties=(AtMostOneSubmit NoPressAfterStop NoPressExpired NeverPlaced)

actual="${out}/actual.tsv"
: >"${actual}"
for v in "${variants[@]}"; do
  read -r name serialized recheck attempts <<<"${v}"
  for prop in "${properties[@]}"; do
    cfg="${out}/${name}.${prop}.cfg"
    cat >"${cfg}" <<CFG
CONSTANTS
  Serialized = ${serialized}
  Recheck = ${recheck}
  MaxAttempts = ${attempts}
SPECIFICATION Spec
INVARIANT TypeOK
INVARIANT ${prop}
CFG
    log="${out}/${name}.${prop}.out"
    if "${JAVA}" -XX:+UseParallelGC -cp "${TLA2TOOLS_JAR}" tlc2.TLC -deadlock -workers 1 \
      -metadir "${out}/states/${name}.${prop}" -config "${cfg}" ShoppingCommit.tla >"${log}" 2>&1; then
      result=ok
    elif grep -q "Invariant ${prop} is violated" "${log}"; then
      result=violated
    else
      echo "TLC failed for ${name} ${prop} (see ${log})" >&2
      result=error
    fi
    printf '%s\t%s\t%s\n' "${name}" "${prop}" "${result}" | tee -a "${actual}"
  done
done

if diff <(grep -v '^#' expected.tsv) "${actual}"; then
  echo "all results match expected.tsv"
else
  echo "results differ from expected.tsv" >&2
  exit 1
fi
