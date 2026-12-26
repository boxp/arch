# kohako-cui — 端末でコハコと話す

IS01 の小さな画面（60×26）と物理キーボードから、codex-workspace の tmux 経由で使う。決まりの正本は vault `Projects/is01/kohako-cui-spec.md`（BOXP-1406）。

**今は検証用の会話だけ。** 本人の会話につなぐログインは、まだ無い。

```sh
kohako --verify                                                      # codex-workspace の shell から
IS01_TERM_POD_CMD='kohako --verify --then-shell' is01-term kohako     # IS01 から（終わると shell に戻る）
```

IS01 側の `IS01_TERM_POD_CMD` は is01-linux の main のソースにある。焼き込み済みの実機で効くかは未確認。効かない時は `is01-term` で開いた shell から上の 1 行目を打つ。

| キー | 動き |
|---|---|
| Enter | 送信。かなの確定から 0.4 秒以内と、押し続けた時の連打では送らない |
| ^J | 改行 |
| ↑↓（トラックボール） | 会話を読み返す。入力が 2 行以上なら先にカーソルが動く |
| ^B / ^F、Esc | 1 画面ずつ読み返す、最新へ戻る |
| Tab | 返事の選択肢を入力欄へ（送信は Enter） |
| ^C 2 回 | 返事を待つ間は停止、それ以外は終了 |
| ^D 2 回 | 終了 |
| ^R | 届いたか分からずに終わった発言を、同じ番号のまま確かめ直す |

- 許可はここではできない。家の画面で選ぶ。
- 会話・下書き・証明はプロセスのメモリだけに置く。ログもファイルも書かない。終わると端末の履歴にも残らない。
- 途中で終了すると下書きは消える。送った発言は家に残り、開き直すと続きが出る。

試験は `node --test tests/codex-workspace/kohako-cui/*.test.mjs`、送信順序のモデルは `tests/codex-workspace/tla-kohako-cui-model/`。
