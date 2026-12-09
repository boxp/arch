#!/usr/bin/env bash
# BOXP-1170: decision time inputs for one planned reboot check (spec §1, §3 G1/G7).
# Usage: planned-reboot-inputs.sh <kind>:<phase> <now-epoch> <report-path>
# Prints the extra vars JSON for ansible/playbooks/planned-reboot.yml. Times are JST; the window W starts at
# 13:00 JST today (window) or tomorrow (notice).
set -euo pipefail
run="$1"
now="$2"
report="$3"
kind=${run%%:*}
phase=${run##*:}
case "$kind:$phase" in
  worker:notice | worker:window | control-plane:notice | control-plane:window) ;;
  *)
    echo "invalid run: $run" >&2
    exit 1
    ;;
esac
jst() { TZ=Asia/Tokyo date "$@"; }
weekday=$(jst -d "@${now}" +%u)
minutes=$((10#$(jst -d "@${now}" +%H) * 60 + 10#$(jst -d "@${now}" +%M)))
today=$(jst -d "@${now}" +%F)
if [ "$phase" = notice ]; then
  window_date=$(jst -d "${today} +1 day" +%F)
else
  window_date=$today
fi
window_epoch=$(jst -d "${window_date} 13:00" +%s)
jq -n --arg kind "$kind" --arg phase "$phase" --argjson weekday "$weekday" \
  --argjson minutes "$minutes" --arg today "$today" --argjson wepoch "$window_epoch" \
  --arg wdate "$window_date" --arg report "$report" \
  '{planned_reboot_kind: $kind, planned_reboot_phase: $phase,
    planned_reboot_in_now_weekday: $weekday, planned_reboot_in_now_minutes: $minutes,
    planned_reboot_in_now_date: $today, planned_reboot_in_window_epoch: $wepoch,
    planned_reboot_in_window_date: $wdate, planned_reboot_report_path: $report}'
