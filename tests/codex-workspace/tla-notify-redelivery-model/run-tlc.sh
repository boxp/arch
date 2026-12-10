#!/usr/bin/env bash
# BOXP-844: NotifyRedelivery.tla を、実装の版・変更前の版・意図的に壊した版ごとに性質ごとに
# TLC にかけ、結果 (ok / violated) を expected.tsv と比べる。CI の必須 check ではない。
#
# 使い方:
#   JAVA=/path/to/java TLA2TOOLS_JAR=/path/to/tla2tools.jar ./run-tlc.sh [small|large]
#   ../tla-lock-model/run-tlc.sh --fetch DIR   # tla2tools.jar v1.8.0 の取得 (sha256 確認つき)
# 安全性 (N1-N3) とすべてが終わること (N5) は「処理中に timeout が来る」版で、
# 1 回の再起動で失わないこと (N4) は「timeout は処理が止まってから」の版で調べる。
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

JAR_SHA256="28db9aefb82351b746c3d87cfab58a9c82ae704ebcc9ee7544b79e68462d6f1b"
size="${1:-small}"
case "${size}" in
  small) consts=("MaxRd = 1" "MaxAttempts = 2" "MaxRestarts = 2" "MaxLost = 1") ;;
  large) consts=("MaxRd = 2" "MaxAttempts = 3" "MaxRestarts = 3" "MaxLost = 2") ;;
  *)
    echo "unknown size: ${size}" >&2
    exit 2
    ;;
esac

JAVA="${JAVA:-java}"
: "${TLA2TOOLS_JAR:?set TLA2TOOLS_JAR}"
echo "${JAR_SHA256}  ${TLA2TOOLS_JAR}" | sha256sum -c --quiet - || {
  echo "tla2tools.jar sha256 mismatch" >&2
  exit 2
}

out="${TLC_OUT:-$(mktemp -d)}"
mkdir -p "${out}/tmp"

# 版: 名前 ChangeBody DerivedId UseClaim ReportLost
variants=(
  "impl            FALSE TRUE  TRUE  TRUE"
  "before          TRUE  FALSE FALSE FALSE"
  "bad-change-body TRUE  TRUE  TRUE  TRUE"
  "bad-same-id     FALSE FALSE TRUE  TRUE"
  "bad-no-claim    FALSE TRUE  FALSE TRUE"
  "bad-no-report   FALSE TRUE  TRUE  FALSE"
)
props=(NoDoubleDelivery NoSilentLoss ReportOnlyIfUndelivered EventuallySettled DeliveredDespiteOneRestart)

actual="${out}/actual-${size}.tsv"
: >"${actual}"
for v in "${variants[@]}"; do
  read -r name cb derived claim report <<<"${v}"
  for p in "${props[@]}"; do
    slow=TRUE
    [[ "${p}" == DeliveredDespiteOneRestart ]] && slow=FALSE
    cfg="${out}/${name}.${p}.cfg"
    {
      echo "SPECIFICATION Spec"
      echo "CONSTANTS"
      for c in "${consts[@]}"; do echo "  ${c}"; done
      echo "  ChangeBody = ${cb}"
      echo "  DerivedId = ${derived}"
      echo "  UseClaim = ${claim}"
      echo "  ReportLost = ${report}"
      echo "  SlowProcessing = ${slow}"
      echo "INVARIANT TypeOK"
      case "${p}" in
        EventuallySettled | DeliveredDespiteOneRestart) echo "PROPERTY ${p}" ;;
        *) echo "INVARIANT ${p}" ;;
      esac
      echo "CHECK_DEADLOCK FALSE"
    } >"${cfg}"
    log="${out}/${name}.${p}.out"
    "${JAVA}" -XX:+UseParallelGC -Djava.io.tmpdir="${out}/tmp" -cp "${TLA2TOOLS_JAR}" tlc2.TLC -noGenerateSpecTE \
      -workers 1 -metadir "${out}/meta/${name}.${p}" -config "${cfg}" NotifyRedelivery.tla >"${log}" 2>&1 || true
    states="$(sed -n 's/^\([0-9]*\) states generated.*/\1/p' "${log}" | tail -n 1)"
    if grep -q 'Model checking completed. No error has been found.' "${log}"; then
      result=ok
      detail="states=${states}"
    elif grep -Eq "(Invariant ${p} is violated|Temporal properties were violated|Temporal property ${p} was violated)" "${log}"; then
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
