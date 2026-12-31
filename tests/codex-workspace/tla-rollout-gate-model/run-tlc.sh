#!/usr/bin/env bash
# BOXP-1547: RolloutGate.tla を、決めたとおりの版と、決まりを 1 つずつ外した版のそれぞれで、性質ごとに TLC にかけ、
# 結果 (ok / 違反) を expected.tsv と比べる。CI の必須 check ではない。
#
# 使い方 (jar の取得は ../tla-lock-model/run-tlc.sh --fetch DIR):
#   JAVA=/path/to/java TLA2TOOLS_JAR=/path/to/tla2tools.jar ./run-tlc.sh [small|large] [版]
#   版を付けると、その版だけを調べる（版ごとに並べて走らせる時）。
# 出力: 1 行 = 版 性質 結果 生成状態数 (違反なら反例の手数)。expected.tsv と違えば終了コード 1。
# 反例の全文は $TLC_OUT (既定: 一時ディレクトリ) の <版>.<性質>.out に残る。
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

JAR_SHA256="$(sed -n 's/^JAR_SHA256="\([0-9a-f]*\)"$/\1/p' ../tla-lock-model/run-tlc.sh)"
JAVA="${JAVA:-java}"
: "${TLA2TOOLS_JAR:?set TLA2TOOLS_JAR (or run ../tla-lock-model/run-tlc.sh --fetch DIR)}"
echo "${JAR_SHA256}  ${TLA2TOOLS_JAR}" | sha256sum -c --quiet - || {
  echo "tla2tools.jar sha256 mismatch" >&2
  exit 2
}

size="${1:-small}"
case "${size}" in
  small) consts=("Limit = 3" "Hold = 2" "MaxRuns = 1" "Retries = 1") ;;
  large) consts=("Limit = 4" "Hold = 3" "MaxRuns = 2" "Retries = 2") ;;
  *)
    echo "unknown size: ${size}" >&2
    exit 2
    ;;
esac

out="${TLC_OUT:-$(mktemp -d)}"
mkdir -p "${out}/tmp"

# 版: 名前 Lease SelfOpen HasLimit KeepClock HoldStarts RecordFirst
# Lease = 1 は、見回り 1 回より短い間しか待たない門（本番は、見回り 30 秒ごとに対して 5 分）。
variants=(
  "spec               2 TRUE  TRUE  TRUE  TRUE  TRUE"
  "bad-short-lease    1 TRUE  TRUE  TRUE  TRUE  TRUE"
  "bad-no-self-open   2 FALSE TRUE  TRUE  TRUE  TRUE"
  "bad-no-limit       2 TRUE  FALSE TRUE  TRUE  TRUE"
  "bad-clock-restarts 2 TRUE  TRUE  FALSE TRUE  TRUE"
  "bad-starts-go-on   2 TRUE  TRUE  TRUE  FALSE TRUE"
  "bad-open-first     2 TRUE  TRUE  TRUE  TRUE  FALSE"
)
invariants=(NoRunCutByOpening NeverAloneWhileSteady)
liveness=(EveryUpdateGoesIn StartsComeBack)

only="${2:-}"
actual="${out}/actual-${size}${only:+-${only}}.tsv"
: >"${actual}"
for v in "${variants[@]}"; do
  read -r name lease self limit clock hold record <<<"${v}"
  [[ -n "${only}" && "${only}" != "${name}" ]] && continue
  for p in "${invariants[@]}" "${liveness[@]}"; do
    kind=INVARIANT
    [[ " ${liveness[*]} " == *" ${p} "* ]] && kind=PROPERTY
    cfg="${out}/${name}.${p}.cfg"
    {
      echo "SPECIFICATION Spec"
      echo "CONSTANTS"
      for c in "${consts[@]}"; do echo "  ${c}"; done
      echo "  Lease = ${lease}"
      echo "  SelfOpen = ${self}"
      echo "  HasLimit = ${limit}"
      echo "  KeepClock = ${clock}"
      echo "  HoldStarts = ${hold}"
      echo "  RecordFirst = ${record}"
      echo "INVARIANT TypeOK"
      echo "${kind} ${p}"
      echo "CHECK_DEADLOCK FALSE"
    } >"${cfg}"
    log="${out}/${name}.${p}.out"
    "${JAVA}" -Xmx1g -XX:+UseParallelGC -XX:ParallelGCThreads=1 -Djava.io.tmpdir="${out}/tmp" -cp "${TLA2TOOLS_JAR}" tlc2.TLC \
      -workers 1 -metadir "${out}/meta/${name}.${p}" -config "${cfg}" RolloutGate.tla >"${log}" 2>&1 || true
    if grep -q 'Model checking completed. No error has been found.' "${log}"; then
      result=ok
      detail="states=$(sed -n 's/^\([0-9]*\) states generated.*/\1/p' "${log}" | tail -n 1)"
    elif grep -Eq "Invariant ${p} is violated|Temporal properties were violated" "${log}"; then
      result=violated
      detail="steps=$(grep -c '^State [0-9]*:' "${log}")"
    else
      result=error
      detail="see ${log}"
    fi
    printf '%s\t%s\t%s\t%s\n' "${name}" "${p}" "${result}" "${detail}" | tee -a "${actual}"
  done
done

if diff <(cut -f1-3 expected.tsv | if [[ -n "${only}" ]]; then grep -P "^${only}\t" || true; else cat; fi) <(cut -f1-3 "${actual}"); then
  echo "all ${size} results match expected.tsv (logs: ${out})"
else
  echo "results differ from expected.tsv (logs: ${out})" >&2
  exit 1
fi
