#!/usr/bin/env bash
# BOXP-950: TaskBoardTransitionRecord.tla を版ごと・性質ごとに TLC にかけ、結果 (ok / violated) を
# expected-<size>.tsv と比べる（書き方は README の「期待値」）。CI の必須 check ではない。
#
# 使い方:
#   JAVA=/path/to/java TLA2TOOLS_JAR=/path/to/tla2tools.jar ./run-tlc.sh [small|large]
#   ./run-tlc.sh --fetch DIR      # tla2tools.jar v1.7.4 を DIR に取得 (sha256 を確認)
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

# v1.8.0 は上流の master build のたびに同じ URL のまま jar が作り直される版なので使わない (BOXP-1496)。
JAR_URL="https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar"
JAR_SHA256="936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88"

if [[ "${1:-}" == "--fetch" ]]; then
  dir="${2:?usage: run-tlc.sh --fetch DIR}"
  mkdir -p "${dir}"
  curl -fsSL -o "${dir}/tla2tools.jar" "${JAR_URL}"
  echo "${JAR_SHA256}  ${dir}/tla2tools.jar" | sha256sum -c -
  exit 0
fi

size="${1:-small}"
case "${size}" in
  small) max_steps=8 ;;
  large) max_steps=10 ;;
  *)
    echo "unknown size: ${size}" >&2
    exit 2
    ;;
esac

JAVA="${JAVA:-java}"
: "${TLA2TOOLS_JAR:?set TLA2TOOLS_JAR (or run ./run-tlc.sh --fetch DIR)}"
echo "${JAR_SHA256}  ${TLA2TOOLS_JAR}" | sha256sum -c --quiet - || {
  echo "tla2tools.jar sha256 mismatch" >&2
  exit 2
}

out="${TLC_OUT:-$(mktemp -d)}"
mkdir -p "${out}/tmp"
variants=(spec spec-t4-nosplit old-drop old-recheck old-doneclear old-project)
props=(NoUnapprovedStart ChainBounded DoneClears CommittedFinal)
actual="${out}/actual-${size}.tsv"
: >"${actual}"
for name in "${variants[@]}"; do
  for p in "${props[@]}"; do
    cfg="${out}/${name}.${p}.cfg"
    kind=INVARIANT
    [[ "${p}" != CommittedFinal ]] || kind=PROPERTY
    {
      echo "SPECIFICATION SpecFormula"
      echo "CONSTANTS"
      echo "  Agents = {\"a\", \"b\"}"
      echo "  Variant = \"${name}\""
      echo "  MaxSteps = ${max_steps}"
      echo "  Limit = 1"
      echo "INVARIANT TypeOK"
      echo "${kind} ${p}"
      echo "CHECK_DEADLOCK FALSE"
    } >"${cfg}"
    log="${out}/${name}.${p}.out"
    "${JAVA}" -XX:+UseParallelGC -Djava.io.tmpdir="${out}/tmp" -cp "${TLA2TOOLS_JAR}" tlc2.TLC \
      -workers "${TLC_WORKERS:-1}" -metadir "${out}/meta/${name}.${p}" -config "${cfg}" TaskBoardTransitionRecord.tla >"${log}" 2>&1 || true
    states="$(sed -n 's/^\([0-9]*\) states generated.*/\1/p' "${log}" | tail -n 1)"
    if grep -q 'Model checking completed. No error has been found.' "${log}"; then
      result=ok
      detail="states=${states}"
    elif grep -Eq "(Invariant|Action property|Temporal properties?) ${p} (is|was) violated|Action property ${p}" "${log}"; then
      result=violated
      detail="steps=$(grep -c '^State [0-9]*:' "${log}")"
    else
      result=error
      detail="see ${log}"
    fi
    printf '%s\t%s\t%s\t%s\n' "${name}" "${p}" "${result}" "${detail}" | tee -a "${actual}"
  done
done

if diff <(cut -f1-3 "expected-${size}.tsv") <(cut -f1-3 "${actual}"); then
  echo "all ${size} results match expected-${size}.tsv (logs: ${out})"
else
  echo "results differ from expected-${size}.tsv (logs: ${out})" >&2
  exit 1
fi
