#!/usr/bin/env bash
# BOXP-1406: KohakoCuiSend.tla を、仕様どおりの版と意図的に壊した版で性質ごとに TLC にかけ、
# 結果 (ok / violated) を expected.tsv と比べる。
#
# 使い方:
#   JAVA=/path/to/java TLA2TOOLS_JAR=/path/to/tla2tools.jar ./run-tlc.sh
#   ./run-tlc.sh --fetch DIR      # tla2tools.jar v1.7.4 を DIR に取得 (sha256 を確認)
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

# v1.8.0 は上流の master build のたびに同じ URL のまま jar が作り直される版なので使わない (BOXP-1496)。
JAR_URL="https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar"
JAR_SHA256="936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88"

if [[ "${1:-}" == "--fetch" ]]; then
  dir="${2:?usage: run-tlc.sh --fetch DIR}"
  mkdir -p "${dir}"
  curl --retry 5 --retry-all-errors --connect-timeout 30 --max-time 300 -fsSL -o "${dir}/tla2tools.jar" "${JAR_URL}"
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
mkdir -p "${out}/tmp"

# 版: 名前 NewIdOnRetry ReturnOn429 ReturnOn404
variants=(
  "spec           FALSE FALSE FALSE"
  "bad-new-id     TRUE  FALSE FALSE"
  "bad-return-429 FALSE TRUE  FALSE"
  "bad-return-404 FALSE FALSE TRUE"
)
props=(AtMostOneRun ReturnedIsTrue TrackedIsAccepted Settles NeverRecovered NeverReturnedAfterDoubt)

check() { # 版の 1 行と性質 1 つを調べ、結果の 1 行をファイルに書く
  local name newid r429 r404 p="$2" kind=INVARIANT base result detail
  read -r name newid r429 r404 <<<"$1"
  base="${out}/${name}.${p}"
  [[ "${p}" == Settles ]] && kind=PROPERTY
  cat >"${base}.cfg" <<CFG
SPECIFICATION Spec
CONSTANTS
  MaxFaults = 3
  MaxFlips = 3
  NewIdOnRetry = ${newid}
  ReturnOn429 = ${r429}
  ReturnOn404 = ${r404}
INVARIANT TypeOK
${kind} ${p}
CHECK_DEADLOCK FALSE
CFG
  # v1.7.4 は標準 module を java.io.tmpdir に書き出してから読む。同時に動かす検査で分ける (BOXP-1496)。
  mkdir -p "${out}/tmp/${name}.${p}"
  # shellcheck disable=SC2086 # JAVA は "docker run ... java" のような複数語を許す
  ${JAVA} -Xmx512m -XX:+UseSerialGC -Djava.io.tmpdir="${out}/tmp/${name}.${p}" -cp "${TLA2TOOLS_JAR}" tlc2.TLC \
    -workers 1 -metadir "${out}/meta/${name}.${p}" -config "${base}.cfg" KohakoCuiSend.tla >"${base}.out" 2>&1 || true
  if grep -q 'Model checking completed. No error has been found.' "${base}.out"; then
    result=ok
    detail="$(sed -n 's/^\([0-9]*\) states generated, \([0-9]*\) distinct.*/distinct=\2/p' "${base}.out" | tail -n 1)"
  elif grep -Eq "Invariant ${p} is violated|Temporal properties were violated" "${base}.out"; then
    result=violated
    detail="steps=$(grep -c '^State [0-9]*:' "${base}.out" || true)"
  else
    result=error
    detail="see ${base}.out"
  fi
  printf '%s\t%s\t%s\t%s\n' "${name}" "${p}" "${result}" "${detail}" >"${base}.tsv"
}

actual="${out}/actual.tsv"
: >"${actual}"
for v in "${variants[@]}"; do
  for p in "${props[@]}"; do
    while (($(jobs -rp | wc -l) >= 2)); do wait -n; done # 同時に 2 つまで
    check "${v}" "${p}" &
  done
done
wait
for v in "${variants[@]}"; do
  for p in "${props[@]}"; do cat "${out}/${v%% *}.${p}.tsv" | tee -a "${actual}"; done
done

if diff expected.tsv <(cut -f1-3 "${actual}"); then
  echo "all results match expected.tsv (logs: ${out})"
else
  echo "results differ from expected.tsv (logs: ${out})" >&2
  exit 1
fi
