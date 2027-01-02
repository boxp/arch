#!/usr/bin/env bash
# BOXP-1553: ReturnedResult.tla を版ごと・性質ごとに TLC にかけ、expected-<size>.tsv と比べる。必須 CI には載せない。
#   ../tla-lock-model/run-tlc.sh --fetch DIR     # tla2tools.jar v1.7.4（sha256 を確認）
#   JAVA=/path/to/java TLA2TOOLS_JAR=DIR/tla2tools.jar ./run-tlc.sh [small|large]
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

size="${1:-small}"
case "${size}" in
  small) max_crash=2 max_owner=2 ;;
  large) max_crash=4 max_owner=3 ;;
  *)
    echo "unknown size: ${size}" >&2
    exit 2
    ;;
esac
: "${TLA2TOOLS_JAR:?set TLA2TOOLS_JAR (../tla-lock-model/run-tlc.sh --fetch DIR)}"
out="${TLC_OUT:-$(mktemp -d)}"
mkdir -p "${out}/tmp"
actual="${out}/actual-${size}.tsv"
: >"${actual}"
# 版の名前と、外す決まり（Resume Notify CommitFirst CheckRev）
while read -r name resume notify commit check; do
  for p in NoRerun MovedOnce OwnerKept Settles; do
    kind=INVARIANT
    case "${p}" in OwnerKept | Settles) kind=PROPERTY ;; esac
    cfg="${out}/${name}.${p}.cfg"
    {
      echo "SPECIFICATION Spec"
      echo "CONSTANTS MaxCrash = ${max_crash} MaxOwner = ${max_owner}"
      echo "  Resume = ${resume} Notify = ${notify} CommitFirst = ${commit} CheckRev = ${check}"
      echo "INVARIANT TypeOK"
      echo "${kind} ${p}"
      echo "CHECK_DEADLOCK FALSE"
    } >"${cfg}"
    log="${out}/${name}.${p}.out"
    "${JAVA:-java}" -XX:+UseParallelGC -Djava.io.tmpdir="${out}/tmp" -cp "${TLA2TOOLS_JAR}" tlc2.TLC \
      -workers "${TLC_WORKERS:-1}" -metadir "${out}/meta/${name}.${p}" -config "${cfg}" ReturnedResult.tla >"${log}" 2>&1 || true
    if grep -q 'No error has been found' "${log}"; then
      result=ok detail="states=$(sed -n 's/^.* \([0-9]*\) distinct states found.*/\1/p' "${log}" | tail -n 1)"
    elif grep -Eq "Invariant ${p} is violated|Action property ${p}|Temporal properties were violated" "${log}"; then
      result=violated detail="steps=$(grep -c '^State [0-9]*:' "${log}")"
    else
      result=error detail="see ${log}"
    fi
    printf '%s\t%s\t%s\t%s\n' "${name}" "${p}" "${result}" "${detail}" | tee -a "${actual}"
  done
done <<'VERSIONS'
spec TRUE TRUE TRUE TRUE
old-silent-hold FALSE FALSE TRUE TRUE
bad-no-notify TRUE FALSE TRUE TRUE
bad-write-first TRUE TRUE FALSE TRUE
bad-no-rev-check TRUE TRUE TRUE FALSE
VERSIONS

if diff <(cut -f1-3 "expected-${size}.tsv") <(cut -f1-3 "${actual}"); then
  echo "all ${size} results match expected-${size}.tsv (logs: ${out})"
else
  echo "results differ from expected-${size}.tsv (logs: ${out})" >&2
  exit 1
fi
