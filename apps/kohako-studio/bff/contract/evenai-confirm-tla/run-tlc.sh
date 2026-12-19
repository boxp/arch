#!/usr/bin/env bash
# BOXP-1308: EvenaiConfirmLink.tla を版ごと・性質ごとに TLC にかけ、結果 (ok / violated) を expected.tsv と比べる。
# CI の必須 check ではない（.github/workflows/test-kohako-evenai-confirm-model.yml の tlc job。全部で 5〜6 分）。
#
# 使い方:
#   JAVA=/path/to/java TLA2TOOLS_JAR=/path/to/tla2tools.jar ./run-tlc.sh
#   ./run-tlc.sh --fetch DIR      # tla2tools.jar v1.8.0 を DIR に取得 (sha256 を確認)
# 出力: 1 行 = 版 性質 結果。expected.tsv と違えば終了コード 1。反例は $TLC_OUT/<版>.<性質>.out に残る。
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

# v1.8.0 は 2026-12-16 に正式版として公開し直された (jar の sha256 も変わった)。その正式版に固定する。
JAR_URL="https://github.com/tlaplus/tlaplus/releases/download/v1.8.0/tla2tools.jar"
JAR_SHA256="b6cd3c359d6b9f5ee8af6699fb8e0e87606cbbff644954fbe79fd8f4b68da6f7"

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

# 版: 名前 Serialized BindApproval RememberAll KeyByHermes RememberKeys
variants=(
  "impl                TRUE  TRUE  TRUE  TRUE  TRUE"
  "no-serial           FALSE TRUE  TRUE  TRUE  TRUE"
  "no-bind             TRUE  FALSE TRUE  TRUE  TRUE"
  "no-serial-no-bind   FALSE FALSE TRUE  TRUE  TRUE"
  "remember-last       TRUE  TRUE  FALSE TRUE  TRUE"
  "key-by-approval-id  TRUE  TRUE  TRUE  FALSE TRUE"
  "record-only-key     TRUE  TRUE  TRUE  TRUE  FALSE"
)
properties=(NoWrongTarget OneCodePerApproval OneGateSendPerCode Reach)
# 大きさ: 承認 3 つ・番号 3 種・再起動 2 回・届け直し 3 回。
size="MaxApprovals = 3
  Codes = {1, 2, 3}
  MaxCrashes = 2
  MaxDeliveries = 3
  MaxIssues = 9"

actual="${out}/actual.tsv"
: >"${actual}"
for v in "${variants[@]}"; do
  read -r name serialized bind remember key keys <<<"${v}"
  for prop in "${properties[@]}"; do
    cfg="${out}/${name}.${prop}.cfg"
    cat >"${cfg}" <<CFG
CONSTANTS
  Serialized = ${serialized}
  BindApproval = ${bind}
  RememberAll = ${remember}
  KeyByHermes = ${key}
  RememberKeys = ${keys}
  ${size}
SPECIFICATION Spec
INVARIANT TypeOK
INVARIANT ${prop}
CFG
    log="${out}/${name}.${prop}.out"
    if "${JAVA}" -XX:+UseParallelGC -cp "${TLA2TOOLS_JAR}" tlc2.TLC -noGenerateSpecTE -deadlock -workers 1 \
      -metadir "${out}/states/${name}.${prop}" -config "${cfg}" EvenaiConfirmLink.tla >"${log}" 2>&1; then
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
