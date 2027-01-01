#!/usr/bin/env bash
# BOXP-1406 の KohakoCuiSend.tla（送信）と BOXP-1557 の KohakoCliDevice.tla（登録した端末）を、仕様どおりの版と
# 意図的に壊した版で TLC にかけ、結果 (ok / violated) を expected.tsv と比べる。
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

# 1 行が 1 回の検査: 版 性質 module 定数=値...
checks=()
add() { checks+=("$*"); }

send="MaxFaults=3 MaxFlips=3"
for v in \
  "spec           NewIdOnRetry=FALSE ReturnOn429=FALSE ReturnOn404=FALSE" \
  "bad-new-id     NewIdOnRetry=TRUE  ReturnOn429=FALSE ReturnOn404=FALSE" \
  "bad-return-429 NewIdOnRetry=FALSE ReturnOn429=TRUE  ReturnOn404=FALSE" \
  "bad-return-404 NewIdOnRetry=FALSE ReturnOn429=FALSE ReturnOn404=TRUE"; do
  read -r name flags <<<"${v}"
  for p in AtMostOneRun ReturnedIsTrue TrackedIsAccepted Settles NeverRecovered NeverReturnedAfterDoubt; do
    add "${name} ${p} KohakoCuiSend ${send} ${flags}"
  done
done

# 登録した端末。状態が多いので、壊した版は狙った性質だけを見る。
device() { # 版 性質 発言の写しの数 故障の数 [壊す定数]
  local c flags=""
  for c in NoRecheck StaleWrites NoBootRule AckUnsaved NewKeyOnRetry EraseOnEdge RenewRevives ForgetOrigin NoSweep BeginsStopped StopOnce; do
    [[ "${c}" == "${5:-}" ]] && flags+=" ${c}=TRUE" || flags+=" ${c}=FALSE"
  done
  add "$1 $2 KohakoCliDevice MaxCopies=$3 MaxFaults=$4${flags}"
}
device device Safety 3 2
device device NoNeedlessErase 2 2
device device Settles 1 1
device device NeverRefusedLate 2 2
device device NeverLeftover 2 2
device device NeverUnsavedReturns 2 2
device device NeverRenewsGone 2 2
device device NeverStoppedReply 2 2
device device NeverOutlives 2 2
device device-bad-no-recheck NoneAfterRevoke 2 2 NoRecheck
device device-bad-stale-writes NoRevival 2 2 StaleWrites
device device-bad-no-boot-rule NoReplay 2 2 NoBootRule
device device-bad-ack-unsaved NoRevival 2 2 AckUnsaved
device device-bad-new-key NoOrphan 2 2 NewKeyOnRetry
device device-bad-erase-on-edge NoNeedlessErase 2 2 EraseOnEdge
device device-bad-renew-revives NoRevival 2 2 RenewRevives
device device-bad-forget-origin RepliesStop 2 2 ForgetOrigin
device device-bad-no-sweep RepliesStop 2 2 NoSweep
device device-bad-begins-stopped RepliesStop 2 2 BeginsStopped
device device-bad-stop-once RepliesStop 2 2 StopOnce

check() { # checks の 1 行を調べ、結果の 1 行をファイルに書く
  local name p module consts c kind=INVARIANT base result detail
  read -r name p module consts <<<"$1"
  base="${out}/${name}.${p}"
  [[ "${p}" == Settles || "${p}" == NoNeedlessErase ]] && kind=PROPERTY
  {
    echo "SPECIFICATION Spec"
    echo "CONSTANTS"
    for c in ${consts}; do echo "  ${c%%=*} = ${c#*=}"; done
    echo "INVARIANT TypeOK"
    echo "${kind} ${p}"
    echo "CHECK_DEADLOCK FALSE"
  } >"${base}.cfg"
  # v1.7.4 は標準 module を java.io.tmpdir に書き出してから読む。同時に動かす検査で分ける (BOXP-1496)。
  mkdir -p "${out}/tmp/${name}.${p}"
  # shellcheck disable=SC2086 # JAVA は "docker run ... java" のような複数語を許す
  ${JAVA} -Xmx512m -XX:+UseSerialGC -Djava.io.tmpdir="${out}/tmp/${name}.${p}" -cp "${TLA2TOOLS_JAR}" tlc2.TLC \
    -workers 1 -metadir "${out}/meta/${name}.${p}" -config "${base}.cfg" "${module}.tla" >"${base}.out" 2>&1 || true
  if grep -q 'Model checking completed. No error has been found.' "${base}.out"; then
    result=ok
    detail="$(sed -n 's/^\([0-9]*\) states generated, \([0-9]*\) distinct.*/distinct=\2/p' "${base}.out" | tail -n 1)"
  elif grep -Eq "Invariant ${p} is violated|Action property ${p} is violated|Temporal properties were violated" "${base}.out"; then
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
for c in "${checks[@]}"; do
  while (($(jobs -rp | wc -l) >= 2)); do wait -n; done # 同時に 2 つまで
  check "${c}" &
done
wait
for c in "${checks[@]}"; do
  read -r name p _ <<<"${c}"
  tee -a "${actual}" <"${out}/${name}.${p}.tsv"
done

if diff expected.tsv <(cut -f1-3 "${actual}"); then
  echo "all results match expected.tsv (logs: ${out})"
else
  echo "results differ from expected.tsv (logs: ${out})" >&2
  exit 1
fi
