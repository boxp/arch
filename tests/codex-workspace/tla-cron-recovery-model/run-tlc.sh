#!/usr/bin/env bash
# BOXP-1228: CronRecovery.tla を、実装の版と意図的に壊した版ごと・性質ごとに TLC にかけ、
# 結果 (ok / violated) を expected.tsv と比べる。CI の必須 check ではない。
#
# 使い方:
#   ../tla-lock-model/run-tlc.sh --fetch DIR   # tla2tools.jar v1.8.0 の取得 (sha256 確認つき)
#   JAVA=/path/to/java TLA2TOOLS_JAR=DIR/tla2tools.jar ./run-tlc.sh [small|large]
#   TLC_JOBS=4 で並列数を変える
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

JAR_SHA256="b6cd3c359d6b9f5ee8af6699fb8e0e87606cbbff644954fbe79fd8f4b68da6f7"
size="${1:-small}"
case "${size}" in
  small) bounds="MaxTicks = 2 MaxManual = 1 MaxCrashes = 2" ;;
  large) bounds="MaxTicks = 3 MaxManual = 2 MaxCrashes = 3" ;;
  *)
    echo "unknown size: ${size}" >&2
    exit 2
    ;;
esac

export JAVA="${JAVA:-java}"
: "${TLA2TOOLS_JAR:?set TLA2TOOLS_JAR}"
export TLA2TOOLS_JAR bounds
echo "${JAR_SHA256}  ${TLA2TOOLS_JAR}" | sha256sum -c --quiet - || {
  echo "tla2tools.jar sha256 mismatch" >&2
  exit 2
}

out="${TLC_OUT:-$(mktemp -d)}"
mkdir -p "${out}/tmp"
export out

check() {
  local name="$1" p="$2" lock="$3" mark="$4" newest="$5" again="$6" kind=INVARIANT result states
  [[ "${p}" == EventuallyRecorded ]] && kind=PROPERTY
  local cfg="${out}/${name}.${p}.cfg" log="${out}/${name}.${p}.out"
  cat >"${cfg}" <<CFG
SPECIFICATION Spec
CONSTANTS
  ${bounds}
  UseLock = ${lock}
  MarkFirst = ${mark}
  NewestOnly = ${newest}
  RetryOfRetry = ${again}
INVARIANT TypeOK
${kind} ${p}
CHECK_DEADLOCK FALSE
CFG
  "${JAVA}" -XX:+UseSerialGC -Xmx1g -Djava.io.tmpdir="${out}/tmp" -cp "${TLA2TOOLS_JAR}" tlc2.TLC -noGenerateSpecTE \
    -workers 1 -metadir "${out}/meta/${name}.${p}" -config "${cfg}" CronRecovery.tla >"${log}" 2>&1 || true
  states="$(sed -n 's/.* \([0-9]*\) distinct states found.*/\1/p' "${log}" | tail -n 1)"
  if grep -q 'Model checking completed. No error has been found.' "${log}"; then
    result=ok
  elif grep -Eq "(Invariant ${p} is violated|Temporal properties were violated|Temporal property ${p} was violated)" "${log}"; then
    result=violated
  else
    result=error
  fi
  printf '%s\t%s\t%s\tdistinct=%s\n' "${name}" "${p}" "${result}" "${states:-?}" >"${out}/${name}.${p}.result"
}
export -f check

# 版: 名前 UseLock MarkFirst NewestOnly RetryOfRetry
while read -r variant; do
  for p in NoOverlap AtMostOneRerun NoFalseInterrupt EventuallyRecorded; do
    read -r name flags <<<"${variant}"
    echo "${name} ${p} ${flags}"
  done
done <<'EOV' | xargs -P "${TLC_JOBS:-2}" -L 1 bash -c 'check "$@"' _
impl TRUE TRUE TRUE FALSE
bad-no-lock FALSE TRUE TRUE FALSE
bad-start-first TRUE FALSE TRUE FALSE
bad-start-first-any TRUE FALSE FALSE FALSE
bad-retry-of-retry TRUE TRUE TRUE TRUE
EOV

actual="${out}/actual-${size}.tsv"
while IFS=$'\t' read -r name p _; do cat "${out}/${name}.${p}.result"; done <expected.tsv | tee "${actual}"
if diff <(cut -f1-3 expected.tsv) <(cut -f1-3 "${actual}"); then
  echo "all ${size} results match expected.tsv (logs: ${out})"
else
  echo "results differ from expected.tsv (logs: ${out})" >&2
  exit 1
fi
