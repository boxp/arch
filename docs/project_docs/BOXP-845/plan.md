# BOXP-845: Ansible Plan の高速化 (A1) と CP 側負荷制限つき並列の隔離検証

前提の調査: BOXP-842 (Obsidian `Projects/BOXP-842/README.md`)。

## A1: 同じ PR の古い Plan を止める (このPR)

- `plan-ansible.yml` に `concurrency: {group: ${{ github.workflow }}-${{ github.event.pull_request.number }}, cancel-in-progress: true}` を追加する。
- `comment` job の条件を `always()` から `!cancelled()` にする。
  - 置き換えられた run (workflow のキャンセル) はコメントを出さず、最新 run のコメントを隠さない。
  - node job の失敗・timeout は workflow のキャンセルではないので、従来どおり集約して「要確認」としてコメントする。
- 別 PR の run は group が違うので取り消さない (別 PR の Plan 結果は欠けない)。
- check mode なので途中で止めても node に変更は残らない。
- 変えないもの: CP の `max-parallel: 1`、余力ガード、`plan-ansible-node.yml`、Apply、本番 playbook。

## 並列 (CP 同時2台) の検証 (リポジトリ変更なし)

- 本番 CP には実験負荷をかけない。codex-workspace の dind (golyat-4 上) に CP 相当コンテナ3台
  (CPU/メモリ制限、3 member etcd) を作り、`control-plane.yml` 相当の check を同条件で
  直列 / 2並列 / 2並列+CP 側子プロセス制限 で比較する。
- 結果と採否は Obsidian `Projects/BOXP-845/` に記録する。本番での並列有効化は今回含めない。

## 仕様先行・Lean/TLA+ の扱い

- A1 は GitHub の concurrency/条件式という外部の挙動で決まる設定変更なので Lean モデルは作らない。
  期待値は仕様 (上記) から書いた構造テスト (`tests/test_plan_ansible_aggregation.py`) と、
  一時 workflow による実機確認 (timeout した job の後続は `!cancelled()` で実行され、run のキャンセルでは実行されない) で確認した。
- TLA+: A1 には使わない (run 間の取り消しは GitHub が決め、こちらに状態機械が無い)。run をまたぐ CP 排他 (flock/セマフォ) を実装する段階で候補にする。
