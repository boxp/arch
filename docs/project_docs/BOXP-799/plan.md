# BOXP-799: Hermes toolset 不一致で家・G2 の会話を止めない（警告のみ）

## 背景
- 2026-11-29 00:34Z、BOXP-786 で Hermes に toolset `kohako-hikae` が増え、BFF の送信前チェック（BOXP-503）が完全一致しないため `toolsets_open` で `POST /v1/runs` を送らず、家が返事をしなくなった。
- 一度は両 BFF の `KOHAKO_HERMES_TOOLSETS` を揃えて復旧（boxp/lolice #1484）したが、Owner 判断「動的に落とす形にせず警告に止めるべき」。

## 方針
- 家の BFF（boxp/arch `apps/kohako-studio/bff`）と G2 の BFF（boxp/even-g2-lab `apps/kohako-bff`）で、toolset の不一致・応答の形の不正は `console.warn` に増えた/減った名前を出し、送信を続ける。`toolsets_open` は返さない。
- Hermes に届かない（接続失敗・timeout・5xx）時は従来どおり `hermes_unavailable`（送る前の失敗）。
- 確認・警告は 10 分に 1 回まで。
- G2 で書き込み系の道具（recall 含む）を止めるのは Hermes 側 `kohako-g2-context` plugin の gate で、変更しない。
- 仕様: vault `Projects/kohako-home/toolset-check-spec.md`。
- Lean / TLA+ は使わない（1 回の比較で決まる入出力関数で、順序・並行に依存する状態がない。直接テストで確認）。

## 手順
1. spec → 失敗するテスト（`src/toolsets.test.ts`）→ 実装。
2. arch / even-g2-lab で PR、CI・codex review → merge → image 更新・Pod 入替を確認。
3. 本番 hermes access log で `POST /v1/runs` が継続していることを確認。
