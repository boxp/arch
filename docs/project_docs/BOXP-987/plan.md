# BOXP-987: Task Runner の共通指示に Grafana と Langfuse の使い分けを組み込む

## 背景

Pod ログを確認する際に、担当エージェントが ServiceAccount を直接使って読もうとする例があった。
既存の読み取り専用の観測経路を先に使う方針を、Task Runner が全担当に渡す共通指示へ入れる。

## 既存権限で観測可能な範囲（2026-12-03 codex-workspace 上で確認）

| 経路 | 入口 | 確認結果 |
| --- | --- | --- |
| Grafana → Loki（Pod ログ） | `$GRAFANA_URL/api/datasources/proxy/uid/<loki uid>/loki/api/v1/...` + `$GRAFANA_SERVICE_ACCOUNT_TOKEN` | labels `namespace,pod,container,app,...` を取得、namespace 一覧 30 余を取得 |
| Grafana → Prometheus（稼働指標） | `.../proxy/uid/<prometheus uid>/api/v1/query` | `count(up)` を取得 |
| Langfuse（エージェント実行トレース） | read-only `langfuse` MCP（Claude / Codex の設定に登録済み） | `listObservations` で当日の観測を取得。Task Board run は session id = チケット ID、tag `ticket:<ID>`、metadata `run_id` |
| kubectl | 既存の SA | `pods/log` get 可。ただし今回の方針では fallback 扱い |

## 変更

- `task_board_runner.bb` に `observation-routes-prompt` を追加し、`prompt-for` の共通部（groom / implement / review-fix / blocked-retry、全担当）に含める（`:docs-edit` / `:docs-groom` の専用文書処理経路は `prompt-for` を経由しないため対象外）。内容:
  - 観測は必要な時だけ使い、全作業に義務づけない
  - Pod ログ・指標は Grafana（Loki / Prometheus）を先に使う。token を表示・記録しない
  - エージェントの実行履歴は Langfuse MCP（session id / tag / run_id の手がかり、現 run は未 export、本文は一部伏字）
  - kubectl は既存権限内の fallback。ログを読むための SA / token / Role / RoleBinding の作成・権限拡大は禁止
  - 経路が使えない・空の時は Notes（書けない担当は最終報告）に経路・期間・欠けたもの・代替を記録し、欠測を 0 や成功と扱わない。新しい権限が要る場合は Owner に blocked で返す
- テスト `test_observation_routes_prompt_section` を追加（実装前に失敗を確認）、cases 件数を 213 → 214 に更新。

## Spec-first / Lean / TLA+ 判断

文言（エージェントへの指示文）のみの変更で、状態や順序の規則を持たないため、Lean / TLA+ は使わない。テストは指示文に必要な要素が含まれることだけを確認する。

## 確認方法

- `TASK_BOARD_TEST_ONLY=test_observation_routes_prompt_section bash tests/codex-workspace/task-board-runner-test.sh`
- 反映後、次の Task Board run のプロンプトに `Observation routes (観測経路):` が含まれることを確認する。
- 反映後の担当実行環境で、既存権限のまま Grafana の Loki・Prometheus と Langfuse MCP を実際に試し、どこまで読めたかをチケット Notes に記録する。
