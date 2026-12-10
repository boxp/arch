#!/usr/bin/env bash
# BOXP-1003: ロックモデルの空虚性・到達性・期待結果の検査を、正常モデルと意図的に壊した合成モデルで比べる。
# 必須 CI ではない。runner や lock-model/ 本体は変えない（変異は一時ディレクトリのコピーだけ）。
#   bash tests/codex-workspace/lock-model-vacuity/run.sh [OUT_DIR] [VARIANT...]
# 要るもの: Lean 4.36.0（elan なら lean-toolchain が選ぶ）、bb、gzip。
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
model_dir="$here/../lock-model"
out=${1:-$(mktemp -d)}; shift || true
mkdir -p "$out"
variants=("$@")
[ ${#variants[@]} -gt 0 ] || variants=(base M1 M2 M3 M4 M5 M6)

# 変異: 名前 -> perl 置換（-0 で全体に 1 回）。置換が効かなければ失敗させる。
mutate() {
  local v=$1 f=$2
  case $v in
    base) return 0 ;;
    # M1 取得を常に拒否する（何もしないモデル。安全性の定理は空虚に通る）
    M1) perl -0pi -e 's/  \| \.acquire r =>\n    if accepting \(ownOf s r\) then/  | .acquire r =>\n    if False ∧ accepting (ownOf s r) then/' "$f" ;;
    # M2 期限内でも他 owner の lock を上書きして取る
    M2) perl -0pi -e 's/\| some l => if stale s l ∧ ¬ mine s r l then grant s r else s/| some l => if ¬ mine s r l then grant s r else s/' "$f" ;;
    # M3 期限の境界ずれ（ちょうど 180 秒で期限切れにする。定義のずれ）
    M3) perl -0pi -e 's/s\.clock - l\.hb > staleAfter/s.clock - l.hb ≥ staleAfter/' "$f" ;;
    # M4 規則 1 の定理に、既存の前提と矛盾する前提を足す（前提矛盾で空虚に通る）
    M4) perl -0pi -e 's/\(h : s\.lock = some l\) \(hf : ¬ stale s l\)\n/(h : s.lock = some l) (hf : ¬ stale s l) (hx : stale s l)\n/' "$f" ;;
    # M5 規則 1 の定理に、矛盾はしないが到達できない前提（heartbeat が未来）を足す
    M5) perl -0pi -e 's/\(h : s\.lock = some l\) \(hf : ¬ stale s l\)\n/(h : s.lock = some l) (hf : ¬ stale s l) (hx : l.hb > s.clock)\n/' "$f" ;;
    # M6 要求とのずれ: 再起動が他 owner の期限内 lock も消すモデルにし、規則 1 の定理から再起動の結論を外す
    M6) perl -0pi -e 's/let s2 := sweep \(recoverMarker s1 \(other r\) false\) r/let s2 := { (recoverMarker s1 (other r) false) with lock := none }/; s/\(step s \(\.recover r\)\)\.lock = some l\n      ∧ \(step s \(\.restart r\)\)\.lock = some l := by/(step s (.recover r)).lock = some l := by/; s/refine ⟨\?_, \?_, \?_⟩ <;> cases r <;> cases o <;> unfold_model <;> grind\n/refine ⟨?_, ?_⟩ <;> cases r <;> cases o <;> unfold_model <;> grind\n/' "$f" ;;
    *) echo "unknown variant $v" >&2; return 1 ;;
  esac
  if cmp -s "$model_dir/LockModel.lean" "$f"; then echo "mutation $v did not apply" >&2; return 1; fi
}

# 人が書いた期待結果を Lean の #eval 行にする
oracle_evals() {
  grep -v '^#' "$here/oracle.txt" | while IFS='|' read -r id ops exp _; do
    printf '#eval if oracleLine "%s" == "%s|%s" then "ORACLE:%s:ok" else "ORACLE:%s:NG got=" ++ oracleLine "%s"\n' "$ops" "$ops" "$exp" "$id" "$id" "$ops"
  done
}

printf 'variant\tlean_sec\ttheorem_errors\tfailed_decls\tvac_raw_atp_style\tvac_contradictory\tvac_unreachable_good\twitness_errors\toracle_ng_model\ttraces_differ\treplay_mismatch\tgen_replay_sec\tharness_errors\n' > "$out/summary.tsv"
for v in "${variants[@]}"; do
  d="$out/$v"; mkdir -p "$d"
  cp "$model_dir/LockModel.lean" "$d/LockModel.lean"
  mutate "$v" "$d/LockModel.lean" || exit 1
  diff -u "$model_dir/LockModel.lean" "$d/LockModel.lean" > "$d/mutation.diff" || true
  { echo 'import Lean'; cat "$d/LockModel.lean" "$here/Checks.lean"; oracle_evals; } > "$d/C.lean"
  model_lines=$(( $(wc -l < "$d/LockModel.lean") + 1 ))
  t0=$(date +%s)
  (cd "$here" && timeout 1800 lean "$d/C.lean") > "$d/lean.log" 2>&1 || true
  t1=$(date +%s)
  # エラー行を宣言名へ対応づける（モデル側は直前の theorem、検査側は直前の「-- 規則」コメント）
  : > "$d/errors.txt"
  grep -oE 'C\.lean:[0-9]+:[0-9]+: error' "$d/lean.log" | cut -d: -f2 | sort -nu | while read -r ln; do
    if [ "$ln" -le "$model_lines" ]; then
      name=$(head -n "$ln" "$d/C.lean" | grep -oE '^(theorem|def|abbrev) [A-Za-z_]+' | tail -1)
      echo "model:$ln:$name" >> "$d/errors.txt"
    else
      name=$(head -n "$ln" "$d/C.lean" | grep -E '^-- 規則|^#eval|^#vacuity' | tail -1 | cut -c1-40)
      echo "checks:$ln:$name" >> "$d/errors.txt"
    fi
  done
  th_err=$(grep -c '^model:' "$d/errors.txt" || true)
  failed=$(grep '^model:' "$d/errors.txt" | awk -F: '{print $3}' | sed 's/^theorem //' | sort -u | paste -sd, -)
  wit=$(grep -c "^checks:.*規則" "$d/errors.txt" || true)
  herr=$(grep "^checks:" "$d/errors.txt" | grep -vc "規則" || true)
  vac0=$(grep -o "VAC:[A-Za-z_]*:.*raw=CONTRADICTORY" "$d/lean.log" | cut -d: -f2 | paste -sd, -)
  vac1=$(grep -o 'VAC:[A-Za-z_]*:premise-false=CONTRADICTORY' "$d/lean.log" | cut -d: -f2 | paste -sd, -)
  vac2=$(grep -o 'VAC:[A-Za-z_]*:premise-false=[a-zA-Z-]*:with-Good=UNREACHABLE-UNDER-Good' "$d/lean.log" | cut -d: -f2 | paste -sd, -)
  ong=$(grep -o 'ORACLE:E[0-9]*:NG' "$d/lean.log" | cut -d: -f2 | paste -sd, -)
  # 既存の流れ: 変異モデルから手順を作り直し、コミット済みと比べ、runner へ再生する
  t2=$(date +%s)
  if (cd "$d" && timeout 900 lean --run LockModel.lean cover 5 > traces.txt 2> gen.log) && [ -s "$d/traces.txt" ]; then
    if gzip -dc "$model_dir/lock-traces.txt.gz" | cmp -s - "$d/traces.txt"; then differ=no; else differ=yes; fi
    if [ "$differ" = yes ]; then
      bb "$here/../task-board-lock-trace-test.bb" --traces "$d/traces.txt" --max-report 3 > "$d/replay.log" 2>&1 || true
      rep=$(grep -oE ":mismatches [0-9]+" "$d/replay.log" | head -1 | grep -oE "[0-9]+" || echo "?")
    else rep=same-as-committed; fi
  else differ=gen-failed; rep=-; fi
  t3=$(date +%s)
  printf "%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n" "$v" $((t1-t0)) "$th_err" "${failed:--}" "${vac0:--}" "${vac1:--}" "${vac2:--}" "$wit" "${ong:--}" "$differ" "$rep" $((t3-t2)) "$herr" >> "$out/summary.tsv"
  echo "== $v done"
done
# 人が書いた期待結果を、モデルを通さず runner に直接再生する
grep -v '^#' "$here/oracle.txt" | cut -d'|' -f2,3 > "$out/oracle-traces.txt"
bb "$here/../task-board-lock-trace-test.bb" --traces "$out/oracle-traces.txt" > "$out/oracle-replay.log" 2>&1 || true
cat "$out/summary.tsv"
echo "--- oracle vs runner:"; tail -5 "$out/oracle-replay.log"
