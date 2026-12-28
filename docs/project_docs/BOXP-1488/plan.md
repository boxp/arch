# BOXP-1488: `ansible/uv.lock` だけの変更では本番に適用しない

現行仕様の正本は Obsidian の `Projects/arch-ansible-plan/spec.md` §8。以下はその写し（2026-12-28）。

承認: BOXP-1486 の本人選択 A の ②（2026-12-28）。対象は main への push で動く Apply Ansible だけ。手動実行（`workflow_dispatch`）、PR の Plan、台数・並行度・lock・必須チェックは変えない。

## 決まり

次の **3 つすべて**を確かめられた時だけ、適用対象を「なし」にする。1 つでも外れるか確かめられなければ、従来どおり全 7 台に適用する。

1. **Ansible 側の変更が `ansible/uv.lock` の中身の変更だけ。** Ansible 側とは、`ansible/` の下と、Apply Ansible の起動条件に入っている workflow・判定スクリプト。テストや README でも `ansible/` の下なら混在とみなす。追加・削除・改名も対象外。
2. **push 全体（push 前の commit から今の commit まで）を GitHub の比較 API で見ても 1 が成り立つ。** 途中の commit の見落とし、強制 push、300 件以上で一覧が欠ける場合は対象外。
3. **この run より前の、push で動いた Apply Ansible の直近 10 件がすべて成功。** 失敗・取り消し・未完了があれば、入れ損ねた変更が残っている可能性がある。

3 が要る理由: 適用待ちの run は、次の push が来ると GitHub に取り消される。これまでは後から来た `uv.lock` の push が全台に適用するので、取り消された分も入っていた。

## 例

| push の内容 | 直近 10 件 | 適用対象 |
|---|---|---|
| `ansible/uv.lock` だけ | すべて成功 | なし |
| `ansible/uv.lock` と `docs/` や `terraform/` | すべて成功 | なし |
| `ansible/uv.lock` と `ansible/pyproject.toml` | すべて成功 | 全台 |
| `ansible/uv.lock` と worker 専用の role | すべて成功 | 全台 |
| `ansible/uv.lock` と `ansible/tests/` | すべて成功 | 全台 |
| `ansible/uv.lock` と `apply-ansible.yml` | すべて成功 | 全台 |
| `ansible/uv.lock` を削除 | すべて成功 | 全台 |
| 2 commit の push で、前の commit が role、後が `uv.lock` | すべて成功 | 全台 |
| `ansible/uv.lock` だけ | 直前の role の適用が取り消し・失敗 | 全台 |
| `ansible/uv.lock` だけ | API が読めない、または 1 件も無い | 全台 |
| worker 専用の role だけ | 問わない | worker（従来どおり） |

## 失うものと戻し方

- **不具合に気づくのが遅れる。** Ansible 本体（`ansible`・`ansible-core`）の更新で適用が壊れても、分かるのは次に Ansible の中身を変えて適用する時になる。PR の Plan は新しい `uv.lock` で全 7 台に流れるので、読み込みや検査モードで出る不具合はマージ前に分かる。検査モードで動かない処理の不具合は残る。
- **次の適用で原因が混ざる。** 失敗したら、その変更だけでなく、前回の適用以降の `uv.lock` の変更も疑う。
- **1 回だけ適用したい時**: Apply Ansible を手動実行し、`nodes` に対象を指定する。
- **やめる時**: BOXP-1488 の PR を revert する。以後の `uv.lock` の push は全台に適用される。省いた分は遡って適用されないので、必要なら手動実行する。

## 範囲外・未確認

- 11 件以上前に失敗・取り消しになり、その後も直していない変更は、3 では見つからない。
- Lean・TLA+: 使わない。開始時に 1 度だけ読んだ結果で決まる入出力の判定で、表の例を直接試験できる。順番待ちの置き換えは GitHub 側の動作で、確かめられなければ全台に倒す。

## 変更するもの

- `.github/scripts/ansible-apply-targets.sh`: `--skip-uv-lock-only` を追加（決まり 1）。付けなければ従来と同じ結果。
- `.github/scripts/ansible-apply-uv-lock-guard.sh`: 決まり 2 と 3 を GitHub API で確かめる。
- `.github/workflows/apply-ansible.yml`: 両方がそろった時だけ適用対象を空にする。判定 job に `actions: read` を足す。
- `.github/workflows/test-plan-ansible-aggregation.yml`: 適用対象の試験を PR でも走らせる（これまでは main の適用直前だけ）。
