#!/usr/bin/env bash
# BOXP-1121: a localllm-coder run that never ends is stopped by the runner
# itself (Obsidian Projects/localllm-coder-pr-route/spec.md 「終わらない run の停止」).
# Drives run-localllm-coder! through the real sandbox with a fake pi that loops:
#   repeat: the same operation over and over, with a diff and pr.md
#           -> tool-repeat stop, owner-acceptance, the publish step is called,
#              Notes get the limit line and the review PR record.
#   wall:   distinct operations, a diff but no pr.md
#           -> wall-clock stop, blocked with TASK_BOARD_WAIT_REASON: owner-decision
#              (no automatic retry), no publish.
# Both report exit 0 to the lifecycle (not agent-process-error) and keep the
# real exit code as :process-exit. Expected values come from the spec.
#
# Like localllm-coder-sandbox-test.sh, the checks need user/network namespaces
# and Landlock; without them they are skipped unless LOCALLLM_SANDBOX_REQUIRED=1.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
RUNNER="${RUNNER:-$here/../../docker/codex-workspace/task-board/task_board_runner.bb}"
tmp="$(mktemp -d)"
pids=()
# shellcheck disable=SC2317,SC2329 # called from the EXIT trap
cleanup() {
  for p in "${pids[@]}"; do kill "$p" 2>/dev/null || true; done
  rm -rf "$tmp"
}
trap cleanup EXIT
fail() {
  echo "FAIL: $*" >&2
  exit 1
}

supported=yes
unshare -Urn true 2>/dev/null || supported=no
setpriv --no-new-privs --landlock-access fs --landlock-rule path-beneath:read-file,read-dir,execute:/usr -- /usr/bin/true 2>/dev/null || supported=no
if [[ "$supported" != yes ]]; then
  [[ "${LOCALLLM_SANDBOX_REQUIRED:-0}" == 1 ]] && fail "sandbox kernel features unavailable"
  echo "SKIP: user/network namespace or Landlock unavailable; limit stop e2e skipped"
  exit 0
fi

limit_case() {
  local tmp="$1" mode="$2" ticket="$3" port
  mkdir -p "$tmp/vault/Tickets" "$tmp/vault/Boards" "$tmp/state/locks" "$tmp/www/v1"
  printf '# Task Board\n\n## In Progress\n\n- [ ] [[Tickets/%s|%s: t]] #ticket status::in-progress assignee::localllm-coder\n' "$ticket" "$ticket" >"$tmp/vault/Boards/Task Board.md"
  printf -- '---\nid: %s\nstatus: in-progress\nassignee: localllm-coder\nrepo: boxp/example\n---\n\n# %s: limit\n\n## Notes\n\n' "$ticket" "$ticket" >"$tmp/vault/Tickets/$ticket.md"
  git init -q --bare -b main "$tmp/origin.git"
  git init -q -b main "$tmp/source"
  git -C "$tmp/source" -c user.name=t -c user.email=t@e commit -q --allow-empty -m init
  git -C "$tmp/source" remote add origin "$tmp/origin.git"
  git -C "$tmp/source" push -q origin main
  git --git-dir="$tmp/origin.git" symbolic-ref HEAD refs/heads/main
  printf '{"data":[{"id":"qwen4-35b-a3b","status":{"value":"loaded","args":["--model","/m.gguf"]}}]}' >"$tmp/www/v1/models"
  port="$(python3 -I -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1])')"
  (cd "$tmp/www" && exec python3 -I -m http.server "$port" --bind 127.0.0.1 >/dev/null 2>&1) &
  pids+=("$!")
  printf '{"providers":{"llama.cpp":{"baseUrl":"http://127.0.0.1:%s/v1","models":[{"id":"qwen4-35b-a3b"}]}}}' "$port" >"$tmp/models.json"
  printf '{:ticket "%s" :run-id "R1"}\n' "$ticket" >"$tmp/state/locks/$ticket.edn"
  sleep 0.5
  local status=0
  # shellcheck disable=SC2016 # the bb program is literal; $HOME and $i belong to the fake pi script
  env CODEX_TASK_BOARD_VAULT="$tmp/vault" CODEX_TASK_BOARD_ROOT="$tmp/state" \
    CODEX_TASK_BOARD_LOCALLLM_CODER_PI_MODELS="$tmp/models.json" CODEX_TASK_BOARD_LOCALLLM_CODER_MODEL=qwen4-35b-a3b \
    CODEX_TASK_BOARD_LOCALLLM_CODER_PUBLISH=1 CODEX_TASK_BOARD_LOCALLLM_CODER_MAX_TOOL_CALLS=250 \
    CODEX_TASK_BOARD_LOCALLLM_CODER_REPEAT_WINDOW=6 CODEX_TASK_BOARD_LOCALLLM_CODER_REPEAT_MAX_DISTINCT=3 \
    CODEX_TASK_BOARD_LOCALLLM_CODER_MAX_SECONDS="$([[ $mode == repeat ]] && echo 600 || echo 4)" \
    CODEX_TASK_BOARD_SOFT_MIN_FREE_BYTES=0 \
    CODEX_TASK_BOARD_LOCALLLM_PATCH_MAX_BYTES=1048576 CODEX_TASK_BOARD_LOCALLLM_COMMIT_MAX_BYTES=4194304 \
    TEST_RUNNER="$RUNNER" TEST_TMP="$tmp" TEST_MODE="$mode" TEST_TICKET="$ticket" bb -e '
    (System/setProperty "babashka.file" "/tmp/load-runner.bb")
    (load-file (System/getenv "TEST_RUNNER"))
    (let [tmp (System/getenv "TEST_TMP") mode (System/getenv "TEST_MODE") ticket (System/getenv "TEST_TICKET")
          published (atom [])
          ev (fn [m] (cheshire.core/generate-string m))
          script (str "printf \"%s\\n\" " (pr-str (ev {"type" "message_end" "message" {"role" "assistant" "model" "qwen4-35b-a3b" "content" [{"type" "text" "text" "working"}]}}))
                      "; echo change > f.txt"
                      (when (= mode "repeat") "; printf \"t\\n\\nbody\\n\" > \"$HOME/pr.md\"")
                      "; i=0; while :; do i=$((i+1)); "
                      (if (= mode "repeat")
                        (str "printf \"%s\\n\" " (pr-str (ev {"type" "tool_execution_start" "toolCallId" "x" "toolName" "bash" "args" {"command" "git status"}})) "; ")
                        "printf \"{\\\"type\\\":\\\"tool_execution_start\\\",\\\"toolCallId\\\":\\\"x\\\",\\\"toolName\\\":\\\"bash\\\",\\\"args\\\":{\\\"command\\\":\\\"echo $i\\\"}}\\n\"; ")
                      "sleep 0.2; done")]
      (with-redefs [prepare-run-workspace!
                    (fn [t run]
                      (let [dir (str (run-workspace-dir t run)) path (str dir "/ghq/github.com/boxp/example")]
                        (babashka.fs/create-dirs (babashka.fs/parent path))
                        (shell/sh "git" "-C" (str tmp "/source") "worktree" "add" "-q" "-b" (str "w-" run) path)
                        {:workspace-dir dir :repo-worktrees [{:repo "boxp/example" :path path}]}))
                    localllm-coder-args (fn [_ _] ["/usr/bin/bash" "-c" script])
                    localllm-coder-publish-as-owner! (fn [& _] (swap! published conj :called)
                                                       [{:repo "boxp/example" :ok? true :pr-url "https://github.com/boxp/example/pull/7" :updated? false}])]
        (let [r (run-localllm-coder! ticket :implement "In Progress" "localllm-coder" {:ticket ticket :run-id "R1"})
              ev (clojure.edn/read-string (slurp (str (babashka.fs/path (:dir r) "localllm-coder.edn"))))]
          (spit (str tmp "/out.edn") (pr-str {:r (dissoc r :dir) :published @published
                                              :limit-stop (:limit-stop ev) :process-exit (:process-exit ev) :exit (:exit ev)
                                              :result (:result ev)})))))' >"$tmp/bb.log" 2>&1 || status=$?
  if ((status != 0)); then
    cat "$tmp/bb.log"
    fail "bb failed: $mode"
  fi
}
limit_case "$tmp/a" repeat BOXP-1
cat "$tmp/a/out.edn"
echo
grep -q ':result "owner-acceptance"' "$tmp/a/out.edn" || fail "repeat: not owner-acceptance"
grep -q ':published \[:called\]' "$tmp/a/out.edn" || fail "repeat: publish not called"
grep -q ':kind "tool-repeat"' "$tmp/a/out.edn" || fail "repeat: kind"
grep -q ':exit 0' "$tmp/a/out.edn" || fail "repeat: exit not 0"
grep -q '上限停止 run=R1: tool-repeat (直近6回で1種類) → 公開経路へ' "$tmp/a/vault/Tickets/BOXP-1.md" || fail "repeat: Notes"
grep -q '確認用PR記録 run=R1: 作成 https://github.com/boxp/example/pull/7' "$tmp/a/vault/Tickets/BOXP-1.md" || fail "repeat: PR record"
limit_case "$tmp/b" wall BOXP-2
cat "$tmp/b/out.edn"
echo
grep -q ':result "blocked"' "$tmp/b/out.edn" || fail "wall: not blocked"
grep -q ':published \[\]' "$tmp/b/out.edn" || fail "wall: published"
grep -q ':kind "wall-clock"' "$tmp/b/out.edn" || fail "wall: kind"
grep -q 'TASK_BOARD_WAIT_REASON: owner-decision' "$tmp/b/out.edn" || fail "wall: owner-decision"
grep -q ':exit 0' "$tmp/b/out.edn" || fail "wall: exit not 0"
grep -q '上限停止 run=R1: wall-clock (4秒) → Blocked（本人判断待ち、自動再試行なし）: pr.md なし' "$tmp/b/vault/Tickets/BOXP-2.md" || fail "wall: Notes"
echo "PASS: localllm-coder limit stop e2e"
