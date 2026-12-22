#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
RUNNER="${ROOT_DIR}/docker/codex-workspace/recurring-events/recurring_events.bb"
CRON_RUNNER="${ROOT_DIR}/docker/codex-workspace/cron/run-codex-cron.sh"
CRON_SELECTOR="${ROOT_DIR}/docker/codex-workspace/cron/select-codex-cron-job.bb"

fail() {
  echo "error: $*" >&2
  exit 1
}

assert_contains() {
  local haystack="$1"
  local needle="$2"
  grep -Fq "$needle" <<<"${haystack}" || fail "expected output to contain: ${needle}"
}

assert_not_contains() {
  local haystack="$1"
  local needle="$2"
  ! grep -Fq "$needle" <<<"${haystack}" || fail "expected output not to contain: ${needle}"
}

tmp="$(mktemp -d)"
trap 'rm -rf "${tmp}"' EXIT
vault="${tmp}/vault"
mkdir -p "${vault}/Infrastructure/Recurring Events/Events" "${vault}/Tickets" "${vault}/Boards"

cat >"${vault}/Boards/Task Board.md" <<'BOARD'
# Task Board

## Backlog

- [ ] [[Tickets/BOXP-8|BOXP-8: Stale card]] #ticket status::backlog priority::medium occurrence::stale-card:2026-07-08

## Ready

## In Progress

## Blocked

## Review

## Done
BOARD

cat >"${vault}/Tickets/BOXP-1.md" <<'TICKET'
---
id: BOXP-1
---
TICKET

cat >"${vault}/Tickets/BOXP-9.md" <<'TICKET'
---
id: BOXP-9
---

- occurrence-key: needs-check:2026-07-08
TICKET

cat >"${vault}/Infrastructure/Recurring Events/state.edn" <<'STATE'
{:version 1 :created-occurrences {"already-created:2026-07-08" {:event-id "already-created" :scheduled-date "2026-07-08" :created-ticket "BOXP-1" :created-at "2026-07-01T00:00:00Z" :source-file "test"}}}
STATE

cat >"${vault}/Infrastructure/Recurring Events/Events/cron.md" <<'EVENT'
---
id: kubernetes-upgrade-planning
title: Kubernetes upgrade planning
description: Kubernetes minor upgrade planning.
enabled: true
schedule:
  type: cron
  value: "0 9 1 */3 *"
time-zone: Asia/Tokyo
lead-days: 21
priority: medium
project: BOXP
repo: boxp/arch
initial-lane: Backlog
ticket-template:
  title: "Kubernetes upgrade planning: {{scheduled-date}}"
---

## Draft

## Ticket Template

## Summary

Kubernetes upgrade planning.

## Acceptance Criteria

- [ ] Plan is ready.

## Context

Generated from recurring event.

## Plan

- [ ] Check versions.

## Notes
EVENT

cat >"${vault}/Infrastructure/Recurring Events/Events/occurrence.md" <<'EVENT'
---
id: tax-return-preparation
title: Tax return preparation
description: Prepare tax return.
enabled: true
schedule:
  type: occurrences
  items:
    - key: "2026"
      scheduled-date: 2027-02-01
      target-period: "2026 tax year"
      title-suffix: "2026年分"
time-zone: Asia/Tokyo
lead-days: 45
priority: high
project: BOXP
initial-lane: Backlog
ticket-template:
  title: "Tax return preparation: {{title-suffix}}"
---

## Draft

## Ticket Template

## Summary

Prepare tax return from custom template.

## Acceptance Criteria

- [ ] Filed.

## Context

Generated from recurring event.

## Plan

- [ ] Collect documents.

## Notes
EVENT

cat >"${vault}/Infrastructure/Recurring Events/Events/already.md" <<'EVENT'
---
id: already-created
title: Already created
description: Already created event.
enabled: true
schedule:
  type: cron
  value: "0 9 8 7 *"
time-zone: Asia/Tokyo
lead-days: 0
priority: medium
project: BOXP
initial-lane: Backlog
ticket-template:
  title: "Already {{scheduled-date}}"
---

## Draft
## Ticket Template
## Summary
Already.
## Acceptance Criteria
- [ ] Done.
## Context
Already.
## Plan
- [ ] Done.
## Notes
EVENT

cat >"${vault}/Infrastructure/Recurring Events/Events/default-body.md" <<'EVENT'
---
id: default-body
title: Default body
description: Default body description.
enabled: true
schedule:
  type: cron
  value: "0 9 15 6 *"
time-zone: Asia/Tokyo
lead-days: 5
priority: medium
project: BOXP
initial-lane: Backlog
ticket-template:
  title: "Default body {{scheduled-date}}"
---

## Draft

## Notes
EVENT

cat >"${vault}/Infrastructure/Recurring Events/Events/invalid.md" <<'EVENT'
---
id: invalid-event
title: Invalid
enabled: true
schedule:
  type: rrule
time-zone: Asia/Tokyo
lead-days: -1
priority: medium
project: BOXP
initial-lane: Later
ticket-template:
  title: Invalid
---
EVENT

cat >"${vault}/Infrastructure/Recurring Events/Events/invalid-cron-token.md" <<'EVENT'
---
id: invalid-cron-token
title: Invalid cron token
description: Invalid cron token.
enabled: true
schedule:
  type: cron
  value: "0 9 * JAN *"
time-zone: Asia/Tokyo
lead-days: 1
priority: medium
project: BOXP
initial-lane: Backlog
ticket-template:
  title: Invalid cron token
---
EVENT

cat >"${vault}/Infrastructure/Recurring Events/Events/blank-required-fields.md" <<'EVENT'
---
id:
title:
description:
enabled: true
schedule:
  type: cron
  value: "0 9 8 7 *"
time-zone:
lead-days: 0
priority:
project:
initial-lane: Backlog
ticket-template:
  title:
---
EVENT

cat >"${vault}/Infrastructure/Recurring Events/Events/blank-enabled.md" <<'EVENT'
---
id: blank-enabled
title: Blank enabled
description: Blank enabled should be invalid.
enabled:
schedule:
  type: cron
  value: "0 9 8 7 *"
time-zone: Asia/Tokyo
lead-days: 0
priority: medium
project: BOXP
initial-lane: Backlog
ticket-template:
  title: Blank enabled
---
EVENT

cat >"${vault}/Infrastructure/Recurring Events/Events/non-boolean-enabled.md" <<'EVENT'
---
id: non-boolean-enabled
title: Non boolean enabled
description: Non boolean enabled should be invalid.
enabled: yes
schedule:
  type: cron
  value: "0 9 8 7 *"
time-zone: Asia/Tokyo
lead-days: 0
priority: medium
project: BOXP
initial-lane: Backlog
ticket-template:
  title: Non boolean enabled
---
EVENT

cat >"${vault}/Infrastructure/Recurring Events/Events/missing-frontmatter.md" <<'EVENT'
# Missing frontmatter

This malformed event note should not stop the whole dry-run.
EVENT

cat >"${vault}/Infrastructure/Recurring Events/Events/unclosed-frontmatter.md" <<'EVENT'
---
id: unclosed-frontmatter
title: Unclosed frontmatter
description: This malformed event note should be reported as invalid.
enabled: true
EVENT

cat >"${vault}/Infrastructure/Recurring Events/Events/invalid-occurrence-missing-date.md" <<'EVENT'
---
id: invalid-occurrence-missing-date
title: Invalid occurrence missing date
description: Invalid occurrence item.
enabled: true
schedule:
  type: occurrences
  items:
    - key: "x"
    - scheduled-date: 2026-07-08
      target-period: "test"
      title-suffix: "test"
time-zone: Asia/Tokyo
lead-days: 0
priority: medium
project: BOXP
initial-lane: Backlog
ticket-template:
  title: Invalid occurrence missing date
---
EVENT

cat >"${vault}/Infrastructure/Recurring Events/Events/invalid-occurrence-bad-date.md" <<'EVENT'
---
id: invalid-occurrence-bad-date
title: Invalid occurrence bad date
description: Invalid occurrence item.
enabled: true
schedule:
  type: occurrences
  items:
    - key: "x"
      scheduled-date: 2026-99-99
      target-period: "test"
      title-suffix: "test"
time-zone: Asia/Tokyo
lead-days: 0
priority: medium
project: BOXP
initial-lane: Backlog
ticket-template:
  title: Invalid occurrence bad date
---
EVENT

cat >"${vault}/Infrastructure/Recurring Events/Events/disabled.md" <<'EVENT'
---
id: disabled-event
title: Disabled
description: Disabled event.
enabled: false
schedule:
  type: cron
  value: "0 9 8 7 *"
time-zone: Asia/Tokyo
lead-days: 0
priority: medium
project: BOXP
initial-lane: Backlog
ticket-template:
  title: Disabled
---
EVENT

cat >"${vault}/Infrastructure/Recurring Events/Events/needs-check.md" <<'EVENT'
---
id: needs-check
title: Needs check
description: Existing ticket without state.
enabled: true
schedule:
  type: cron
  value: "0 9 8 7 *"
time-zone: Asia/Tokyo
lead-days: 0
priority: medium
project: BOXP
initial-lane: Backlog
ticket-template:
  title: Needs check
---
EVENT

cat >"${vault}/Infrastructure/Recurring Events/Events/stale-card.md" <<'EVENT'
---
id: stale-card
title: Stale card
description: Existing card without state.
enabled: true
schedule:
  type: cron
  value: "0 9 8 7 *"
time-zone: Asia/Tokyo
lead-days: 0
priority: medium
project: BOXP
initial-lane: Backlog
ticket-template:
  title: Stale card
---
EVENT

out="$(bb "${RUNNER}" --vault "${vault}" --today 2026-06-10 dry-run)"
assert_contains "${out}" $'candidate	kubernetes-upgrade-planning	kubernetes-upgrade-planning:2026-07-01'
assert_not_contains "${out}" 'kubernetes-upgrade-planning:2026-07-02'
assert_contains "${out}" $'candidate	default-body	default-body:2026-06-15'
default_block="$(sed -n '/# BOXP-N: Default body 2026-06-15/,/- dry-run:/p' <<<"${out}")"
[[ "$(grep -Fc '元イベントファイル' <<<"${default_block}")" == "1" ]] || fail "default ticket metadata was duplicated"
assert_contains "${out}" $'not-yet	tax-return-preparation'
assert_contains "${out}" $'invalid	invalid-event'
assert_contains "${out}" $'invalid	invalid-occurrence-missing-date'
assert_contains "${out}" 'schedule.items[0].scheduled-date is required'
assert_contains "${out}" 'schedule.items[0].target-period is required'
assert_contains "${out}" 'schedule.items[0].title-suffix is required'
assert_contains "${out}" 'schedule.items[1].key is required'
assert_contains "${out}" $'invalid	invalid-occurrence-bad-date'
assert_contains "${out}" 'schedule.items[0].scheduled-date must be YYYY-MM-DD'
assert_contains "${out}" $'invalid	invalid-cron-token'
assert_contains "${out}" 'schedule.value must be a valid 5-field cron'
assert_contains "${out}" $'invalid	blank-required-fields'
assert_contains "${out}" 'id must not be blank'
assert_contains "${out}" 'title must not be blank'
assert_contains "${out}" 'description must not be blank'
assert_contains "${out}" 'time-zone must not be blank'
assert_contains "${out}" 'priority must not be blank'
assert_contains "${out}" 'project must not be blank'
assert_contains "${out}" 'ticket-template.title must not be blank'
assert_contains "${out}" $'invalid	blank-enabled'
assert_contains "${out}" $'invalid	non-boolean-enabled'
assert_contains "${out}" 'enabled must be true or false'
assert_contains "${out}" $'invalid	missing-frontmatter'
assert_contains "${out}" 'event note is missing YAML frontmatter'
assert_contains "${out}" $'invalid	unclosed-frontmatter'
assert_contains "${out}" 'event note frontmatter is not closed'

cat >"${vault}/Infrastructure/Recurring Events/Events/invalid-cron-range.md" <<'EVENT'
---
id: invalid-cron-range
title: Invalid cron range
description: Invalid cron range.
enabled: true
schedule:
  type: cron
  value: "0 99 * * *"
time-zone: Asia/Tokyo
lead-days: 1
priority: medium
project: BOXP
initial-lane: Backlog
ticket-template:
  title: Invalid cron range
---
EVENT
out="$(bb "${RUNNER}" --vault "${vault}" --today 2026-06-10 dry-run)"
assert_contains "${out}" $'invalid	invalid-cron-range'
assert_contains "${out}" 'schedule.value must be a valid 5-field cron'

out="$(bb "${RUNNER}" --vault "${vault}" --today 2026-12-20 dry-run)"
assert_contains "${out}" $'candidate	tax-return-preparation	tax-return-preparation:2026'
assert_contains "${out}" "Tax return preparation: 2026年分"

out="$(bb "${RUNNER}" --vault "${vault}" --today 2026-07-08 dry-run)"
assert_contains "${out}" $'already-created	already-created	already-created:2026-07-08'
assert_contains "${out}" $'disabled	disabled-event'
assert_contains "${out}" $'needs-human-check	needs-check	needs-check:2026-07-08'
assert_contains "${out}" $'needs-human-check	stale-card	stale-card:2026-07-08'

out="$(bb "${RUNNER}" --vault "${vault}" --today 2026-12-20 apply)"
assert_contains "${out}" $'created	BOXP-10	Backlog	Kubernetes upgrade planning: 2027-01-01'
assert_contains "${out}" $'created	BOXP-11	Backlog	Tax return preparation: 2026年分'
grep -Fq '[[Tickets/BOXP-11|BOXP-11: Tax return preparation: 2026年分]] #ticket status::backlog priority::high occurrence::tax-return-preparation:2026' "${vault}/Boards/Task Board.md" || fail "board card was not inserted"
grep -Fq 'occurrence-key: tax-return-preparation:2026' "${vault}/Tickets/BOXP-11.md" || fail "ticket metadata missing"
grep -Fq 'Prepare tax return from custom template.' "${vault}/Tickets/BOXP-11.md" || fail "ticket template body was not preserved"
grep -Fq '## Summary' "${vault}/Tickets/BOXP-11.md" || fail "ticket headings were not normalized"
grep -Fq '"tax-return-preparation:2026"' "${vault}/Infrastructure/Recurring Events/state.edn" || fail "state not updated"

# BOXP-1245: 既存票の見分け方。期待値は vault の Projects/recurring-events/spec.md 決まり 5・6 と例の表から取る。
detect_key='weekly-audit:2030-01-07'
make_detect_vault() {
  local v="$1"
  mkdir -p "${v}/Infrastructure/Recurring Events/Events" "${v}/Tickets" "${v}/Boards"
  printf '# Task Board\n\n## Backlog\n\n## Ready\n\n## Done\n' >"${v}/Boards/Task Board.md"
  printf '{:version 1 :created-occurrences {}}\n' >"${v}/Infrastructure/Recurring Events/state.edn"
  cat >"${v}/Infrastructure/Recurring Events/Events/weekly-audit.md" <<'EVENT'
---
id: weekly-audit
title: Weekly audit
description: Weekly audit.
enabled: true
schedule:
  type: cron
  value: "0 0 * * 1"
time-zone: Asia/Tokyo
lead-days: 0
priority: medium
project: BOXP
initial-lane: Ready
ticket-template:
  title: "Weekly audit {{scheduled-date}}"
---

## Ticket Template

## Context

- 元イベントファイル: {{source-file}}
- occurrence: {{occurrence-key}}

## Notes
EVENT
}
detect_failures=0
# check_detect <名前> <期待 status> <票の本文行> <Board の Backlog に足す行>
check_detect() {
  local name="$1" expected="$2" ticket_line="$3" board_line="$4"
  local v="${tmp}/detect-${name}" got
  make_detect_vault "${v}"
  printf -- '---\nid: BOXP-3\n---\n\n## Notes\n\n%s\n' "${ticket_line}" >"${v}/Tickets/BOXP-3.md"
  printf '# Task Board\n\n## Backlog\n\n%s\n\n## Ready\n\n## Done\n' "${board_line}" >"${v}/Boards/Task Board.md"
  got="$(bb "${RUNNER}" --vault "${v}" --today 2030-01-07 dry-run | head -n 1)"
  if [[ "${got}" != "${expected}"$'\tweekly-audit\t'"${detect_key}" ]]; then
    echo "error: detect ${name}: expected ${expected}, got: ${got}" >&2
    detect_failures=$((detect_failures + 1))
  fi
}
card='- [ ] [[Tickets/BOXP-3|BOXP-3: Audit]] #ticket status::backlog priority::medium'
check_detect ticket-line needs-human-check "- occurrence-key: ${detect_key}" "${card}"
check_detect ticket-line-trailing-space needs-human-check "- occurrence-key: ${detect_key}  " "${card}"
check_detect card-token needs-human-check '- memo' "${card} occurrence::${detect_key} repo::boxp/arch"
check_detect card-token-done needs-human-check '- memo' "${card/\[ \]/[x]} occurrence::${detect_key}"
check_detect notes-mention candidate "- 2030-01-06: ${detect_key} が candidate と確認" "${card}"
check_detect notes-midline candidate "- 調査: occurrence-key: ${detect_key} を確認" "${card}"
check_detect ticket-longer-key candidate "- occurrence-key: ${detect_key}-extra" "${card}"
check_detect card-title candidate '- memo' "- [ ] [[Tickets/BOXP-3|BOXP-3: occurrence::${detect_key} の調査]] #ticket status::backlog"
check_detect board-non-card candidate '- memo' "メモ: occurrence::${detect_key} を確認"
check_detect card-longer-key candidate '- memo' "${card} occurrence::${detect_key}-extra"
[[ "${detect_failures}" == "0" ]] || fail "existing-ticket detection: ${detect_failures} case(s) failed"

# Notes に key があるだけなら apply でも起票される (lock の中の再確認も同じ判定)
detect_vault="${tmp}/detect-notes-mention"
out="$(bb "${RUNNER}" --vault "${detect_vault}" --today 2030-01-07 apply)"
assert_contains "${out}" $'created\tBOXP-4\tReady\tWeekly audit 2030-01-07'
# Template が元イベントファイルを自前で書いていても、生成票は決まり 5 の行を 1 つ持つ
[[ "$(grep -Fxc -- "- occurrence-key: ${detect_key}" "${detect_vault}/Tickets/BOXP-4.md")" == "1" ]] || fail "generated ticket lacks the occurrence-key line"
# 票だけ書けて Board と state が残らなかった場合も、次回に見つけて二重起票しない
printf '{:version 1 :created-occurrences {}}\n' >"${detect_vault}/Infrastructure/Recurring Events/state.edn"
printf '# Task Board\n\n## Backlog\n\n## Ready\n\n## Done\n' >"${detect_vault}/Boards/Task Board.md"
out="$(bb "${RUNNER}" --vault "${detect_vault}" --today 2030-01-07 apply)"
assert_contains "${out}" $'needs-human-check\tweekly-audit\t'"${detect_key}"
[[ ! -e "${detect_vault}/Tickets/BOXP-5.md" ]] || fail "duplicate ticket was created"

seed_vault="${tmp}/seed-vault"
mkdir -p "${seed_vault}"
cp -R "${ROOT_DIR}/docker/codex-workspace/recurring-events/vault-seed/." "${seed_vault}/"
[[ -f "${seed_vault}/Infrastructure/Recurring Events/README.md" ]] || fail "seed README missing"
[[ -f "${seed_vault}/Templates/Recurring Event.md" ]] || fail "seed template missing"
[[ -f "${seed_vault}/Infrastructure/Codex Cron/prompts/recurring-events.md" ]] || fail "seed cron prompt missing"
grep -Fq ':id "recurring-events-dry-run"' "${seed_vault}/Infrastructure/Codex Cron/jobs.edn" || fail "seed cron job missing"
grep -Fq ':enabled false' "${seed_vault}/Infrastructure/Codex Cron/jobs.edn" || fail "seed cron job must start disabled"
! grep -Fq ':output-root' "${seed_vault}/Infrastructure/Codex Cron/jobs.edn" || fail "seed cron job output root must follow selected cron root"
# BOXP-487: model 追従の日次 tick は agent なしの command job として seed から登録される
model_job="$(bb -e '(let [j (first (filter #(= "model-updates" (:id %)) (:jobs (clojure.edn/read-string (slurp (first *command-line-args*))))))] (println (:enabled j) (:runner j) (:command j)))' "${seed_vault}/Infrastructure/Codex Cron/jobs.edn")"
[[ "${model_job}" == "true command bb /opt/codex-workspace/model-updates/model_updates.bb tick" ]] || fail "seed model-updates job mismatch: ${model_job}"
[[ -f "${ROOT_DIR}/docker/codex-workspace/model-updates/model_updates.bb" ]] || fail "model-updates command target missing"
# BOXP-1209: 現行仕様索引の定期検査も agent なしの command job として seed から登録され、同時実行は flock で 1 本に絞る
index_job="$(bb -e '(let [j (first (filter #(= "spec-index-watch" (:id %)) (:jobs (clojure.edn/read-string (slurp (first *command-line-args*))))))] (println (:enabled j) (:runner j) (:schedule j) (:command j)))' "${seed_vault}/Infrastructure/Codex Cron/jobs.edn")"
[[ "${index_job}" == "true command 37 21 * * * flock -n /home/boxp/.codex-task-board/spec-index-watch.lock bb /opt/codex-workspace/task-board/spec_index_watch.bb tick" ]] || fail "seed spec-index-watch job mismatch: ${index_job}"
[[ -f "${ROOT_DIR}/docker/codex-workspace/task-board/spec_index_watch.bb" ]] || fail "spec-index-watch command target missing"
# BOXP-858: 遅い CI の週次棚卸しも agent なしの command job として seed から登録され、同時実行は flock で 1 本に絞る
ci_job="$(bb -e '(let [j (first (filter #(= "ci-weekly-inventory" (:id %)) (:jobs (clojure.edn/read-string (slurp (first *command-line-args*))))))] (println (:enabled j) (:runner j) (:schedule j) (:time-zone j) (:command j)))' "${seed_vault}/Infrastructure/Codex Cron/jobs.edn")"
[[ "${ci_job}" == "true command 25 9,15,21 * * * Asia/Tokyo flock -n /home/boxp/.codex-task-board/ci-inventory.lock bb -Xmx512m /opt/codex-workspace/ci-inventory/ci_inventory.bb tick" ]] || fail "seed ci-weekly-inventory job mismatch: ${ci_job}"
[[ -f "${ROOT_DIR}/docker/codex-workspace/ci-inventory/ci_inventory.bb" ]] || fail "ci-weekly-inventory command target missing"
# seed の model-updates job は prompt file なしで selector と cron runner を通り command を実行する
# (CI には /home/boxp が無いため、実行確認用の複製では command と workdir だけを差し替える)
[[ ! -e "${seed_vault}/Infrastructure/Codex Cron/prompts/model-updates.md" ]] || fail "model-updates must not need a prompt file"
selected="$(CODEX_CRON_ROOT="${seed_vault}/Infrastructure/Codex Cron" bb "${ROOT_DIR}/docker/codex-workspace/cron/select-codex-cron-job.bb" model-updates)" || fail "selector rejected seed model-updates job"
grep -Fxq "CODEX_CRON_RUNNER='command'" <<<"${selected}" || fail "selector runner mismatch: ${selected}"
grep -Fxq "CODEX_CRON_COMMAND='bb /opt/codex-workspace/model-updates/model_updates.bb tick'" <<<"${selected}" || fail "selector command mismatch: ${selected}"
cron_exec_root="${tmp}/cron-exec"
mkdir -p "${cron_exec_root}"
bb -e '(let [[src dst dst-dir] *command-line-args* r (clojure.edn/read-string (slurp src))] (spit dst (pr-str (update r :jobs (fn [js] (mapv #(if (= "model-updates" (:id %)) (assoc % :command "echo model-updates-ran" :workdir dst-dir) %) js))))))' \
  "${seed_vault}/Infrastructure/Codex Cron/jobs.edn" "${cron_exec_root}/jobs.edn" "${cron_exec_root}"
CODEX_CRON_ROOT="${cron_exec_root}" CODEX_CRON_SELECTOR="${ROOT_DIR}/docker/codex-workspace/cron/select-codex-cron-job.bb" CODEX_CRON_RUN_ID=t1 \
  bash "${ROOT_DIR}/docker/codex-workspace/cron/run-codex-cron.sh" model-updates >/dev/null || fail "cron runner failed for command job"
grep -Fxq "model-updates-ran" "${cron_exec_root}/runs/model-updates/t1/stdout.log" || fail "command job did not run"
out="$(bb "${RUNNER}" --vault "${seed_vault}" --today 2026-12-20 dry-run)"
assert_contains "${out}" $'candidate	kubernetes-upgrade-planning	kubernetes-upgrade-planning:2027-01-01'
assert_contains "${out}" $'candidate	tax-return-preparation	tax-return-preparation:2026'

if command -v sudo >/dev/null && sudo -n true 2>/dev/null; then
  if ! getent passwd boxp >/dev/null; then
    sudo useradd -m -s /bin/bash boxp
  fi

  entrypoint_vault="${tmp}/entrypoint-vault"
  chmod 0755 "${tmp}"
  sudo install -d -o boxp -g boxp -m 0755 "${entrypoint_vault}"
  # 既存 registry に別 job と無効化済みの seed job があっても、足りない seed job だけを 1 回足す
  sudo -u boxp install -d -m 0755 "${entrypoint_vault}/Infrastructure/Codex Cron"
  printf '%s\n' '{:version 1 :jobs [{:id "existing" :enabled true :runner "command" :command "true" :schedule "0 * * * *"} {:id "recurring-events-dry-run" :enabled false :schedule "1 2 * * *"}]}' |
    sudo -u boxp tee "${entrypoint_vault}/Infrastructure/Codex Cron/jobs.edn" >/dev/null
  sudo env \
    CODEX_TASK_BOARD_VAULT="${entrypoint_vault}" \
    CODEX_WORKSPACE_RECURRING_EVENTS_SEED="${ROOT_DIR}/docker/codex-workspace/recurring-events/vault-seed" \
    CODEX_WORKSPACE_ENTRYPOINT_SEED_ONLY=1 \
    bash "${ROOT_DIR}/docker/codex-workspace/entrypoint.sh"

  sudo env \
    CODEX_TASK_BOARD_VAULT="${entrypoint_vault}" \
    CODEX_WORKSPACE_RECURRING_EVENTS_SEED="${ROOT_DIR}/docker/codex-workspace/recurring-events/vault-seed" \
    CODEX_WORKSPACE_ENTRYPOINT_SEED_ONLY=1 \
    bash "${ROOT_DIR}/docker/codex-workspace/entrypoint.sh"
  merged="$(sudo cat "${entrypoint_vault}/Infrastructure/Codex Cron/jobs.edn" | bb -e '(let [jobs (:jobs (clojure.edn/read-string (slurp *in*)))] (println (mapv :id jobs) (:schedule (first (filter #(= "recurring-events-dry-run" (:id %)) jobs)))))')"
  [[ "${merged}" == '[existing recurring-events-dry-run model-updates site-refresh spec-index-watch ci-weekly-inventory] 1 2 * * *' ]] || fail "entrypoint cron seed merge mismatch: ${merged}"

  for path in \
    "${entrypoint_vault}/Infrastructure" \
    "${entrypoint_vault}/Infrastructure/Recurring Events" \
    "${entrypoint_vault}/Infrastructure/Recurring Events/Events" \
    "${entrypoint_vault}/Infrastructure/Codex Cron" \
    "${entrypoint_vault}/Infrastructure/Codex Cron/prompts" \
    "${entrypoint_vault}/Templates"; do
    [[ "$(stat -c '%U:%G' "${path}")" == "boxp:boxp" ]] || fail "entrypoint seed directory owner mismatch: ${path}"
  done
  sudo rm -rf "${entrypoint_vault}"
else
  echo "warning: skipping entrypoint seed ownership test because passwordless sudo is unavailable" >&2
fi

fake_bin="${tmp}/fake-bin"
mkdir -p "${fake_bin}"
cat >"${fake_bin}/codex" <<'FAKE_CODEX'
#!/usr/bin/env bash
set -euo pipefail
last_message=""
while [[ "$#" -gt 0 ]]; do
  case "$1" in
    --output-last-message)
      last_message="$2"
      shift 2
      ;;
    *)
      shift
      ;;
  esac
done
cat >/dev/null
if [[ -n "${last_message}" ]]; then
  printf 'fake codex completed\n' >"${last_message}"
fi
printf '{"event":"fake"}\n'
FAKE_CODEX
chmod +x "${fake_bin}/codex"

custom_vault="${tmp}/custom-vault"
custom_cron_root="${custom_vault}/Infrastructure/Codex Cron"
mkdir -p "${custom_cron_root}/prompts"
cat >"${custom_cron_root}/jobs.edn" <<'JOBS'
{:version 1
 :jobs [{:id "custom-root-job"
         :enabled true
         :prompt-file "prompts/custom-root-job.md"
         :workdir "/tmp"}]}
JOBS
printf 'custom vault prompt\n' >"${custom_cron_root}/prompts/custom-root-job.md"
PATH="${fake_bin}:${PATH}" \
  CODEX_TASK_BOARD_VAULT="${custom_vault}" \
  CODEX_CRON_SELECTOR="${CRON_SELECTOR}" \
  CODEX_CRON_RUN_ID="custom-vault-run" \
  bash "${CRON_RUNNER}" custom-root-job >/dev/null
[[ -f "${custom_cron_root}/runs/custom-root-job/custom-vault-run/summary.edn" ]] || fail "custom vault cron root was not used"

override_cron_root="${tmp}/override-cron-root"
mkdir -p "${override_cron_root}/prompts"
cat >"${override_cron_root}/jobs.edn" <<'JOBS'
{:version 1
 :jobs [{:id "override-root-job"
         :enabled true
         :prompt-file "prompts/override-root-job.md"
         :workdir "/tmp"}]}
JOBS
printf 'override prompt\n' >"${override_cron_root}/prompts/override-root-job.md"
PATH="${fake_bin}:${PATH}" \
  CODEX_TASK_BOARD_VAULT="${custom_vault}" \
  CODEX_CRON_ROOT="${override_cron_root}" \
  CODEX_CRON_SELECTOR="${CRON_SELECTOR}" \
  CODEX_CRON_RUN_ID="override-run" \
  bash "${CRON_RUNNER}" override-root-job >/dev/null
[[ -f "${override_cron_root}/runs/override-root-job/override-run/summary.edn" ]] || fail "CODEX_CRON_ROOT override was not used"
[[ ! -e "${custom_cron_root}/runs/override-root-job" ]] || fail "CODEX_CRON_ROOT did not override CODEX_TASK_BOARD_VAULT"

echo "recurring events tests passed"
