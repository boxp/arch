# BOXP-1247 計画

- 主仕様に報告の番号付き規則と例を追記する。
- 静的到達性と期限付き候補の証拠判定を仕様に基づくテストで先に確認する。
- runner 本体に触れず、同一名前空間に分割されたファイルを含む静的報告と、人手の記録に基づく保守的な週次判定を実装する。
- PR と週次の GitHub Actions summary に報告し、テストと実データで検証する。削除や自動修正は行わない。

## 実行と証拠の記録

`bb scripts/codex-task-board-unused-report.bb reachability` と `retirements` でローカルでも同じ報告を確認できる。PR は前者、毎週月曜の schedule は後者を summary に出す。`runner/retirements.edn` の各条件に、人が `:evidence {:confirmed true :verified-at "YYYY-MM-DD" :by "確認者" :source "確認可能な根拠"}` を記録する。期間条件はさらに `:from` と `:to` を指定する。検証日・期間末が報告日から７日以内、期間が必要日数以上、日付が矛盾しない場合だけ成立とする。欠損や不正値は未確認。移行完了のように一度確定した事実だけは `:once true` で確認日の有効期限を外す。`:single-definition true` は対象名の出現が定義1か所だけかを毎回 runner とテストから再集計する。コメントや文字列に同じ名前がある場合も未確認とする。

静的解析はトップレベル定義と名前の参照を解析し、同一名前空間の `runner/*.bb` と外出し自己テスト `tests/codex-workspace/runner-selftest/` を含む。局所変数の同名参照を含めた保守的な近似であり、文字列や動的解決、任意モジュールなどは網羅を保証しない。削除前には個別調査が必要。
