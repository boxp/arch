# BOXP-1505: Even AI の会話からスマホの音楽を再生できるようにする

仕様の正本: vault `Projects/kohako-android-relay/relay-spec.md`（例 K2・K8〜K12・P7〜P9）。

- 原因: Even AI の会話（`kohako-web-evenai-*`）を、lolice の plugin `kohako-phone-relay` の門と、家 BFF の内部入口 `POST /internal/v1/phone-relay` の両方が断っていた。
- 変更: 両方で、本人の Even AI の会話に `media`（再生・一時停止・次・前）と自分の依頼の `get` だけを開く。起点は既存の `evenai`。`status`・`search`・許可・停止・設定は開かない。
- 変えないもの: 機能の ON/OFF、家と端末の停止、端末の資格と署名、期限、回数の上限、1 回だけの実行。
- 指示文: 頼まれたらその場で 1 回呼ぶ。前に断られた・終わった依頼を置き直さない。
- 順番: arch（BFF）を先に反映し、そのあと lolice（plugin）。BFF だけの間は plugin が今までどおり断る。戻す時は lolice を先に revert する。
- Lean・TLA+ は使わない: 会話の種類と動詞から可否を決めるだけで、依頼の状態機械は変えない。
