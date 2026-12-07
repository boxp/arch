# BOXP-1110: Task Board runner が確認用PRのURLを票のNotesに記録する

## 背景

BOXP-1108（localllm-coder の試験票）では runner が確認用PR（boxp/arch#16379）を作成したが、
票の Notes と本人確認通知に URL が無く、本人が判断できなかった。

原因: localllm-coder の結果 `owner-acceptance` は PR gate を通らず Blocked（本人受入）へ進み、
`final-note` は Blocked のとき PR URL を書かない。runner が作った URL は最終メッセージ
（run dir の last-message.md）にしか無かった。Kohako の通知は Notes を読み直して要約するため、
通知にも URL が載らなかった。

## 方針

- 仕様: Obsidian `Projects/localllm-coder-pr-route/spec.md` の「確認用PRの記録（BOXP-1110）」。
- `run-localllm-coder!` の公開（`localllm-coder-publish!`）直後、runner 自身の公開結果から
  `確認用PR記録 run=<run-id>: ...` の 1 行を Notes に書く。モデルの出力の URL は使わない。
  - 作成 / 既存PRを更新: 公開成功かつ URL が公開した repo の `https://github.com/<repo>/pull/<n>` のときだけ URL を書く。
  - 未作成: gh を呼ぶ前に止まった（公開対象外・無効化・差分なし・CI 定義・push 失敗・ロック喪失など）。
  - 確認不能: push 後の gh 失敗・例外・URL 不一致。URL は書かない。
- 書くのは finished 行・lane 移動・Kohako 通知イベントより前（`run-localllm-coder!` は lifecycle commit の前に終わる）。
- `call-as-lock-owner!` で票ロック所有中だけ、`append-note-once!` で同じ run は 1 行だけ。
- 計画停止（shutdown）は公開しないので記録しない。

## 範囲外

- claude / codex などクラウド担当の blocked / done 結果の PR URL（gate を通らず runner が実在確認していない）。
- Kohako（lolice の hermes 設定）の通知文面は変えない。
- 既存の公開前検査・CI・レビュー・試験PRのマージ禁止（BOXP-1108 CD-01）は変えない。

## 検証

- self-test: 仕様の例から期待値を作った分類テスト（13 例）と、同じ run の二重書込なし・ロック喪失後に書かないことの状態テスト。実装前に FAIL（未定義）を確認。
- 配備後: localllm-coder の次の run で Notes に記録行が finished 行より前に入ることを確認する。

## 形式手法

Lean・TLA+ は使わない。分類は公開結果ごとの入力→出力の関数で、仕様の例による直接テストで足りる。
重複防止と所有確認は既存の `append-note-once!` / `call-as-lock-owner!`（BOXP-737 R9）を使い、新しい交錯を増やさない。
