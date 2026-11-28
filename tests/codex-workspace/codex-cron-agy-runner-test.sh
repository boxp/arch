#!/usr/bin/env bash
# BOXP-787: codex cron の agy (Antigravity CLI) runner の検査。
# 期待値は docs/project_docs/BOXP-787/plan.md の仕様から書いている。
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CRON_RUNNER="${ROOT_DIR}/docker/codex-workspace/cron/run-codex-cron.sh"

fail() {
  echo "error: $*" >&2
  exit 1
}

assert_file_contains() {
  local file="$1"
  local needle="$2"
  grep -Fxq -- "$needle" "${file}" || fail "expected ${file} to contain line: ${needle}"
}

assert_file_not_contains() {
  local file="$1"
  local needle="$2"
  ! grep -Fq -- "$needle" "${file}" || fail "expected ${file} not to contain: ${needle}"
}

tmp="$(mktemp -d)"
trap 'rm -rf "${tmp}"' EXIT

bin="${tmp}/bin"
work="${tmp}/work"
out="${tmp}/out"
mkdir -p "${bin}" "${work}" "${out}"
printf 'Write the novel.\nSecond line.\n' >"${tmp}/prompt.md"

# 偽の agy: 引数を1行ずつ、環境変数と cwd を記録して本文を出す
cat >"${bin}/agy" <<'EOF'
#!/usr/bin/env bash
printf '%s\n' "$@" >"${AGY_FAKE_LOG}/args"
env >"${AGY_FAKE_LOG}/env"
pwd >"${AGY_FAKE_LOG}/cwd"
echo "novel written"
exit "${AGY_FAKE_EXIT:-0}"
EOF
chmod +x "${bin}/agy"

# 選択は固定値を返す偽 selector にして runner 本体だけを検査する
write_selector() {
  local bypass="$1"
  local model="$2"
  cat >"${tmp}/selector.bb" <<EOF
#!/usr/bin/env bb
(println "export CODEX_CRON_NAME='novel'")
(println "export CODEX_CRON_PROMPT_FILE='${tmp}/prompt.md'")
(println "export CODEX_CRON_WORKDIR='${work}'")
(println "export CODEX_CRON_OUTPUT_ROOT='${out}'")
(println "export CODEX_CRON_RUNNER='agy'")
(println "export CODEX_CRON_MODEL='${model}'")
(println "export CODEX_CRON_BYPASS_APPROVALS='${bypass}'")
EOF
}

run_job() {
  local run_id="$1"
  shift
  mkdir -p "${tmp}/log-${run_id}"
  env PATH="${bin}:${PATH}" \
    AGY_FAKE_LOG="${tmp}/log-${run_id}" \
    CODEX_CRON_SELECTOR="${tmp}/selector.bb" \
    CODEX_CRON_ROOT="${tmp}/cron-root" \
    CODEX_CRON_RUN_ID="${run_id}" \
    "$@" \
    bash "${CRON_RUNNER}" novel-job
}

# 例1: 既定 (bypass=true, model 指定あり)
write_selector true gemini-4-hydrogen-medium
run_job r1 GEMINI_API_KEY=secret GOOGLE_API_KEY=secret GOOGLE_APPLICATION_CREDENTIALS=/x \
  GOOGLE_GENAI_USE_VERTEXAI=true AGY_ADC_AUTH=1 AGY_ACCOUNT=a AGY_LLM_GATEWAY_URL=http://x \
  AGY_LLM_GATEWAY_MODELS=m AGY_BUSINESS_PAYGO_TIER=1 KEEP_ME=yes >"${tmp}/r1.out" ||
  fail "agy run should succeed"
args="${tmp}/log-r1/args"
assert_file_contains "${args}" "--print"
assert_file_contains "${args}" "Write the novel."
assert_file_contains "${args}" "--output-format"
assert_file_contains "${args}" "text"
assert_file_contains "${args}" "--settings"
assert_file_contains "${args}" '{"useG1Credits":false}'
assert_file_contains "${args}" "--disable-slash-commands"
assert_file_contains "${args}" "--add-dir"
assert_file_contains "${args}" "${work}"
assert_file_contains "${args}" "--model"
assert_file_contains "${args}" "gemini-4-hydrogen-medium"
assert_file_contains "${args}" "--dangerously-skip-permissions"
assert_file_contains "${args}" "--print-timeout"
assert_file_contains "${args}" "45m"
# 従量・API キー経路へ切り替わり得る環境変数は渡さない
for key in GEMINI_API_KEY GOOGLE_API_KEY GOOGLE_GENAI_USE_VERTEXAI GOOGLE_APPLICATION_CREDENTIALS \
  AGY_ADC_AUTH AGY_ACCOUNT AGY_LLM_GATEWAY_URL AGY_LLM_GATEWAY_MODELS AGY_BUSINESS_PAYGO_TIER; do
  assert_file_not_contains "${tmp}/log-r1/env" "${key}="
done
assert_file_contains "${tmp}/log-r1/env" "KEEP_ME=yes"
[[ "$(cat "${tmp}/log-r1/cwd")" == "${work}" ]] || fail "agy should run in workdir"
run_dir="${out}/novel-job/r1"
assert_file_contains "${run_dir}/stdout.log" "novel written"
assert_file_contains "${run_dir}/last-message.md" "novel written"
assert_file_contains "${run_dir}/metadata.env" "runner=agy"
assert_file_contains "${run_dir}/metadata.env" "model=gemini-4-hydrogen-medium"
assert_file_contains "${run_dir}/summary.edn" ' :runner "agy"'
assert_file_contains "${run_dir}/summary.edn" ' :status :ok'

# 例2: bypass=false では権限自動承認を付けず、model 未指定なら --model を付けない
write_selector false ""
run_job r2 CODEX_CRON_AGY_PRINT_TIMEOUT=10m >"${tmp}/r2.out" || fail "agy run without model should succeed"
assert_file_not_contains "${tmp}/log-r2/args" "--dangerously-skip-permissions"
assert_file_not_contains "${tmp}/log-r2/args" "--model"
assert_file_contains "${tmp}/log-r2/args" "10m"

# 例3: agy の失敗は exit code と :status :error で残る
write_selector true gemini-4-hydrogen-medium
set +e
run_job r3 AGY_FAKE_EXIT=3 >"${tmp}/r3.out"
code=$?
set -e
[[ "${code}" -eq 3 ]] || fail "agy failure should propagate exit 3, got ${code}"
assert_file_contains "${out}/novel-job/r3/summary.edn" ' :status :error'

# 例4: profile は codex runner 専用
set +e
run_job r4 CODEX_CRON_PROFILE=p >"${tmp}/r4.out" 2>"${tmp}/r4.err"
code=$?
set -e
[[ "${code}" -eq 2 ]] || fail "profile with agy should exit 2, got ${code}"

echo "codex cron agy runner tests passed"
