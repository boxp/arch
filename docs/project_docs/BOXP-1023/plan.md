# BOXP-1023: Crystal701 のコハコ通信を興味に合う外のニュースに切り替える

現行仕様: vault `Projects/kohako-home/crystal701-clock-spec.md` §7.8（§7.2・§7.2a を置き換え）。

## 方針

- 中継（`docker/codex-workspace/kohako-telop/relay.bb`）: Langfuse・Grafana の読み取りをやめ、決まった公開ニュースフィード 5 つ
  （Publickey・ITmedia NEWS・GIGAZINE・4Gamer・gihyo.jp）を GET だけで取る。検索語・本人の情報・X の控えは外に送らない。
  記事の題・URL・公開時刻だけを `telop-plan --news` の標準入力に渡す。DTD は読まない、1 本 10 秒・2 MB まで。
- golyat-4（`apps/kohako-studio/crystal701`）: Task Board の投影を紙に使わない。記事の出典（フィードごとのホスト一致・https）と
  日付（36 時間以内・10 分先まで）を確かめ、既紹介（72 時間）と同じ題を除き、フィードを巡って 16 件までの番号つき候補にする。
  Sol の返事は `番号: N`／`番号: なし`。なし → 書かない（表示はそのまま、候補を覚える）。選んだ時は §7.4 の検査
  （英字・数字は選んだ題と日付にあるものだけ）に合格したら、出典の文「出典は…、M月D日の記事です。」を足して流す。
- 家の BFF（`apps/kohako-studio/bff`）: 紙を `slot`・`news`・`recent` に。Sol は会話の流れと `kohako-x-read` の公開 X の控えを
  読んで関心に合う候補を選ぶ。読むだけの道具（skills_list・skill_view・read_file・search_files）以外が run で始まったら
  （`tool.started`）すぐ止めて 502。

## Lean・TLA+

使わない。候補・検査・覚えている組は入力から一意に決まる関数と、毎回上書きする 1 つの値で、中継は 1 つずつ走る（§7.8.5）。

## 確認

- crystal701 `bb test`、中継 `bb tests/codex-workspace/kohako-telop-relay-test.bb`、BFF `npm test`・typecheck・biome。
- 配備後: golyat-4 の `~/crystal701/telop/log.edn` の候補（題・URL・時刻）と accept の結果、701 の表示、BFF の `kohako_telop` ログ。
