# BOXP-1308: Even AI の番号付き音声承認｜kohako-home 本番への接続設計と隔離検証

## 目的

BOXP-1302 の隔離試作（Even AI から、いま止まっている 1 つの操作を番号つきで 1 回だけ承認する門）を、
家 BFF 本番の承認経路へつなぐ設計を作り、**配線せずに**隔離環境で確かめる。
再起動をまたぐ送り直し・期限切れ・二重実行を含める。

## 範囲

- する: 接続の設計（仕様ノートの「本番の承認経路へのつなぎ」）、門を本番の `approve`（非同期）へつなげる形に直す、
  本番の部品（`createApp`・会話・台帳・ファイル保存）と模擬の Hermes を組んだ試験、割り込みの TLA+ モデル。
- しない: `app.ts`・`server.ts`・会話・台帳の変更、even-g2-lab の adapter、lolice、権限の追加、有効化、本番への反映。
  票の判断・Amazon・停止や取り消し・過去の発言の承認への転用。眼鏡からの拒否を受けるか、番号の桁数・期限などは未決（仮の値のまま）。

## 順序

1. 仕様: Obsidian `Projects/kohako-even-g2/evenai-confirm-spec.md` に決まり L1〜L11・具体例 L-1〜L-17・配線するときの口を追記（L11・L-17 は review 所見を受けて後から足した: 文面を返す前に届いた発言を番号に使わない）。
2. モデル: Lean は変えない（1 つずつの操作での結果は同じ）。割り込み・重複・再起動は TLA+（`contract/evenai-confirm-tla/`）。
   期待値 `expected.tsv` は TLC の前に書く。
3. 試験: 具体例から期待値を取る。門を壊した版で試験が落ちることを確かめる。
4. 実装: `src/evenai-confirm/gate.ts`（非同期・1 つずつ処理・同一性・番号の覚え）、`home-link.ts`（本番の部品へのつなぎ）。

## 検証

- `npx vitest run src/evenai-confirm/`（具体例・Lean の 108,480 本の照合・つなぎの具体例）
- `contract/evenai-confirm-tla/run-tlc.sh`（7 版 × 4 性質）
- BFF 全体の試験・typecheck・biome
- 本番のコードがこの門を読み込んでいないこと（試験で確かめる）

## 残る判断（本人）

Obsidian `Projects/kohako-even-g2/evenai-confirm-connection.md` にまとめる。
