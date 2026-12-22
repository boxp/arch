#!/usr/bin/env bash
set -Eeuo pipefail

# --recover: 中断された run を記録し、条件を満たす run だけを 1 回再実行する (BOXP-1228)。
# scheduler が起動時に呼ぶ。仕様: vault の Projects/codex-cron-recovery/spec.md
mode=start
if [[ "${1:-}" == "--recover" ]]; then
  mode=recover
  shift
fi

job_id="${1:-${CODEX_CRON_JOB_ID:-}}"
if [[ -z "${job_id}" ]]; then
  echo "usage: run-codex-cron.sh [--recover] <job-id>" >&2
  exit 2
fi

# agent が中から別の job を動かしても引き継がれないように、環境変数からは外す
trigger="${CODEX_CRON_TRIGGER:-manual}"
unset CODEX_CRON_TRIGGER CODEX_CRON_RETRY_OF

default_cron_root=/home/boxp/Documents/obsidian-headless/BOXP/Infrastructure/Codex\ Cron
if [[ -n "${CODEX_CRON_ROOT:-}" ]]; then
  cron_root="${CODEX_CRON_ROOT}"
elif [[ -n "${CODEX_TASK_BOARD_VAULT:-}" ]]; then
  cron_root="${CODEX_TASK_BOARD_VAULT}/Infrastructure/Codex Cron"
else
  cron_root="${default_cron_root}"
fi
selector="${CODEX_CRON_SELECTOR:-/opt/codex-workspace/cron/select-codex-cron-job.bb}"

selected="$(bb "${selector}" "${job_id}")"
eval "${selected}"

job_name="${CODEX_CRON_NAME:-${job_id}}"
prompt_file="${CODEX_CRON_PROMPT_FILE:-}"
workdir="${CODEX_CRON_WORKDIR:-/home/boxp}"
output_root="${CODEX_CRON_OUTPUT_ROOT:-${cron_root}/runs}"
lock_root="${CODEX_CRON_LOCK_ROOT:-${cron_root}/locks}"
runner="${CODEX_CRON_RUNNER:-codex}"
job_dir="${output_root}/${job_id}"
script_dir=.
if [[ "${BASH_SOURCE[0]}" == */* ]]; then script_dir="${BASH_SOURCE[0]%/*}"; fi
recovery="${CODEX_CRON_RECOVERY:-${script_dir}/codex_cron_recovery.bb}"

mkdir -p "${job_dir}" "${lock_root}"

# この process が終わると (Pod の作り直しや SIGKILL でも) kernel が lock を外す。
# 子 process には fd を渡さない (9>&-)。残った daemon が lock を持ち続けないようにするため。
exec 9>"${lock_root}/${job_id}.flock"
# 予定の起動だけは少し待つ。起動時の「記録だけ」が lock を持つ一瞬に重なった回を失わないため。0 は待たない。
lock_wait=0
if [[ "${mode}" == "start" && "${trigger}" == "schedule" ]]; then
  lock_wait="${CODEX_CRON_LOCK_WAIT_SECONDS:-30}"
fi
if ! flock -w "${lock_wait}" 9; then
  echo "codex cron job '${job_name}' is already running: ${lock_root}/${job_id}.flock" >&2
  exit 75
fi

runner="$(printf '%s' "${runner}" | tr '[:upper:]' '[:lower:]')"
case "${runner}" in
  codex | cursor | claude | agy) ;;
  command) ;;
  *)
    echo "unsupported codex cron runner '${runner}' for job '${job_name}'" >&2
    exit 2
    ;;
esac

if [[ "${runner}" != "command" && -z "${prompt_file}" ]]; then
  echo "CODEX_CRON_PROMPT_FILE is required" >&2
  exit 2
fi

# lock を持っているので、summary のない run はもう動いていない
retry_of=""
if [[ "${mode}" == "recover" ]]; then
  retry_of="$(bb "${recovery}" recover "${job_dir}" "${CODEX_CRON_RETRY_WITHIN_MINUTES:-}" 9>&-)"
  if [[ -z "${retry_of}" ]]; then
    exit 0
  fi
  trigger=retry
  export CODEX_CRON_RETRY_OF="${retry_of}"
  echo "codex cron rerunning interrupted run ${job_id}/${retry_of}"
else
  bb "${recovery}" start "${job_dir}" 9>&- ||
    echo "failed to record interrupted runs of ${job_id}" >&2
fi

if [[ -n "${CODEX_CRON_RUN_ID:-}" ]]; then
  run_id="${CODEX_CRON_RUN_ID}"
  run_dir="${job_dir}/${run_id}"
  mkdir -p "${run_dir}"
else
  # run-id は秒単位。前の run と同じ秒なら次の秒まで待ち、前の run を上書きしない
  while :; do
    run_id="$(date -u +%Y%m%dT%H%M%SZ)"
    run_dir="${job_dir}/${run_id}"
    if [[ ! -e "${run_dir}" ]]; then
      mkdir "${run_dir}"
      break
    fi
    sleep 0.2
  done
fi

started_at="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
if [[ "${runner}" == "cursor" || "${runner}" == "claude" || "${runner}" == "agy" || "${runner}" == "command" ]]; then
  stdout_log="${run_dir}/stdout.log"
else
  stdout_log="${run_dir}/events.jsonl"
fi
stderr_log="${run_dir}/stderr.log"
last_message="${run_dir}/last-message.md"
summary_file="${run_dir}/summary.edn"

args=()

if [[ "${runner}" == "command" ]]; then
  # shell を通さず語に分けて実行する。agent は起動しない。
  read -r -a args <<<"${CODEX_CRON_COMMAND:?CODEX_CRON_COMMAND is required}"
elif [[ "${runner}" == "codex" ]]; then
  args=(exec --json --cd "${workdir}" --output-last-message "${last_message}")

  if [[ "${CODEX_CRON_BYPASS_APPROVALS:-true}" == "true" ]]; then
    args+=(--dangerously-bypass-approvals-and-sandbox)
  else
    args+=(--sandbox "${CODEX_CRON_SANDBOX:-workspace-write}")
  fi

  if [[ -n "${CODEX_CRON_MODEL:-}" ]]; then
    args+=(--model "${CODEX_CRON_MODEL}")
  fi

  if [[ -n "${CODEX_CRON_PROFILE:-}" ]]; then
    args+=(--profile "${CODEX_CRON_PROFILE}")
  fi
elif [[ "${runner}" == "cursor" ]]; then
  args=(--print --output-format text --trust --workspace "${workdir}")

  if [[ "${CODEX_CRON_BYPASS_APPROVALS:-true}" == "true" ]]; then
    args+=(--force --sandbox disabled)
  else
    args+=(--sandbox "${CODEX_CRON_CURSOR_SANDBOX:-enabled}")
  fi

  if [[ -n "${CODEX_CRON_MODEL:-}" ]]; then
    args+=(--model "${CODEX_CRON_MODEL}")
  fi

  if [[ -n "${CODEX_CRON_PROFILE:-}" ]]; then
    echo "CODEX_CRON_PROFILE is only supported by the codex runner" >&2
    exit 2
  fi
elif [[ "${runner}" == "agy" ]]; then
  # BOXP-787: Antigravity CLI (Owner の定額契約ログイン)。useG1Credits=false で
  # 枠切れ後に AI クレジットを使わない。prompt は実行時に末尾へ足す。
  args=(--output-format text
    --settings "{\"useG1Credits\":false}"
    --disable-slash-commands
    --print-timeout "${CODEX_CRON_AGY_PRINT_TIMEOUT:-45m}"
    --add-dir "${workdir}")

  if [[ "${CODEX_CRON_BYPASS_APPROVALS:-true}" == "true" ]]; then
    args+=(--dangerously-skip-permissions)
  fi

  if [[ -n "${CODEX_CRON_MODEL:-}" ]]; then
    args+=(--model "${CODEX_CRON_MODEL}")
  fi

  if [[ -n "${CODEX_CRON_PROFILE:-}" ]]; then
    echo "CODEX_CRON_PROFILE is only supported by the codex runner" >&2
    exit 2
  fi
else
  args=(--print --output-format text)

  if [[ "${CODEX_CRON_BYPASS_APPROVALS:-true}" == "true" ]]; then
    args+=(--dangerously-skip-permissions)
  fi

  if [[ -n "${CODEX_CRON_MODEL:-}" ]]; then
    args+=(--model "${CODEX_CRON_MODEL}")
  fi

  if [[ -n "${CODEX_CRON_PROFILE:-}" ]]; then
    echo "CODEX_CRON_PROFILE is only supported by the codex runner" >&2
    exit 2
  fi
fi

if [[ -n "${CODEX_CRON_EXTRA_ARGS:-}" && "${runner}" != "command" ]]; then
  read -r -a extra_args <<<"${CODEX_CRON_EXTRA_ARGS}"
  args+=("${extra_args[@]}")
fi

{
  echo "job=${job_name}"
  echo "job_id=${job_id}"
  echo "runner=${runner}"
  echo "model=${CODEX_CRON_MODEL:-}"
  echo "run_id=${run_id}"
  echo "started_at=${started_at}"
  echo "trigger=${trigger}"
  if [[ -n "${retry_of}" ]]; then echo "retry_of=${retry_of}"; fi
  echo "workdir=${workdir}"
  echo "prompt_file=${prompt_file}"
  echo "stdout_log=${stdout_log}"
  echo "stderr_log=${stderr_log}"
  echo "${runner}_args=${args[*]}"
} >"${run_dir}/metadata.env"

prompt_text=""
if [[ "${runner}" != "command" ]]; then
  prompt_text="$(<"${prompt_file}")"
  if [[ -n "${retry_of}" ]]; then
    prompt_text+="

## この実行は再実行です
同じ予定の run ${retry_of} が、途中で強制終了されました（コンテナの作り直しなど）。これはその 1 回だけの再実行です。
前の run が書いた票・Notes・report・台帳などの成果が途中まで残っていることがあります。書く前に確かめ、同じ起票・追記・通知を重ねないでください。"
  fi
fi

set +e
if [[ "${runner}" == "command" ]]; then
  (cd "${workdir}" && "${args[@]}") >"${stdout_log}" 2>"${stderr_log}" 9>&-
elif [[ "${runner}" == "codex" ]]; then
  codex "${args[@]}" - <<<"${prompt_text}" >"${stdout_log}" 2>"${stderr_log}" 9>&-
elif [[ "${runner}" == "cursor" ]]; then
  cursor-agent "${args[@]}" "${prompt_text}" >"${stdout_log}" 2>"${stderr_log}" 9>&-
elif [[ "${runner}" == "agy" ]]; then
  # API キー・ADC・gateway・従量 tier へ切り替わり得る環境変数は渡さない
  # (task_board_runner.bb の antigravity-stripped-env-keys と同じ集合)。
  (cd "${workdir}" && env -u GEMINI_API_KEY -u GOOGLE_API_KEY -u GOOGLE_GENAI_USE_VERTEXAI \
    -u GOOGLE_APPLICATION_CREDENTIALS -u AGY_ADC_AUTH -u AGY_ACCOUNT -u AGY_LLM_GATEWAY_URL \
    -u AGY_LLM_GATEWAY_MODELS -u AGY_BUSINESS_PAYGO_TIER \
    agy "${args[@]}" --print "${prompt_text}") >"${stdout_log}" 2>"${stderr_log}" 9>&-
else
  (cd "${workdir}" && claude "${args[@]}" "${prompt_text}") >"${stdout_log}" 2>"${stderr_log}" 9>&-
fi
exit_code=$?
set -e

if [[ ("${runner}" == "cursor" || "${runner}" == "claude" || "${runner}" == "agy" || "${runner}" == "command") && -f "${stdout_log}" ]]; then
  cp "${stdout_log}" "${last_message}"
fi

finished_at="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
status="ok"
if [[ "${exit_code}" -ne 0 ]]; then
  status="error"
fi

retry_of_edn=""
if [[ -n "${retry_of}" ]]; then
  retry_of_edn=$'\n'" :retry-of \"${retry_of}\""
fi
cat >"${summary_file}" <<EOF
{:job "${job_id}"
 :name "${job_name}"
 :runner "${runner}"
 :model "${CODEX_CRON_MODEL:-}"
 :run-id "${run_id}"
 :status :${status}
 :exit-code ${exit_code}
 :started-at "${started_at}"
 :finished-at "${finished_at}"
 :trigger "${trigger}"
 :workdir "${workdir}"
 :prompt-file "${prompt_file}"${retry_of_edn}}
EOF

echo "Codex cron ${job_id}/${run_id} [${runner}]: ${status} (exit ${exit_code})"
exit "${exit_code}"
