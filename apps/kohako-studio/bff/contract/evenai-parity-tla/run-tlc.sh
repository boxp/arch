#!/usr/bin/env bash
# BOXP-1309: EvenaiParity.tla を版ごと・性質ごとに TLC にかけ、結果 (ok / violated) を expected.tsv と比べる。
# CI の必須 check ではない（.github/workflows/test-kohako-evenai-confirm-model.yml の tlc-parity job）。
#
# 使い方:
#   JAVA=/path/to/java TLA2TOOLS_JAR=/path/to/tla2tools.jar ./run-tlc.sh
#   ./run-tlc.sh --fetch DIR      # tla2tools.jar v1.8.0 を DIR に取得 (sha256 を確認)
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

if [[ "${1:-}" == "--fetch" ]]; then
  exec ../evenai-confirm-tla/run-tlc.sh --fetch "${2:?usage: run-tlc.sh --fetch DIR}"
fi

JAR_SHA256="b6cd3c359d6b9f5ee8af6699fb8e0e87606cbbff644954fbe79fd8f4b68da6f7"
JAVA="${JAVA:-java}"
: "${TLA2TOOLS_JAR:?set TLA2TOOLS_JAR (or run ./run-tlc.sh --fetch DIR)}"
echo "${JAR_SHA256}  ${TLA2TOOLS_JAR}" | sha256sum -c --quiet - || {
  echo "tla2tools.jar sha256 mismatch" >&2
  exit 2
}
out="${TLC_OUT:-$(mktemp -d)}"
mkdir -p "${out}"

variants=(impl show-at-start no-consume no-read-guard)
properties=(OnlySeenTarget OneUsePerShow)
# 大きさ: 承認待ち 3 つ・本人の発言 3 回・送り直し 2 回。
size="MaxId = 3
  MaxSay = 3
  MaxResend = 2"

actual="${out}/actual.tsv"
: >"${actual}"
for name in "${variants[@]}"; do
  for prop in "${properties[@]}"; do
    cfg="${out}/${name}.${prop}.cfg"
    cat >"${cfg}" <<CFG
CONSTANTS
  Variant = "${name}"
  ${size}
SPECIFICATION Spec
INVARIANT TypeOK
INVARIANT ${prop}
CFG
    log="${out}/${name}.${prop}.out"
    if "${JAVA}" -XX:+UseParallelGC -cp "${TLA2TOOLS_JAR}" tlc2.TLC -noGenerateSpecTE -deadlock -workers 1 \
      -metadir "${out}/states/${name}.${prop}" -config "${cfg}" EvenaiParity.tla >"${log}" 2>&1; then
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
