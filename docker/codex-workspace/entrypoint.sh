#!/usr/bin/env bash
set -euo pipefail

# novel-board-runner sidecar (BOXP-246): runs as the non-root container user
# (runAsUser 1000) on the shared home PVC, so none of the privileged workspace
# setup below applies. An image without the runner stays a harmless no-op so
# the lolice sidecar and the arch image can roll out in either order.
# BOXP-270: Task Board -> Hermes event dispatcher sidecar. It only needs the
# outbox on the shared home PVC and the webhook URL / secret from its own env;
# an older image without the script idles instead of crashlooping the Pod.
if [[ "${CODEX_WORKSPACE_ROLE:-workspace}" == "task-board-event-dispatcher" ]]; then
  event_dispatcher=/opt/codex-workspace/task-board/task_board_events.bb
  if [[ -x "${event_dispatcher}" ]]; then
    exec /usr/bin/tini -- "${event_dispatcher}" loop
  fi
  echo "codex-workspace-entrypoint: ${event_dispatcher} not found in this image; idling" >&2
  exec sleep infinity
fi

if [[ "${CODEX_WORKSPACE_ROLE:-workspace}" == "novel-board-runner" ]]; then
  novel_board_runner=/opt/codex-workspace/novel-board/novel_board_runner.bb
  if [[ -x "${novel_board_runner}" ]]; then
    # tini keeps PID 1 out of the runner (BOXP-252): orphaned agent children are
    # reaped and SIGTERM is forwarded to the runner, whose shutdown hook then
    # signals the agent process groups with a bounded grace.
    exec /usr/bin/tini -- "${novel_board_runner}" loop
  fi
  echo "codex-workspace-entrypoint: ${novel_board_runner} not found in this image; idling" >&2
  exec sleep infinity
fi

install -d -m 0755 /run/sshd
install -d -o boxp -g boxp -m 0755 /home/boxp
/usr/sbin/runuser -u boxp -- install -d -m 0700 /home/boxp/.ssh
/usr/sbin/runuser -u boxp -- install -d -m 0755 /home/boxp/.codex
/usr/sbin/runuser -u boxp -- install -d -m 0755 /home/boxp/.codex/skills
/usr/sbin/runuser -u boxp -- install -d -m 0755 /home/boxp/.codex-cron
/usr/sbin/runuser -u boxp -- install -d -m 0755 /home/boxp/.codex-task-board
/usr/sbin/runuser -u boxp -- install -d -m 0755 /home/boxp/.pi/agent/extensions
/usr/sbin/runuser -u boxp -- install -d -m 0755 /home/boxp/.local/bin
default_task_board_vault=/home/boxp/Documents/obsidian-headless/BOXP
task_board_vault="${CODEX_TASK_BOARD_VAULT:-${default_task_board_vault}}"
if [[ -n "${CODEX_CRON_ROOT:-}" ]]; then
  codex_cron_root="${CODEX_CRON_ROOT}"
else
  codex_cron_root="${task_board_vault}/Infrastructure/Codex Cron"
fi

/usr/sbin/runuser -u boxp -- install -d -m 0755 "${codex_cron_root}"
/usr/sbin/runuser -u boxp -- install -d -m 0755 /home/boxp/ghq

export EDITOR="${EDITOR:-vim}"
export VISUAL="${VISUAL:-vim}"

configure_codex() {
  local config=/home/boxp/.codex/config.toml
  local tmp="${config}.tmp"

  /usr/sbin/runuser -u boxp -- touch "${config}"
  {
    printf 'check_for_update_on_startup = false\n'
    sed -E '/^[[:space:]]*check_for_update_on_startup[[:space:]]*=/d' "${config}"
  } >"${tmp}"
  mv "${tmp}" "${config}"
  chown boxp:boxp "${config}"
  chmod 0600 "${config}"
}

move_pi_extension_entry() {
  local entry="$1"
  local name dest i

  name="$(basename "${entry}")"
  dest="/home/boxp/.pi/agent/extensions/${name}"
  i=1
  while [[ -e "${dest}" ]]; do
    dest="/home/boxp/.pi/agent/extensions/${name}.legacy-${i}"
    i=$((i + 1))
  done
  mv "${entry}" "${dest}"
}

configure_pi_agent() {
  local entry name lower

  if [[ -d /home/boxp/.pi/agent/hooks ]]; then
    while IFS= read -r -d '' entry; do
      move_pi_extension_entry "${entry}"
    done < <(find /home/boxp/.pi/agent/hooks -mindepth 1 -maxdepth 1 -print0)
    rmdir /home/boxp/.pi/agent/hooks 2>/dev/null || true
  fi

  if [[ -d /home/boxp/.pi/agent/tools ]]; then
    while IFS= read -r -d '' entry; do
      name="$(basename "${entry}")"
      lower="${name,,}"
      case "${lower}" in
        fd | rg | fd.exe | rg.exe | .*)
          continue
          ;;
      esac
      move_pi_extension_entry "${entry}"
    done < <(find /home/boxp/.pi/agent/tools -mindepth 1 -maxdepth 1 -print0)
    rmdir /home/boxp/.pi/agent/tools 2>/dev/null || true
  fi

  chown -R boxp:boxp /home/boxp/.pi/agent
}

if [[ -d /opt/codex-workspace/skills ]]; then
  /usr/sbin/runuser -u boxp -- cp -R --no-preserve=mode,ownership \
    /opt/codex-workspace/skills/. /home/boxp/.codex/skills/
fi

install_vault_seed() {
  local seed="${CODEX_WORKSPACE_RECURRING_EVENTS_SEED:-/opt/codex-workspace/recurring-events/vault-seed}"
  local vault="${task_board_vault}"
  local src rel dest existing_task_board_vault

  if [[ ! -d "${seed}" ]]; then
    return
  fi

  existing_task_board_vault=false
  if [[ -f "${vault}/Boards/Task Board.md" || -d "${vault}/Tickets" ]]; then
    existing_task_board_vault=true
  fi

  while IFS= read -r -d '' src; do
    rel="${src#"${seed}/"}"
    if [[ "${existing_task_board_vault}" == true && "${rel}" == Infrastructure/Recurring\ Events/Events/* ]]; then
      continue
    fi
    dest="${vault}/${rel}"
    if [[ ! -e "${dest}" ]]; then
      install -d -o boxp -g boxp -m 0755 "$(dirname "${dest}")"
      install -o boxp -g boxp -m 0644 "${src}" "${dest}"
    fi
  done < <(find "${seed}" -type f -print0)
}

install_codex_cron_seed_files() {
  local seed="${CODEX_WORKSPACE_RECURRING_EVENTS_SEED:-/opt/codex-workspace/recurring-events/vault-seed}/Infrastructure/Codex Cron"
  local src rel dest

  if [[ ! -d "${seed}" ]]; then
    return
  fi

  while IFS= read -r -d '' src; do
    rel="${src#"${seed}/"}"
    if [[ "${rel}" == "jobs.edn" ]]; then
      continue
    fi
    dest="${codex_cron_root}/${rel}"
    if [[ ! -e "${dest}" ]]; then
      install -d -o boxp -g boxp -m 0755 "$(dirname "${dest}")"
      install -o boxp -g boxp -m 0644 "${src}" "${dest}"
    fi
  done < <(find "${seed}" -type f -print0)
}

ensure_recurring_events_cron_job() {
  local seed="${CODEX_WORKSPACE_RECURRING_EVENTS_SEED:-/opt/codex-workspace/recurring-events/vault-seed}/Infrastructure/Codex Cron/jobs.edn"
  local jobs="${codex_cron_root}/jobs.edn"

  if [[ ! -f "${seed}" ]]; then
    return
  fi

  install -d -o boxp -g boxp -m 0755 "$(dirname "${jobs}")"
  bb -e '
    (require (quote [clojure.edn :as edn]))
    (defn read-edn [path fallback]
      (if (.exists (java.io.File. path))
        (edn/read-string (slurp path))
        fallback))
    (defn registry [value]
      (cond
        (vector? value) {:version 1 :jobs value}
        (map? value) (update value :jobs #(vec (or % [])))
        :else {:version 1 :jobs []}))
    (def stale-output-root "/home/boxp/Documents/obsidian-headless/BOXP/Infrastructure/Codex Cron/runs")
    (defn migrate-job [seed-job job]
      (if (and seed-job
               (= (:id job) (:id seed-job))
               (= stale-output-root (:output-root job)))
        (dissoc job :output-root)
        job))
    ;; seed の各 job は id が無いときだけ足す。既存 job の設定 (無効化を含む) は上書きしない。
    (let [[target seed] *command-line-args*
          seed-jobs (:jobs (registry (read-edn seed {:version 1 :jobs []})))
          seed-by-id (into {} (map (juxt :id identity)) seed-jobs)
          current (registry (read-edn target {:version 1 :jobs []}))
          jobs (mapv #(migrate-job (seed-by-id (:id %)) %) (:jobs current))
          next-jobs (reduce (fn [acc seed-job]
                              (if (not-any? #(= (:id %) (:id seed-job)) acc)
                                (conj acc seed-job)
                                acc))
                            jobs
                            seed-jobs)]
      (when (not= next-jobs (:jobs current))
        (spit target (str (pr-str (assoc current :jobs next-jobs)) "\n"))))
  ' "${jobs}" "${seed}"
  chown boxp:boxp "${jobs}"
}

install_vault_seed
install_codex_cron_seed_files
ensure_recurring_events_cron_job
if [[ "${CODEX_WORKSPACE_ENTRYPOINT_SEED_ONLY:-}" == "1" ]]; then
  exit 0
fi
configure_codex
configure_pi_agent

if [[ -f /tmp/authorized_keys/authorized_keys ]]; then
  /usr/sbin/runuser -u boxp -- install -m 0600 \
    /tmp/authorized_keys/authorized_keys /home/boxp/.ssh/authorized_keys
fi

write_session_env() {
  local env_dir=/run/codex-workspace
  local env_file="${env_dir}/session-env"
  local env_tmp="${env_file}.tmp"
  local profile_file=/etc/profile.d/codex-workspace-env.sh
  local name

  install -d -o boxp -g boxp -m 0700 "${env_dir}"
  : >"${env_tmp}"
  chmod 0600 "${env_tmp}"

  for name in \
    DOCKER_HOST \
    DOCKER_BUILDKIT \
    EDITOR \
    VISUAL \
    ANTHROPIC_API_KEY \
    ANTHROPIC_AUTH_TOKEN \
    ANTHROPIC_BASE_URL \
    CLAUDE_CODE_OAUTH_TOKEN \
    CLAUDE_CODE_USE_BEDROCK \
    CLAUDE_CODE_USE_VERTEX \
    CLAUDE_CODE_USE_FOUNDRY \
    GRAFANA_URL \
    GRAFANA_SERVICE_ACCOUNT_TOKEN \
    CODEX_TASK_BOARD_VAULT \
    CODEX_TASK_BOARD_NOTES_OMISSION_TICKETS \
    CODEX_CRON_ROOT \
    KUBECONFIG; do
    if [[ -n "${!name:-}" ]]; then
      printf 'export %s=%q\n' "${name}" "${!name}" >>"${env_tmp}"
    fi
  done

  chown boxp:boxp "${env_tmp}"
  mv "${env_tmp}" "${env_file}"

  cat >"${profile_file}" <<'EOF'
if [ -r /run/codex-workspace/session-env ]; then
  . /run/codex-workspace/session-env
fi
EOF
  chmod 0644 "${profile_file}"
}

write_session_env

ssh-keygen -A
/usr/sbin/sshd -D -e -p "${SSHD_PORT:-2222}" &

/usr/sbin/runuser -u boxp -- env HOME=/home/boxp /opt/codex-workspace/dotfiles-sync.sh &

cd /home/boxp

even_terminal_port="${EVEN_TERMINAL_PORT:-3456}"
even_terminal_cwd="${EVEN_TERMINAL_CWD:-/home/boxp}"
even_terminal_provider="${EVEN_TERMINAL_PROVIDER:-codex}"
even_terminal_interface="${EVEN_TERMINAL_INTERFACE:-eth0}"

# even-terminal >= 0.10 runs an interactive setup wizard when its config file
# is missing and exits 1 without a TTY, which takes the whole container down.
# `even-terminal config` cannot create the file either, so seed a minimal one.
# An existing config is left untouched; the env-derived values below are passed
# as CLI flags, which take precedence over the config file.
configure_even_terminal() {
  local config_dir=/home/boxp/.even-terminal
  local config="${config_dir}/config.json"
  local token="${EVEN_TERMINAL_TOKEN:-}"

  /usr/sbin/runuser -u boxp -- install -d -m 0700 "${config_dir}"
  # BOXP-1071: even-terminal 0.20 rewrites config.json into version 2, which
  # 0.10.5 refuses (exit 1, the whole container down). Whatever a newer
  # even-terminal left behind, a revert to this entrypoint has to start, so a
  # config.json that is not version 1 (or not JSON) is moved aside, as boxp,
  # and a version 1 one is seeded again below. Only the version is checked:
  # that is what a newer release changes.
  if [[ -e "${config}" || -L "${config}" ]] &&
    ! /usr/sbin/runuser -u boxp -- jq -e '.version == 1' "${config}" >/dev/null 2>&1; then
    local aside
    aside="${config}.unsupported-$(date -u +%Y%m%dT%H%M%SZ)"
    echo "codex-workspace-entrypoint: ${config} is not an even-terminal 0.10 (version 1) config; moving it to ${aside}" >&2
    /usr/sbin/runuser -u boxp -- mv -T -n -- "${config}" "${aside}"
    if [[ -e "${config}" || -L "${config}" ]]; then
      echo "codex-workspace-entrypoint: failed to move ${config} aside" >&2
      exit 1
    fi
  fi
  if [[ -e "${config}" ]]; then
    return
  fi

  if [[ -z "${token}" ]]; then
    token="$(head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n')"
  fi

  # The directory is writable by boxp, so write the file as boxp (never as
  # root) to keep a planted symlink from redirecting a privileged write. The
  # token goes through the environment to stay out of the process arguments.
  # shellcheck disable=SC2016
  EVEN_TERMINAL_CONFIG_TOKEN="${token}" /usr/sbin/runuser -u boxp -- \
    bash -euo pipefail -c '
      config_dir="$1"
      umask 077
      tmp="$(mktemp "${config_dir}/config.json.XXXXXX")"
      trap '\''rm -f "${tmp}"'\'' EXIT
      jq -n \
        --arg provider "$2" \
        --arg cwd "$3" \
        --arg interface "$4" \
        --argjson port "$5" \
        '\''{
          version: 1,
          provider: $provider,
          cwd: $cwd,
          network: {mode: "interface", name: $interface},
          port: $port,
          token: $ENV.EVEN_TERMINAL_CONFIG_TOKEN
        }'\'' >"${tmp}"
      # Publish with link(2): it is atomic and fails if config.json already
      # exists, so a config created since the check above is never replaced.
      if ! ln -T "${tmp}" "${config_dir}/config.json" 2>/dev/null \
        && [[ ! -e "${config_dir}/config.json" ]]; then
        echo "codex-workspace-entrypoint: failed to create ${config_dir}/config.json" >&2
        exit 1
      fi
    ' bash \
    "${config_dir}" \
    "${even_terminal_provider}" \
    "${even_terminal_cwd}" \
    "${even_terminal_interface}" \
    "${even_terminal_port}"
}

configure_even_terminal

# even-terminal >= 0.10 only binds to RFC1918 addresses by default and falls
# back to 127.0.0.1 otherwise. Pod IPs are outside those ranges, so bind to the
# pod interface explicitly to stay reachable through the Service.
interface_args=()
if [[ -e "/sys/class/net/${even_terminal_interface}" ]]; then
  interface_args=(--interface "${even_terminal_interface}")
else
  echo "codex-workspace-entrypoint: interface ${even_terminal_interface} not found; even-terminal falls back to LAN auto-detection" >&2
fi

token_args=()
if [[ -n "${EVEN_TERMINAL_TOKEN:-}" ]]; then
  token_args=(--token "${EVEN_TERMINAL_TOKEN}")
fi

# BOXP-1014: even-terminal prints the full token, the connection URL with the
# token and a QR code of it at every start; the container log is shipped to the
# shared Loki. Route its stdout and stderr through the redaction filter. If the
# filter is missing, do not start even-terminal at all (fail closed).
log_redact=/usr/local/bin/even-terminal-log-redact
if [[ ! -x "${log_redact}" ]]; then
  echo "codex-workspace-entrypoint: ${log_redact} is missing; refusing to start even-terminal" >&2
  exit 1
fi
exec > >("${log_redact}") 2> >("${log_redact}" >&2)

exec /usr/sbin/runuser -u boxp \
  --whitelist-environment=DOCKER_HOST,DOCKER_BUILDKIT,EDITOR,VISUAL,ANTHROPIC_API_KEY,ANTHROPIC_AUTH_TOKEN,ANTHROPIC_BASE_URL,CLAUDE_CODE_OAUTH_TOKEN,CLAUDE_CODE_USE_BEDROCK,CLAUDE_CODE_USE_VERTEX,CLAUDE_CODE_USE_FOUNDRY,GRAFANA_URL,GRAFANA_SERVICE_ACCOUNT_TOKEN,CODEX_TASK_BOARD_VAULT,CODEX_TASK_BOARD_NOTES_OMISSION_TICKETS,CODEX_CRON_ROOT,KUBECONFIG \
  -- env HOME=/home/boxp even-terminal \
  --port "${even_terminal_port}" \
  --cwd "${even_terminal_cwd}" \
  --provider "${even_terminal_provider}" \
  --name "${EVEN_TERMINAL_NAME:-lolice-codex-workspace}" \
  "${interface_args[@]}" \
  "${token_args[@]}"
