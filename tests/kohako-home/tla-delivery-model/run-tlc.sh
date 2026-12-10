#!/usr/bin/env bash
# BOXP-811: HomeDelivery.tla を、実装どおりの版と意図的に壊した版で性質ごとに TLC にかけ、
# 結果 (ok / 違反) を expected.tsv と比べる。CI の必須 check ではない。
#
# 使い方:
#   JAVA=/path/to/java TLA2TOOLS_JAR=/path/to/tla2tools.jar ./run-tlc.sh [small|large]
#   ./run-tlc.sh --fetch DIR      # tla2tools.jar v1.8.0 を DIR に取得 (sha256 を確認)
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

JAR_URL="https://github.com/tlaplus/tlaplus/releases/download/v1.8.0/tla2tools.jar"
JAR_SHA256="28db9aefb82351b746c3d87cfab58a9c82ae704ebcc9ee7544b79e68462d6f1b"

if [[ "${1:-}" == "--fetch" ]]; then
  dir="${2:?usage: run-tlc.sh --fetch DIR}"
  mkdir -p "${dir}"
  curl -fsSL -o "${dir}/tla2tools.jar" "${JAR_URL}"
  echo "${JAR_SHA256}  ${dir}/tla2tools.jar" | sha256sum -c -
  exit 0
fi

size="${1:-small}"
case "${size}" in
  small) consts=("MaxPosts = 3" "MaxManual = 1" "MaxFlaps = 3") ;;
  large) consts=("MaxPosts = 4" "MaxManual = 2" "MaxFlaps = 4") ;;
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

# 版: 名前 NewKeyOnRetry UnsentOnCancel
variants=(
  "impl             FALSE FALSE"
  "bad-new-key      TRUE  FALSE"
  "bad-unsent-claim FALSE TRUE"
)
props=(AtMostOneRun UnsentIsTrue ReplyFromRun NeverDone NeverRecoveredAfterLostAck)

actual="${out}/actual-${size}.tsv"
: >"${actual}"
for v in "${variants[@]}"; do
  read -r name newkey unsent <<<"${v}"
  for p in "${props[@]}"; do
    cfg="${out}/${name}.${p}.cfg"
    {
      echo "SPECIFICATION Spec"
      echo "CONSTANTS"
      for c in "${consts[@]}"; do echo "  ${c}"; done
      echo "  NewKeyOnRetry = ${newkey}"
      echo "  UnsentOnCancel = ${unsent}"
      echo "INVARIANT TypeOK"
      echo "INVARIANT ${p}"
      echo "CHECK_DEADLOCK FALSE"
    } >"${cfg}"
    log="${out}/${name}.${p}.out"
    # shellcheck disable=SC2086 # JAVA は "docker run ... java" のような複数語を許す
    ${JAVA} -XX:+UseParallelGC -Djava.io.tmpdir="${out}/tmp" -cp "${TLA2TOOLS_JAR}" tlc2.TLC -noGenerateSpecTE \
      -workers 1 -metadir "${out}/meta/${name}.${p}" -config "${cfg}" HomeDelivery.tla >"${log}" 2>&1 || true
    states="$(sed -n 's/^\([0-9]*\) states generated.*/\1/p' "${log}" | tail -n 1)"
    if grep -q 'Model checking completed. No error has been found.' "${log}"; then
      result=ok
      detail="states=${states}"
    elif grep -Eq "Invariant ${p} is violated" "${log}"; then
      result=violated
      detail="steps=$(grep -c '^State [0-9]*:' "${log}")"
    else
      result=error
      detail="see ${log}"
    fi
    printf '%s\t%s\t%s\t%s\n' "${name}" "${p}" "${result}" "${detail}" | tee -a "${actual}"
  done
done

if diff <(cut -f1-3 expected.tsv) <(cut -f1-3 "${actual}"); then
  echo "all ${size} results match expected.tsv (logs: ${out})"
else
  echo "results differ from expected.tsv (logs: ${out})" >&2
  exit 1
fi
