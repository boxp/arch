# BOXP-1144: ノートプレビューのコハコ相談で Vault の検索・読取・作成・編集と Web 検索を使えるようにする

現行仕様: vault `Projects/kohako-home/note-consult-spec.md`「段 3: 調べる・書く（BOXP-1144）」。

## 方針

- 相談の Hermes session（`kohako-note-*`）には Hermes の道具を渡さないまま（門の表は変えない）。
- コハコは返事の最後に決まった形の依頼の囲み（`<<<KOHAKO_TOOL>>>` … `<<<KOHAKO_TOOL_END>>>`）を 1 つ書き、家の BFF が仲立ちする。
  - `vault_search`・`note_read`: BFF が自動で行う（読み取り口の範囲＝ノートのプレビューと同じ）。1 回の送信で 4 回まで。
  - `web_search`: 本人が検索語を見て押した時だけ、別 session `kohako-note-web-*`（門で `web_search` だけ許可、入力は検索語だけ）で検索。
  - `note_write`（create / edit）: 本人がパスと差分を見て押した時だけ、runner の適用口 `POST /apply` op `note_write` で書く。基の版が違えば上書きしない。`Tickets/`・`Boards/`・ドット・削除・移動は不可。

## 段取り（PR を分ける）

1. arch: runner の適用口に `note_write`（このPR）。
2. lolice: 読み取り口に `GET /notes/search?q=`、門に `kohako-note-web-*`（`web_search` だけ）。
3. arch: BFF の仲立ち（依頼の読み取り・自動の続き・カードの状態・口 `note-chat/proposals/<id>`）と家の画面（カード・差分・調べたもの）。
4. 配備・反映後に検証用の身元と合成のノートで実ブラウザ確認（検索・リンク先読取・Web 検索の確認・書き込みの確認と競合・禁止の拒否・いつもの会話の非退行）。

## Lean・TLA+

使わない。カードの状態遷移（7 状態）は 1 つの関数にして出来事の並びを数え上げる直接テストで足りる。BFF の返事待ちは 1 つで並行する押下は 429、runner の書き込みは既存の vault の書き込みの鍵の中で行い、新しい並行の決まりを足していない。Obsidian の同期と runner の書き込みが同時に起きた時の本物の並行は確かめていない（基の版の照合で上書きは防ぐ）。
