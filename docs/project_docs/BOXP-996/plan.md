# BOXP-996: Hermes の会話から Task Board の Waiting を直接登録する

## 目的

Hermes（コハコ）の会話から、Codex への中継票を作らずに既存票を「指定時刻待ち」「依存票完了待ち」で Waiting に登録し、再開担当を指定できるようにする。稼働中 runner の正規の待機登録（`wait-reserve!`）を使い、既存の認証・承認、排他、待機記録とカードの整合、条件成立後の一度限りの再開を保つ。

仕様: vault `Projects/task-board-waiting-lane/spec.md` 15 章。

## 方式

- Hermes Pod は runner の待機記録ファイル（`~/.codex-task-board/recheck-reservations.edn`）に届かないため、Hermes helper に `request-wait` を追加し、票 frontmatter に一度限りの依頼 `wait_request`（id・条件・再開担当・依頼者・reply_id・依頼時の rev・時刻）と Notes 1 行だけを書く。盤・rev・レーン・担当は変えない。
- runner は tick の最初（sweep・run 候補選びより前）に Ready・Blocked・Waiting のカードの票から依頼中のものを読み、`wait-reserve!` を依頼の rev 一致つきで呼ぶ（票ガード → recheck lock・write-ahead は既存のまま）。結果を `wait_request_result` と Notes に同じ id で 1 回だけ書く。
- 一度限り: 待機記録に依頼 id（`:request`）を残し、適用後・結果記録前の中断は次の tick で「適用済み」と記録するだけ。
- 拒否: rev 不一致（stale）、TTL 超過（既定 1 時間、expired）、R7 の条件（run 中・レーン不可・条件不正・未対応担当）。拒否・適用とも本人通知なし。
- 依頼中の Ready 票は run 候補から外す。flag `CODEX_TASK_BOARD_WAIT_REQUESTS`（既定 on）で切戻し可能。

## テスト

- helper: `tests/codex-workspace/task-board-wait-request-helper-test.bb`（実装前 14 FAIL・1 ERROR → PASS）。
- runner: 自己テストに BOXP-996 の 16 件（実装前は未定義で FAIL）。
- Lean・TLA+: 使わない（spec 15 章に理由）。

## 配備・検証

1. PR の CI・review gate 通過後に merge → codex-workspace / hermes-agent image の更新を確認。
2. Hermes PVC の helper・SKILL.md は image から「無いときだけ」写るため、Kohako に写し直しを依頼（他 profile から直接編集しない）。
3. 専用検証票 2 枚（時刻待ち・依存票待ち）で、実際の Hermes 会話経路から request-wait → Waiting → 条件成立で 1 回だけ Ready → 指定担当の再開を確認。

## codex review（head 211e18c）P0/P1 への対応

仕様: vault spec 15 章「codex review（arch#16091 head 211e18c）の P0/P1 への対応」。

- P0 helper の依頼書き込み: 同じディレクトリの隠し一時ファイル → rename の原子的置換（`write-text-atomic!`）。中断で空の票が残らない。
- P0 依頼時刻 `at`: 読めない・TTL 加算で範囲外・5 分超の未来は例外にせず「保留しない」、runner が `refused`・`invalid-at` で閉じる。
- P1 開始中の同期: 開始の最初の書き込み（票 in-progress）からカード移動（または開始中止）までは、同じ runner の status 同期が票をカードのレーンへ戻さない（ticket mutex 下で判定）。
- P1 別 replica: helper の成功は「未確定（pending）」と出力・SKILL に明記し、`applied` になって初めて登録済みと伝える。runner は In Progress のカードの依頼を `refused`・`run-started` で閉じ、run 後にも適用しない。
- TLA+: 使わない（spec 15 章に理由）。

## codex review（head d169164）P0/P1 への対応（2026-12-04）

- P1: 一時的な観測（未回収の run・同期中の不一致など）による wait-reserve! の拒否で依頼を確定拒否しない。確定拒否は依頼そのものの誤り（担当・依頼者・stale・条件不正・一致した状態での対象外レーン）に限り、それ以外は保留して TTL だけが閉じる（fail-closed の既定）。
- P0: `run-epochs.edn` が読めなくても runner を終了させない。依頼判定では世代不明として保留し、次の開始で退避・始め直す。
- 仕様: vault `Projects/task-board-waiting-lane/spec.md` 15章に追記。TLA+/Lean は不使用（新しいプロセス間順序規則を足していないため）。
