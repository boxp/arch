# BOXP-1071: even-terminal を 0.20 系へ互換対応して移行する

本人承認 A（BOXP-459 reply 9999beb3-…）: even-terminal 0.20 系に互換対応して移行する。Renovate PR #16180（0.10.5 → 0.20.1）の置き換え。

## 0.20.1 の変更点と影響（パッケージ現物で確認）

| 変更 | 影響 | 対応 |
|---|---|---|
| 設定 `config.json` が `version: 2`、接続トークンは同じディレクトリの `token` ファイルへ | 本番の永続 home に 0.10 時代の `config.json`（v1、トークン入り）が残る。0.20 がそれを読むと `config.json.v1.bak`（トークン入り）と `token` を作る。逆に 0.10.5 は v2 を拒否して起動しない（revert 時にコンテナごと落ちる） | 0.20 は専用の `config.v2.json` を `--config` で使い、旧 `config.json` は変えない（revert でそのまま起動）。`even-terminal-config` が v2 設定（トークンなし）を作る。環境変数トークンがあればディスクに書かない |
| `--token`（と `BRIDGE_TOKEN`）があると `token` ファイルを読まず作らない | 環境変数のトークンは従来どおり有効 | `--token` 渡しを維持 |
| `/api/metrics` 廃止（認証後 404）。`/` `/health` は認証なし、`/api/*` は Bearer/`?token=` 認証 | CI スモークテストだけが `/api/metrics` を使っていた（lolice の probe は ssh、他の利用なし） | スモークテストを `/api/providers`（App が最初に読む認証付き API）へ |
| 起動表示（ロゴ・`Full token:`・接続 URL・QR）は 0.10 と同形 | 伏せ字フィルターで足りる（#16180 の CI ログで `<redacted>` を確認） | 0.20.1 の実表示 fixture（偽トークン）を伏せ字テストに追加 |
| `~/.even-terminal/services/<pid>.json` にトークンを 0600 で置く | boxp のみ読める。ログには出ない | 変更なし（記録のみ） |
| node `>=22.19.0` | イメージは Node 26 | 変更なし |

## 変更

- `docker/codex-workspace/even-terminal-config.sh`（新規）: `config.v2.json` の作成（環境変数トークンなしの時だけ旧トークンを `config.v2.json.token` へ写す。仕様: vault `Projects/codex-workspace-even-terminal-config/spec.md`）
- `entrypoint.sh`: 埋め込みの設定作成を上記スクリプト呼び出し（boxp として実行、トークン値は渡さず有無だけ）へ置換、`--config config.v2.json` を追加
- `Dockerfile`: `EVEN_TERMINAL_VERSION=0.20.1`、スクリプトを導入
- `even-terminal-wrapper.sh`（新規、codex review P0 対応）: イメージの `even-terminal` を差し替え、`even-terminal config` など利用者のコマンドも `config.v2.json` を使う（呼び出し側の `--config` と `_claude-hook` はそのまま）。無いと `even-terminal config` が既定パスの旧 `config.json` を v2 へ移行し、revert 後の 0.10.5 が起動不能になる（配布版 0.20.1 で再現、ラッパー経由では旧ファイル不変を確認）。テスト `even-terminal-wrapper-test.sh` とスモークテストの `even-terminal config` 実行後の旧ファイル不変確認を追加
- `even-terminal-config.sh`: 一時ファイル（旧トークンを写したものを含む）がコマンド置換のサブシェルで登録され消えていなかった不具合を修正、テストに残骸なしの確認を追加
- テスト: `even-terminal-config-test.sh`（仕様の例、実装前に失敗を確認）、伏せ字テストに 0.20.1 fixture、スモークテストを `/api/providers` と、旧 v1 設定を置いた再起動（旧ファイル不変・旧トークン401・環境トークン200・`.v1.bak`/トークンファイルなし）へ
- Lean/TLA+: 使わない（起動時1回の入力→出力の変換で、並行・再試行なし）

## 反映と復帰手段

- 通常ゲート（CI の image build＋スモークテスト、codex review）通過後にマージ → main の image build → argocd-image-updater で codex-workspace Pod 入替。
- 確認: 新 Pod で even-terminal 起動、`/api/providers` が トークンなし 401・トークンあり 200、Loki の起動行が伏せ字、`config.v2.json` が v2 でトークンなし、`.v1.bak`/トークンファイルなし、旧 `config.json` 不変。
- **マージ順: #16316 → この PR**。#16316（0.10.5 のまま）で entrypoint が、`version: 1` でない `config.json` を `config.json.unsupported-<UTC>` へ退避して v1 を作り直す。
- 復帰: この PR を revert するだけ。復帰先は #16316 入りの entrypoint と 0.10.5 なので、0.20 がどんな呼び出しで旧 `config.json` を v2 化していても起動する（#16316 のスモークで現行 main イメージは exit 1、修正後は 401/200 を確認）。`config.v2.json` は 0.10.5 から見えず無害。
- wrapper とラッパーの拒否は補助（旧トークン入り `.v1.bak` を増やさないため）で、復帰の安全はこれに依存しない。codex review で wrapper に 3 回続いた P0（HOME 未設定・`--config` 旧パス・`~\`/`~//`・`--` 区切り）は、引数の数え上げで到達を判定していたという共通の原因によるため、1 件ずつ塞ぐのをやめ、復帰先で直す設計にした（BOXP-588 判断）。
- 未確認として残すもの: Even App / G2 実機からの接続（実機が無い。HTTP API とトークン認証までを担当が確認）。
- 記録: 旧 `config.json` には 2026-12-05 に交換済み（無効）の旧トークンが 0600 で残る。今回は新たに出さず、revert 経路のため消さない。

## codex review 3回目 P0 対応

- 呼び出し側の `--config` が旧 `~/.even-terminal/config.json`（`~/`・相対パス・`--config=`・シンボリックリンク・同じ実体を含む）を指すとき、ラッパーは本体を起動せず終了コード 1 で止める（0.20 が読むと v2 へ移行し revert 用の旧ファイルを壊すため）。他のファイルを指す `--config` はそのまま渡す。
- テスト: wrapper test に拒否5件・v2 指定の素通し1件を追加（実装前に拒否5件が失敗）、smoke に実イメージでの拒否と旧ファイル不変の確認を追加。
