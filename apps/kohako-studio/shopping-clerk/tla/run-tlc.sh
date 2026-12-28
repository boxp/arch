#!/usr/bin/env bash
# BOXP-1303: ShoppingCommit.tla を版ごと・性質ごとに TLC にかけ、結果 (ok / violated) を expected.tsv と比べる。
# CI の必須 check ではない（tests/codex-workspace/tla-lock-model/ と同じ扱い）。
#
# 使い方:
#   JAVA=/path/to/java TLA2TOOLS_JAR=/path/to/tla2tools.jar ./run-tlc.sh
#   ./run-tlc.sh --fetch DIR      # tla2tools.jar v1.7.4 を DIR に取得 (sha256 を確認)
# TLC_JOBS (既定 4) 個まで同時に動かす。
# 出力: 1 行 = 版 性質 結果。expected.tsv と違えば終了コード 1。反例は $TLC_OUT/<版>.<性質>.out に残る。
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

JAVA="${JAVA:-java}"
: "${TLA2TOOLS_JAR:?set TLA2TOOLS_JAR (or run ./run-tlc.sh --fetch DIR)}"
echo "${JAR_SHA256}  ${TLA2TOOLS_JAR}" | sha256sum -c --quiet - || {
  echo "tla2tools.jar sha256 mismatch" >&2
  exit 2
}

out="${TLC_OUT:-$(mktemp -d)}"
mkdir -p "${out}"

# 版: 名前 Serialized RecheckAt MatchScreen MaxAttempts（recheck-before-open は BOXP-1303 の実装）
variants=(
  "impl                 TRUE  press TRUE  1"
  "no-lock              FALSE press TRUE  1"
  "recheck-before-open  TRUE  open  FALSE 1"
  "no-recheck           TRUE  none  TRUE  1"
  "no-lock-no-recheck   FALSE none  TRUE  1"
  "no-match             TRUE  press FALSE 1"
  "firefox-default      TRUE  press TRUE  2"
)
properties=(AtMostOneSubmit NoPressAfterStop NoPressExpired NoPressBadScreen NeverPlaced)

# 1 つの版・1 つの性質を調べ、結果を ${out}/<版>.<性質>.result に書く。
check_one() {
  local name="$1" serialized="$2" recheck="$3" match="$4" attempts="$5" prop="$6" result
  local cfg="${out}/${name}.${prop}.cfg" log="${out}/${name}.${prop}.out"
  cat >"${cfg}" <<CFG
CONSTANTS
  Serialized = ${serialized}
  RecheckAt = "${recheck}"
  MatchScreen = ${match}
  MaxAttempts = ${attempts}
SPECIFICATION Spec
INVARIANT TypeOK
INVARIANT ${prop}
CFG
  # v1.7.4 は標準 module (Naturals.tla など) を java.io.tmpdir に書き出してから読む。同時に動かす検査が
  # 同じ場所を使うと書きかけを読んで解析に失敗するので、検査ごとに分ける (BOXP-1496)。
  local tmp="${out}/tmp/${name}.${prop}"
  mkdir -p "${tmp}"
  if "${JAVA}" -Xmx512m -XX:+UseParallelGC -Djava.io.tmpdir="${tmp}" -cp "${TLA2TOOLS_JAR}" tlc2.TLC -deadlock -workers 1 \
    -metadir "${out}/states/${name}.${prop}" -config "${cfg}" ShoppingCommit.tla >"${log}" 2>&1; then
    result=ok
  elif grep -q "Invariant ${prop} is violated" "${log}"; then
    result=violated
  else
    echo "TLC failed for ${name} ${prop} (see ${log})" >&2
    result=error
  fi
  printf '%s\t%s\t%s\n' "${name}" "${prop}" "${result}" >"${out}/${name}.${prop}.result"
}

max_jobs="${TLC_JOBS:-4}"
rm -f "${out}"/*.result
for v in "${variants[@]}"; do
  read -r name serialized recheck match attempts <<<"${v}"
  for prop in "${properties[@]}"; do
    while (($(jobs -rp | wc -l) >= max_jobs)); do wait -n || true; done
    check_one "${name}" "${serialized}" "${recheck}" "${match}" "${attempts}" "${prop}" &
  done
done
wait

actual="${out}/actual.tsv"
: >"${actual}"
for v in "${variants[@]}"; do
  read -r name _ <<<"${v}"
  for prop in "${properties[@]}"; do
    cat "${out}/${name}.${prop}.result" >>"${actual}"
  done
done
cat "${actual}"

if diff <(grep -v '^#' expected.tsv) "${actual}"; then
  echo "all results match expected.tsv"
else
  echo "results differ from expected.tsv" >&2
  exit 1
fi
