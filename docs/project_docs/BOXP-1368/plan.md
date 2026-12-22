# BOXP-1368: Grok Build 動画の非公開保存先（外部入口）

現行仕様: vault `Projects/grok-video-storage/spec.md`（spec index: grok-video-storage）。

## 目的

/privacy が Opt out のとき、Grok Build は動画の保存先を自分で用意しないと生成できない。既存の定額基盤だけで、
動画 1 件への短命署名付き PUT だけを受ける専用入口を作る。

## このリポジトリの範囲

- `terraform/cloudflare/b0xp.io/grok-video-storage`: 専用 tunnel、`grok-video.b0xp.io`、署名鍵・読取トークン・tunnel token（SSM）。
- Access は付けない（xAI のアップローダが通れない）。署名の検証は boxp/lolice の受け口が行う。
- 既存の Access・tunnel・IAM・MinIO は変えない。ESO は既存の権限のまま新しい parameter を読む。

## 順番

1. 本 PR を apply する（この時点では接続する cloudflared がなく、入口は 530 を返すだけ）。
2. boxp/lolice の受け口と cloudflared、codex-workspace への設定配布を配備する。
3. ダミーの動画で拒否と内部ログの非記録を確かめてから、Opt out を読取確認して 1 本生成する。

## 検証

Terraform の設定だけで独自の状態遷移はないため、Lean・TLA+ はこちらには付けない（受け口側にモデルがある）。

## 戻し方

lolice 側の cloudflared を 0 台にすれば入口は閉じる。完全に消すときはこのディレクトリの資源を destroy する。
